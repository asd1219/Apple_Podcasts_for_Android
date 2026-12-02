package com.nick.applepodcasts.service

import android.net.Uri
import android.util.Log
import android.util.Xml
import android.webkit.CookieManager
import com.nick.applepodcasts.webview.CurrentPageDomSnapshot
import com.nick.applepodcasts.webview.PodcastWebViewManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import javax.net.ssl.SSLException

sealed interface DownloadFailureReason {
    data class AccessDenied(val httpCode: Int, val host: String) : DownloadFailureReason
    data class SourceGone(val httpCode: Int, val host: String) : DownloadFailureReason
    data class ServerError(val httpCode: Int, val host: String) : DownloadFailureReason
    data class NetworkTimeout(val host: String) : DownloadFailureReason
    data class SslError(val host: String) : DownloadFailureReason
    data class DnsError(val host: String) : DownloadFailureReason
    data class NetworkError(val host: String, val detail: String) : DownloadFailureReason
    data object TooManyRedirects : DownloadFailureReason
    data object NotAudioFile : DownloadFailureReason
    data object EmptyFile : DownloadFailureReason
}

sealed interface PageResolveResult {
    data class Found(
        val audioUrl: String,
        val title: String,
        val showName: String,
        val mimeType: String = "",
        val includeCookies: Boolean = false
    ) : PageResolveResult

    data class Unreachable(val reason: DownloadFailureReason) : PageResolveResult
    data object UnsupportedStream : PageResolveResult
    data object ShowPageOnly : PageResolveResult
    data object NotAnEpisodePage : PageResolveResult
    data object NotFound : PageResolveResult
}

data class EpisodePlaybackProbeResult(
    val resolveResult: PageResolveResult,
    val isSubscriberOnly: Boolean = false,
    val isExplicit: Boolean = false
)

object PageAudioResolver {

    private const val TAG = "PageAudioResolver"
    private const val TIMEOUT_MS = 10_000
    private const val HTTPS_UPGRADE_TIMEOUT_MS = 4_000
    private const val MAX_REDIRECTS = 8
    private const val PREFLIGHT_PEEK_BYTES = 1024
    private const val MAX_TEXT_BYTES = 4 * 1024 * 1024
    private const val MAX_RSS_STREAM_BYTES = 32L * 1024 * 1024

    private val SHOW_ID_SEGMENT_REGEX = Regex("""^id(\d+)$""")
    private val KNOWN_AUDIO_EXT_REGEX = Regex(
        """.*\.(mp3|m4a|aac|ogg|opus|wav|flac|webm)(\?.*)?$""",
        RegexOption.IGNORE_CASE
    )
    private val LD_JSON_SCRIPT_REGEX = Regex(
        """<script[^>]*type=["']application/ld\+json["'][^>]*>(.*?)</script>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )
    private val SERVER_DATA_SCRIPT_REGEX = Regex(
        """<script[^>]*\bid=["']serialized-server-data["'][^>]*>(.*?)</script>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )
    private val OG_TITLE_REGEX_A = Regex(
        """<meta[^>]*property=["']og:title["'][^>]*content=["']([^"']+)["']""",
        RegexOption.IGNORE_CASE
    )
    private val OG_TITLE_REGEX_B = Regex(
        """<meta[^>]*content=["']([^"']+)["'][^>]*property=["']og:title["']""",
        RegexOption.IGNORE_CASE
    )
    private val NORMALIZE_TITLE_REGEX = Regex("""[\p{P}\p{S}\s]+""")
    private val NUMERIC_ENTITY_REGEX = Regex("""&#(x?[0-9a-fA-F]+);""")
    private val AUDIO_URL_KEYS = listOf(
        "assetUrl",
        "streamUrl",
        "contentUrl",
        "audioUrl",
        "enclosureUrl",
        "episodeUrl"
    )

    suspend fun resolve(pageUrl: String): PageResolveResult =
        resolve(CurrentPageDomSnapshot(url = pageUrl))

    suspend fun resolve(domSnapshot: CurrentPageDomSnapshot): PageResolveResult =
        probeEpisode(domSnapshot).resolveResult

    suspend fun probeAudioUrl(audioUrl: String): PageResolveResult = withContext(Dispatchers.IO) {
        val trimmed = audioUrl.trim()
        when {
            trimmed.isEmpty() -> PageResolveResult.NotFound
            isStreamingManifestUrl(trimmed) -> PageResolveResult.UnsupportedStream
            !PodcastWebViewManager.isDirectDownloadableHttpUrl(trimmed) -> PageResolveResult.NotFound
            else -> finalizeCandidate(PageResolveResult.Found(trimmed, "", ""))
        }
    }

    suspend fun probeEpisode(
        domSnapshot: CurrentPageDomSnapshot,
        targetEpisodeUrl: String = ""
    ): EpisodePlaybackProbeResult {
        val effectiveSnapshot = if (targetEpisodeUrl.isNotBlank() && targetEpisodeUrl != domSnapshot.url) {
            domSnapshot.copy(url = targetEpisodeUrl)
        } else {
            domSnapshot
        }
        val parsed = parseApplePodcastsEpisodeUrl(effectiveSnapshot.url)
        return when (parsed) {
            is ParsedUrl.Invalid -> EpisodePlaybackProbeResult(PageResolveResult.NotAnEpisodePage)
            is ParsedUrl.ShowOnly -> EpisodePlaybackProbeResult(PageResolveResult.ShowPageOnly)
            is ParsedUrl.Episode -> withContext(Dispatchers.IO) {
                resolveEpisodeInBackground(parsed, effectiveSnapshot)
            }
        }
    }

    private fun resolveEpisodeInBackground(
        episode: ParsedUrl.Episode,
        domSnapshot: CurrentPageDomSnapshot
    ): EpisodePlaybackProbeResult {
        var sawUnsupportedStream = false
        var sawSubscriberOnly = false
        var sawExplicit = false
        var bestFailure: DownloadFailureReason? = null
        val testedUrls = mutableSetOf<String>()
        var feedUrl = ""
        var showNameFallback = ""

        fun recordFailure(reason: DownloadFailureReason) {
            if (bestFailure == null ||
                (bestFailure == DownloadFailureReason.NotAudioFile &&
                    reason != DownloadFailureReason.NotAudioFile)
            ) {
                bestFailure = reason
            }
        }

        fun checkCandidate(rawCandidate: PageResolveResult?): PageResolveResult.Found? {
            if (rawCandidate == null) return null
            if (rawCandidate == PageResolveResult.UnsupportedStream) {
                sawUnsupportedStream = true
                return null
            }
            if (rawCandidate !is PageResolveResult.Found) return null
            if (!testedUrls.add(rawCandidate.audioUrl)) {
                return null
            }
            return when (val checked = finalizeCandidate(rawCandidate)) {
                is PageResolveResult.Found -> checked
                PageResolveResult.UnsupportedStream -> {
                    sawUnsupportedStream = true
                    null
                }
                is PageResolveResult.Unreachable -> {
                    recordFailure(checked.reason)
                    null
                }
                else -> null
            }
        }

        fun checkBatch(batch: CandidateBatch): PageResolveResult.Found? {
            if (batch.sawUnsupportedStream) {
                sawUnsupportedStream = true
            }
            if (batch.isSubscriberOnly) {
                sawSubscriberOnly = true
            }
            if (batch.isExplicit) {
                sawExplicit = true
            }
            if (feedUrl.isBlank() && batch.feedUrl.isNotBlank()) {
                feedUrl = batch.feedUrl
            }
            if (showNameFallback.isBlank() && batch.showName.isNotBlank()) {
                showNameFallback = batch.showName
            }
            for (cand in batch.candidates) {
                val enriched = if (cand.showName.isBlank() && showNameFallback.isNotBlank()) {
                    cand.copy(showName = showNameFallback)
                } else {
                    cand
                }
                checkCandidate(enriched)?.let { return it }
            }
            return null
        }

        fun toProbeResult(result: PageResolveResult): EpisodePlaybackProbeResult =
            EpisodePlaybackProbeResult(
                resolveResult = result,
                isSubscriberOnly = sawSubscriberOnly,
                isExplicit = sawExplicit
            )

        // 1. Zero-network fast-path from already rendered WebView DOM (strictly ID-verified)
        if (domSnapshot.ldJsonBlocks.isNotEmpty()) {
            val domLdBatch = parseLdJsonBlocks(
                blocks = domSnapshot.ldJsonBlocks,
                targetEpisodeId = episode.episodeId,
                allowUnmatchedSingle = false
            )
            checkBatch(domLdBatch)?.let { return toProbeResult(it) }
        }
        if (domSnapshot.serverDataJson.isNotBlank()) {
            val domTitleHint = cleanTitleHint(
                rawTitle = domSnapshot.headingTitle.ifBlank { domSnapshot.ogTitle },
                showName = showNameFallback
            )
            val domServerBatch = parseServerDataRawJson(
                rawJson = domSnapshot.serverDataJson,
                targetEpisodeId = episode.episodeId,
                fallbackTitle = domTitleHint
            )
            checkBatch(domServerBatch)?.let { return toProbeResult(it) }
        }

        // 2. iTunes Lookup API: Show lookup (latest 200 + feedUrl) & direct episodeId lookup (>200th episode)
        var matchedInShowLookup = false
        if (episode.showId.isNotEmpty()) {
            val showLookupUrl =
                "https://itunes.apple.com/lookup?id=${episode.showId}&country=${episode.country}&media=podcast&entity=podcastEpisode&limit=200"
            val lookupJson = fetchText(showLookupUrl, includeCookies = false)
            if (!lookupJson.isNullOrBlank()) {
                val outcome = parseLookupJson(lookupJson, episode.episodeId)
                matchedInShowLookup = outcome.matchedEpisode
                checkBatch(outcome.batch)?.let { return toProbeResult(it) }
            }
        }

        if (!matchedInShowLookup) {
            val epLookupUrl =
                "https://itunes.apple.com/lookup?id=${episode.episodeId}&country=${episode.country}&entity=podcastEpisode"
            var epJson = fetchText(epLookupUrl, includeCookies = false)
            var epOutcome = if (!epJson.isNullOrBlank()) {
                parseLookupJson(epJson, episode.episodeId)
            } else {
                LookupOutcome()
            }
            if (!epOutcome.matchedEpisode && episode.country != "us") {
                val usLookupUrl =
                    "https://itunes.apple.com/lookup?id=${episode.episodeId}&country=us&entity=podcastEpisode"
                epJson = fetchText(usLookupUrl, includeCookies = false)
                if (!epJson.isNullOrBlank()) {
                    epOutcome = parseLookupJson(epJson, episode.episodeId)
                }
            }
            checkBatch(epOutcome.batch)?.let { return toProbeResult(it) }
        }

        // 3. Server-rendered HTML fallback (ld+json & multi-candidate serialized-server-data)
        val html = fetchText(episode.originalUrl, includeCookies = true)
        if (!html.isNullOrBlank()) {
            checkBatch(
                parseLdJsonHtml(
                    html = html,
                    targetEpisodeId = episode.episodeId,
                    allowUnmatchedSingle = true
                )
            )?.let { return toProbeResult(it) }

            checkBatch(parseServerDataHtml(html, episode.episodeId))?.let { return toProbeResult(it) }
        }

        // 4. Streaming RSS feed fallback (supports large 30MB+ feeds without memory truncation)
        if (feedUrl.isNotBlank()) {
            val episodeTitleHint = resolveBestEpisodeTitleHint(
                html = html.orEmpty(),
                domSnapshot = domSnapshot,
                targetEpisodeId = episode.episodeId,
                showName = showNameFallback
            )
            if (episodeTitleHint.isNotBlank()) {
                val rssCandidates = streamRssFeedCandidates(
                    feedUrl = feedUrl,
                    targetTitle = episodeTitleHint,
                    showName = showNameFallback
                )
                for (rssCand in rssCandidates) {
                    checkCandidate(rssCand)?.let { return toProbeResult(it) }
                }
            }
        }

        val failure = bestFailure
        val finalResult = when {
            sawUnsupportedStream -> PageResolveResult.UnsupportedStream
            failure != null -> PageResolveResult.Unreachable(failure)
            else -> PageResolveResult.NotFound
        }
        return toProbeResult(finalResult)
    }

    private fun finalizeCandidate(candidate: PageResolveResult.Found): PageResolveResult {
        return when (val probe = preflightAudioUrl(candidate.audioUrl)) {
            is PreflightOutcome.Ready -> candidate.copy(
                audioUrl = probe.finalUrl,
                mimeType = probe.mimeType.ifBlank { candidate.mimeType },
                includeCookies = probe.includeCookies
            )

            PreflightOutcome.UnsupportedStream -> PageResolveResult.UnsupportedStream
            is PreflightOutcome.Failed -> PageResolveResult.Unreachable(probe.reason)
        }
    }

    private fun parseLookupJson(jsonText: String, targetEpisodeId: String): LookupOutcome {
        val targetTrackId = targetEpisodeId.toLongOrNull() ?: return LookupOutcome()
        return runCatching {
            val root = JSONObject(jsonText)
            val results = root.optJSONArray("results") ?: return LookupOutcome()
            var showNameFallback = ""
            var feedUrl = ""
            var matchedEpisode = false
            var sawStream = false
            var sawExplicit = false
            val candidates = mutableListOf<PageResolveResult.Found>()

            for (i in 0 until results.length()) {
                val item = results.optJSONObject(i) ?: continue
                if (item.optString("wrapperType") == "collection") {
                    showNameFallback = item.optString("collectionName").trim().ifBlank { showNameFallback }
                    feedUrl = item.optString("feedUrl").trim().ifBlank { feedUrl }
                    continue
                }
                if (item.optLong("trackId", -1L) == targetTrackId) {
                    matchedEpisode = true
                    val episodeUrl = item.optString("episodeUrl").trim()
                    val title = item.optString("trackName").trim()
                    val showName = item.optString("collectionName").trim().ifBlank { showNameFallback }
                    val itemFeedUrl = item.optString("feedUrl").trim()
                    val explicitness = item.optString("trackExplicitness").lowercase()
                    val advisory = item.optString("contentAdvisoryRating").lowercase()
                    if (explicitness == "explicit" || advisory == "explicit") {
                        sawExplicit = true
                    }
                    if (feedUrl.isBlank() && itemFeedUrl.isNotBlank()) {
                        feedUrl = itemFeedUrl
                    }
                    if (showNameFallback.isBlank() && showName.isNotBlank()) {
                        showNameFallback = showName
                    }
                    when {
                        PodcastWebViewManager.isDirectDownloadableHttpUrl(episodeUrl) ->
                            candidates.add(PageResolveResult.Found(episodeUrl, title, showName))
                        isStreamingManifestUrl(episodeUrl) ->
                            sawStream = true
                    }
                }
            }
            LookupOutcome(
                matchedEpisode = matchedEpisode,
                batch = CandidateBatch(
                    candidates = candidates,
                    sawUnsupportedStream = sawStream,
                    feedUrl = feedUrl,
                    showName = showNameFallback,
                    isExplicit = sawExplicit
                )
            )
        }.getOrDefault(LookupOutcome())
    }

    private fun parseLdJsonHtml(
        html: String,
        targetEpisodeId: String,
        allowUnmatchedSingle: Boolean
    ): CandidateBatch {
        val blocks = LD_JSON_SCRIPT_REGEX.findAll(html)
            .map { it.groupValues[1].trim() }
            .filter { it.isNotEmpty() }
            .toList()
        return parseLdJsonBlocks(blocks, targetEpisodeId, allowUnmatchedSingle)
    }

    private fun parseLdJsonBlocks(
        blocks: List<String>,
        targetEpisodeId: String,
        allowUnmatchedSingle: Boolean
    ): CandidateBatch {
        val matched = mutableListOf<LdEpisodeEntry>()
        val neutral = mutableListOf<LdEpisodeEntry>()

        for (rawJson in blocks) {
            val parsed = runCatching { JSONTokener(rawJson).nextValue() }.getOrNull() ?: continue
            collectLdEpisodes(parsed, targetEpisodeId, matched, neutral)
        }

        val chosen = when {
            matched.isNotEmpty() -> matched
            allowUnmatchedSingle && neutral.size == 1 -> neutral
            else -> emptyList()
        }

        val candidates = chosen.mapNotNull { it.found }
        val sawStream = chosen.any { it.isUnsupportedStream }
        val sawSubOnly = chosen.any { it.isSubscriberOnly }
        val showName = chosen.firstOrNull { it.showName.isNotBlank() }?.showName.orEmpty()
        return CandidateBatch(
            candidates = candidates,
            sawUnsupportedStream = sawStream,
            showName = showName,
            isSubscriberOnly = sawSubOnly
        )
    }

    private fun collectLdEpisodes(
        node: Any?,
        targetEpisodeId: String,
        matchedOut: MutableList<LdEpisodeEntry>,
        neutralOut: MutableList<LdEpisodeEntry>
    ) {
        when (node) {
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collectLdEpisodes(node.opt(i), targetEpisodeId, matchedOut, neutralOut)
                }
            }

            is JSONObject -> {
                val type = node.optString("@type", "")
                if (type.equals("PodcastEpisode", ignoreCase = true)) {
                    val mediaObj = node.optJSONObject("associatedMedia")
                        ?: node.optJSONArray("associatedMedia")?.optJSONObject(0)
                    val contentUrl = mediaObj?.optString("contentUrl").orEmpty().trim()
                        .ifBlank { node.optString("contentUrl").trim() }
                    val title = node.optString("name").trim()
                    val showName = node.optJSONObject("partOfSeries")?.optString("name").orEmpty().trim()

                    val found = if (PodcastWebViewManager.isDirectDownloadableHttpUrl(contentUrl)) {
                        PageResolveResult.Found(contentUrl, title, showName)
                    } else {
                        null
                    }
                    val isStream = found == null && isStreamingManifestUrl(contentUrl)
                    val isSubOnly = node.has("isAccessibleForFree") &&
                        !node.optBoolean("isAccessibleForFree", true)
                    val entry = LdEpisodeEntry(
                        title = title,
                        showName = showName,
                        found = found,
                        isUnsupportedStream = isStream,
                        isSubscriberOnly = isSubOnly
                    )

                    val extractedIds = extractEpisodeIdsFromLdObject(node)
                    when {
                        targetEpisodeId in extractedIds -> matchedOut.add(entry)
                        extractedIds.isEmpty() -> neutralOut.add(entry)
                        // Conflicting episode ID (e.g. stale SPA ld+json or other episode in @graph): ignore
                    }
                }

                val graph = node.optJSONArray("@graph")
                if (graph != null) {
                    collectLdEpisodes(graph, targetEpisodeId, matchedOut, neutralOut)
                }
            }
        }
    }

    private fun extractEpisodeIdsFromLdObject(node: JSONObject): Set<String> {
        val ids = mutableSetOf<String>()
        for (field in listOf("id", "identifier", "episodeId", "trackId")) {
            val v = node.opt(field)?.toString()?.trim().orEmpty()
            if (v.length >= 6 && v.all { it.isDigit() }) {
                ids.add(v)
            }
        }
        for (urlField in listOf("url", "@id")) {
            val rawUrl = node.optString(urlField).trim()
            if (rawUrl.isEmpty()) continue
            val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: continue
            val queryId = uri.getQueryParameter("i")?.trim().orEmpty()
            if (queryId.isNotEmpty() && queryId.all { it.isDigit() }) {
                ids.add(queryId)
            }
            val segments = uri.pathSegments
            val epIdx = segments.indexOf("episode")
            if (epIdx >= 0) {
                segments.drop(epIdx + 1)
                    .firstNotNullOfOrNull { SHOW_ID_SEGMENT_REGEX.matchEntire(it)?.groupValues?.get(1) }
                    ?.let(ids::add)
            }
        }
        return ids
    }

    private fun parseServerDataHtml(html: String, targetEpisodeId: String): CandidateBatch {
        val rawJson = SERVER_DATA_SCRIPT_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()
            ?: return CandidateBatch()
        val fallbackTitle = (OG_TITLE_REGEX_A.find(html) ?: OG_TITLE_REGEX_B.find(html))
            ?.groupValues?.getOrNull(1)
            ?.let(::decodeBasicHtmlEntities)?.trim().orEmpty()
        return parseServerDataRawJson(rawJson, targetEpisodeId, fallbackTitle)
    }

    private fun parseServerDataRawJson(
        rawJson: String,
        targetEpisodeId: String,
        fallbackTitle: String
    ): CandidateBatch {
        val root = runCatching { JSONTokener(rawJson).nextValue() }.getOrNull()
            ?: return CandidateBatch()
        val collector = ServerDataCollector(targetEpisodeId, fallbackTitle)
        collector.walk(root, currentShowName = "", inTargetEpisodeSubtree = false)
        return collector.toBatch()
    }

    private class ServerDataCollector(
        private val targetEpisodeId: String,
        private val fallbackTitle: String
    ) {
        private val matchedCandidates = mutableListOf<PageResolveResult.Found>()
        private val seenCandidateUrls = mutableSetOf<String>()
        private var sawUnsupportedStream = false
        private var sawSubscriberOnly = false
        private var sawExplicit = false
        private var discoveredFeedUrl = ""
        private var discoveredShowName = ""

        fun walk(node: Any?, currentShowName: String, inTargetEpisodeSubtree: Boolean) {
            when (node) {
                is JSONArray -> {
                    for (i in 0 until node.length()) {
                        walk(node.opt(i), currentShowName, inTargetEpisodeSubtree)
                    }
                }

                is JSONObject -> {
                    val showName = node.optString("podcastTitle").trim()
                        .ifBlank { node.optString("showTitle").trim() }
                        .ifBlank { node.optString("collectionName").trim() }
                        .ifBlank { currentShowName }
                    if (discoveredShowName.isBlank() && showName.isNotBlank()) {
                        discoveredShowName = showName
                    }
                    if (discoveredFeedUrl.isBlank()) {
                        val feed = node.optString("feedUrl").trim()
                        if (feed.startsWith("http://", ignoreCase = true) ||
                            feed.startsWith("https://", ignoreCase = true)
                        ) {
                            discoveredFeedUrl = feed
                        }
                    }

                    val matchesHere = matchesTargetEpisodeId(node)
                    val isDifferentEpisode = !matchesHere && hasDifferentEpisodeId(node)
                    val isTargetContext = when {
                        matchesHere -> true
                        isDifferentEpisode -> false
                        else -> inTargetEpisodeSubtree
                    }

                    if (isTargetContext) {
                        inspectObject(node, showName)
                    }

                    val keys = node.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val value = node.opt(key)
                        if (value is JSONObject || value is JSONArray) {
                            walk(value, showName, isTargetContext)
                        }
                    }
                }
            }
        }

        private fun inspectObject(obj: JSONObject, showName: String) {
            val objType = obj.optString("@type").ifBlank { obj.optString("type") }.lowercase()
            if (objType.contains("image") || objType.contains("artwork")) {
                return
            }
            if (obj.optBoolean("isSubscriberOnly", false) ||
                obj.optBoolean("subscriberOnly", false) ||
                obj.optBoolean("requiresSubscription", false)
            ) {
                sawSubscriberOnly = true
            }
            val offerType = obj.optString("offerType").lowercase()
            val kind = obj.optString("kind").lowercase()
            val priceType = obj.optString("priceType").lowercase()
            if (offerType.contains("subscription") ||
                kind.contains("subscriber") ||
                priceType.contains("subscription")
            ) {
                sawSubscriberOnly = true
            }
            val rating = obj.optString("contentRating")
                .ifBlank { obj.optString("contentAdvisoryRating") }
                .ifBlank { obj.optString("advisoryRating") }
                .trim()
                .lowercase()
            if (rating == "explicit" || rating == "e" || obj.optBoolean("isExplicit", false)) {
                sawExplicit = true
            }
            val title = obj.optString("title").trim()
                .ifBlank { obj.optString("name").trim() }
                .ifBlank { fallbackTitle }
            for (key in AUDIO_URL_KEYS) {
                val url = obj.optString(key).trim()
                if (url.isEmpty()) continue
                if (PodcastWebViewManager.isDirectDownloadableHttpUrl(url)) {
                    if (seenCandidateUrls.add(url)) {
                        matchedCandidates.add(PageResolveResult.Found(url, title, showName))
                    }
                } else if (isStreamingManifestUrl(url)) {
                    sawUnsupportedStream = true
                }
            }
        }

        private fun matchesTargetEpisodeId(obj: JSONObject): Boolean {
            val idFields = listOf("id", "episodeId", "trackId", "adamId")
            for (field in idFields) {
                val raw = obj.opt(field)?.toString()?.trim().orEmpty()
                if (raw == targetEpisodeId) {
                    return true
                }
            }
            if (obj.has("sections") || obj.has("shelves")) {
                return false
            }
            val urlField = obj.optString("url")
            if (urlField.isNotEmpty()) {
                val uri = runCatching { Uri.parse(urlField) }.getOrNull()
                val queryEpisodeId = uri?.getQueryParameter("i")?.trim()
                if (queryEpisodeId == targetEpisodeId) {
                    return true
                }
                val segments = uri?.pathSegments.orEmpty()
                val epIdx = segments.indexOf("episode")
                if (epIdx >= 0) {
                    val pathEpId = segments.drop(epIdx + 1)
                        .firstNotNullOfOrNull { SHOW_ID_SEGMENT_REGEX.matchEntire(it)?.groupValues?.get(1) }
                    if (pathEpId == targetEpisodeId) {
                        return true
                    }
                }
            }
            return false
        }

        private fun hasDifferentEpisodeId(obj: JSONObject): Boolean {
            val idFields = listOf("episodeId", "trackId", "adamId")
            for (field in idFields) {
                val raw = obj.opt(field)?.toString()?.trim().orEmpty()
                if (raw.length >= 6 && raw.all { it.isDigit() } && raw != targetEpisodeId) {
                    return true
                }
            }
            val urlField = obj.optString("url")
            if (urlField.isNotEmpty()) {
                val queryEpisodeId = runCatching { Uri.parse(urlField).getQueryParameter("i") }
                    .getOrNull()?.trim().orEmpty()
                if (queryEpisodeId.isNotEmpty() && queryEpisodeId != targetEpisodeId) {
                    return true
                }
            }
            return false
        }

        fun toBatch(): CandidateBatch {
            // Prefer URLs ending in explicit audio extensions over extensionless URLs (e.g. episodeUrl webpages)
            val prioritized = matchedCandidates.sortedByDescending { cand ->
                KNOWN_AUDIO_EXT_REGEX.matches(cand.audioUrl)
            }
            return CandidateBatch(
                candidates = prioritized,
                sawUnsupportedStream = sawUnsupportedStream,
                feedUrl = discoveredFeedUrl,
                showName = discoveredShowName,
                isSubscriberOnly = sawSubscriberOnly,
                isExplicit = sawExplicit
            )
        }
    }

    private fun preflightAudioUrl(initialUrl: String): PreflightOutcome {
        var currentUrl = sanitizeUrl(initialUrl)
        var useRange = true
        var useCookie = true
        var retriedWithoutCookie = false
        var retriedWithoutRange = false
        var redirects = 0

        while (redirects <= MAX_REDIRECTS) {
            val host = extractHost(currentUrl)
            var connection: HttpURLConnection? = null
            try {
                val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = TIMEOUT_MS
                    readTimeout = TIMEOUT_MS
                    instanceFollowRedirects = false
                    requestMethod = "GET"
                    val ua = PodcastWebViewManager.resolvedUserAgent
                    if (ua.isNotEmpty()) {
                        setRequestProperty("User-Agent", ua)
                    }
                    if (useRange) {
                        setRequestProperty("Range", "bytes=0-${PREFLIGHT_PEEK_BYTES - 1}")
                    }
                    if (useCookie) {
                        val cookie = CookieManager.getInstance().getCookie(currentUrl)
                        if (!cookie.isNullOrBlank()) {
                            setRequestProperty("Cookie", cookie)
                        }
                    }
                }
                connection = conn
                val code = conn.responseCode

                if (code in REDIRECT_STATUS_CODES) {
                    val location = conn.getHeaderField("Location")?.trim().orEmpty()
                    if (location.isEmpty()) {
                        return PreflightOutcome.Failed(DownloadFailureReason.ServerError(code, host))
                    }
                    val nextUrl = runCatching {
                        sanitizeUrl(URL(URL(currentUrl), location).toString())
                    }.getOrNull() ?: return PreflightOutcome.Failed(
                        DownloadFailureReason.ServerError(code, host)
                    )
                    if (isStreamingManifestUrl(nextUrl)) {
                        return PreflightOutcome.UnsupportedStream
                    }
                    if (!PodcastWebViewManager.isDirectDownloadableHttpUrl(nextUrl)) {
                        return PreflightOutcome.Failed(DownloadFailureReason.NotAudioFile)
                    }
                    currentUrl = nextUrl
                    redirects++
                    continue
                }

                if ((code == 401 || code == 403) && useCookie && !retriedWithoutCookie) {
                    val hasCookie = !CookieManager.getInstance().getCookie(currentUrl).isNullOrBlank()
                    if (hasCookie) {
                        useCookie = false
                        retriedWithoutCookie = true
                        continue
                    }
                }

                if (code == 416 && useRange && !retriedWithoutRange) {
                    useRange = false
                    retriedWithoutRange = true
                    continue
                }

                if (code in 200..299) {
                    val mime = conn.contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
                    if (isStreamingMimeType(mime)) {
                        return PreflightOutcome.UnsupportedStream
                    }
                    if (isNonAudioMimeType(mime)) {
                        return PreflightOutcome.Failed(DownloadFailureReason.NotAudioFile)
                    }

                    val peek = readUpTo(conn, PREFLIGHT_PEEK_BYTES)
                    if (peek.isEmpty() && conn.contentLengthLong == 0L) {
                        return PreflightOutcome.Failed(DownloadFailureReason.EmptyFile)
                    }
                    when (inspectPayloadHeader(peek)) {
                        PayloadCheck.STREAM_MANIFEST -> return PreflightOutcome.UnsupportedStream
                        PayloadCheck.NON_AUDIO -> return PreflightOutcome.Failed(DownloadFailureReason.NotAudioFile)
                        PayloadCheck.OK -> Unit
                    }

                    val finalUrl = tryUpgradeCleartextToHttps(currentUrl, useCookie) ?: currentUrl
                    val effectiveHasCookie = useCookie &&
                        !CookieManager.getInstance().getCookie(finalUrl).isNullOrBlank()
                    return PreflightOutcome.Ready(
                        finalUrl = finalUrl,
                        mimeType = mime,
                        includeCookies = effectiveHasCookie
                    )
                }

                Log.w(TAG, "Preflight HTTP $code for $currentUrl")
                return when (code) {
                    401, 403 -> PreflightOutcome.Failed(DownloadFailureReason.AccessDenied(code, host))
                    404, 410 -> PreflightOutcome.Failed(DownloadFailureReason.SourceGone(code, host))
                    else -> PreflightOutcome.Failed(DownloadFailureReason.ServerError(code, host))
                }
            } catch (e: SocketTimeoutException) {
                Log.w(TAG, "Preflight timeout for $currentUrl: ${e.message}")
                return PreflightOutcome.Failed(DownloadFailureReason.NetworkTimeout(host))
            } catch (e: SSLException) {
                Log.w(TAG, "Preflight SSL error for $currentUrl: ${e.message}")
                return PreflightOutcome.Failed(DownloadFailureReason.SslError(host))
            } catch (e: UnknownHostException) {
                Log.w(TAG, "Preflight DNS error for $currentUrl: ${e.message}")
                return PreflightOutcome.Failed(DownloadFailureReason.DnsError(host))
            } catch (e: IOException) {
                Log.w(TAG, "Preflight IO error for $currentUrl: ${e.message}")
                return PreflightOutcome.Failed(
                    DownloadFailureReason.NetworkError(host, e.message.orEmpty())
                )
            } catch (e: Exception) {
                Log.w(TAG, "Preflight unexpected error for $currentUrl: ${e.message}")
                return PreflightOutcome.Failed(
                    DownloadFailureReason.NetworkError(host, e.message.orEmpty())
                )
            } finally {
                connection?.disconnect()
            }
        }
        return PreflightOutcome.Failed(DownloadFailureReason.TooManyRedirects)
    }

    private fun tryUpgradeCleartextToHttps(url: String, useCookie: Boolean): String? {
        if (!url.startsWith("http://", ignoreCase = true)) {
            return null
        }
        val httpsUrl = "https://" + url.substring(7)
        var connection: HttpURLConnection? = null
        return try {
            val conn = (URL(httpsUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = HTTPS_UPGRADE_TIMEOUT_MS
                readTimeout = HTTPS_UPGRADE_TIMEOUT_MS
                instanceFollowRedirects = true
                requestMethod = "GET"
                val ua = PodcastWebViewManager.resolvedUserAgent
                if (ua.isNotEmpty()) {
                    setRequestProperty("User-Agent", ua)
                }
                setRequestProperty("Range", "bytes=0-255")
                if (useCookie) {
                    val cookie = CookieManager.getInstance().getCookie(httpsUrl)
                    if (!cookie.isNullOrBlank()) {
                        setRequestProperty("Cookie", cookie)
                    }
                }
            }
            connection = conn
            val code = conn.responseCode
            val mime = conn.contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            if (code in 200..299 && !isStreamingMimeType(mime) && !isNonAudioMimeType(mime)) {
                val peek = readUpTo(conn, 256)
                if (inspectPayloadHeader(peek) == PayloadCheck.OK) {
                    conn.url?.toString()?.takeIf { it.startsWith("https://", ignoreCase = true) }
                        ?: httpsUrl
                } else {
                    null
                }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun readUpTo(conn: HttpURLConnection, maxBytes: Int): ByteArray {
        val stream = runCatching { conn.inputStream }.getOrNull() ?: return ByteArray(0)
        return stream.use { input ->
            val buf = ByteArray(maxBytes)
            var offset = 0
            while (offset < maxBytes) {
                val read = input.read(buf, offset, maxBytes - offset)
                if (read == -1) break
                offset += read
            }
            if (offset == maxBytes) buf else buf.copyOf(offset)
        }
    }

    private fun hasKnownAudioMagicBytes(bytes: ByteArray): Boolean {
        if (bytes.size >= 3 &&
            bytes[0] == 'I'.code.toByte() &&
            bytes[1] == 'D'.code.toByte() &&
            bytes[2] == '3'.code.toByte()
        ) {
            return true
        }
        if (bytes.size >= 2 &&
            (bytes[0].toInt() and 0xFF) == 0xFF &&
            (bytes[1].toInt() and 0xE0) == 0xE0
        ) {
            return true
        }
        if (bytes.size >= 8 &&
            bytes[4] == 'f'.code.toByte() &&
            bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() &&
            bytes[7] == 'p'.code.toByte()
        ) {
            return true
        }
        if (bytes.size >= 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            val b3 = bytes[3].toInt() and 0xFF
            if (b0 == 'O'.code && b1 == 'g'.code && b2 == 'g'.code && b3 == 'S'.code) return true
            if (b0 == 'R'.code && b1 == 'I'.code && b2 == 'F'.code && b3 == 'F'.code) return true
            if (b0 == 'f'.code && b1 == 'L'.code && b2 == 'a'.code && b3 == 'C'.code) return true
            if (b0 == 0x1A && b1 == 0x45 && b2 == 0xDF && b3 == 0xA3) return true
        }
        return false
    }

    private fun inspectPayloadHeader(bytes: ByteArray): PayloadCheck {
        if (bytes.isEmpty()) return PayloadCheck.OK
        if (hasKnownAudioMagicBytes(bytes)) return PayloadCheck.OK
        val text = String(bytes, Charsets.UTF_8)
            .removePrefix("\uFEFF")
            .trimStart()
            .lowercase()
        return when {
            text.startsWith("#extm3u") -> PayloadCheck.STREAM_MANIFEST
            text.startsWith("<mpd") || text.contains("<mpd ") -> PayloadCheck.STREAM_MANIFEST
            text.startsWith("<!doctype html") ||
                text.startsWith("<html") ||
                text.startsWith("<head") ||
                text.startsWith("<body") ||
                (text.startsWith("<!--") && text.contains("<html")) ||
                (text.startsWith("<?xml") && text.contains("<html")) -> PayloadCheck.NON_AUDIO
            else -> PayloadCheck.OK
        }
    }

    private fun sanitizeUrl(url: String): String =
        url.trim().replace(" ", "%20")

    private fun extractHost(url: String): String =
        runCatching { Uri.parse(url).host.orEmpty() }.getOrDefault("")

    private enum class PayloadCheck {
        OK,
        STREAM_MANIFEST,
        NON_AUDIO
    }

    private fun isStreamingMimeType(mime: String): Boolean =
        mime == "application/vnd.apple.mpegurl" ||
            mime == "application/x-mpegurl" ||
            mime == "application/dash+xml"

    private fun isNonAudioMimeType(mime: String): Boolean =
        mime.startsWith("text/") ||
            mime.startsWith("image/") ||
            mime == "application/json" ||
            mime == "application/xhtml+xml"

    private fun resolveBestEpisodeTitleHint(
        html: String,
        domSnapshot: CurrentPageDomSnapshot,
        targetEpisodeId: String,
        showName: String
    ): String {
        if (domSnapshot.ldJsonBlocks.isNotEmpty()) {
            val matched = mutableListOf<LdEpisodeEntry>()
            val neutral = mutableListOf<LdEpisodeEntry>()
            for (raw in domSnapshot.ldJsonBlocks) {
                val parsed = runCatching { JSONTokener(raw).nextValue() }.getOrNull() ?: continue
                collectLdEpisodes(parsed, targetEpisodeId, matched, neutral)
            }
            val domLdTitle = matched.firstOrNull { it.title.isNotBlank() }?.title.orEmpty()
            if (domLdTitle.isNotBlank()) return domLdTitle
        }

        if (html.isNotBlank()) {
            val matched = mutableListOf<LdEpisodeEntry>()
            val neutral = mutableListOf<LdEpisodeEntry>()
            for (match in LD_JSON_SCRIPT_REGEX.findAll(html)) {
                val raw = match.groupValues[1].trim()
                if (raw.isEmpty()) continue
                val parsed = runCatching { JSONTokener(raw).nextValue() }.getOrNull() ?: continue
                collectLdEpisodes(parsed, targetEpisodeId, matched, neutral)
            }
            val htmlLdTitle = (matched.firstOrNull { it.title.isNotBlank() }
                ?: neutral.singleOrNull()?.takeIf { it.title.isNotBlank() })?.title.orEmpty()
            if (htmlLdTitle.isNotBlank()) return htmlLdTitle
        }

        if (domSnapshot.headingTitle.isNotBlank() &&
            !domSnapshot.headingTitle.equals(showName, ignoreCase = true) &&
            !domSnapshot.headingTitle.equals("Apple Podcasts", ignoreCase = true)
        ) {
            return domSnapshot.headingTitle
        }

        val rawOg = if (html.isNotBlank()) {
            (OG_TITLE_REGEX_A.find(html) ?: OG_TITLE_REGEX_B.find(html))
                ?.groupValues?.getOrNull(1)
                ?.let(::decodeBasicHtmlEntities)
                ?.trim()
                .orEmpty()
        } else {
            ""
        }

        val fallbackRaw = rawOg
            .ifBlank { domSnapshot.ogTitle }
            .ifBlank { domSnapshot.documentTitle }
        return cleanTitleHint(fallbackRaw, showName)
    }

    private fun cleanTitleHint(rawTitle: String, showName: String): String {
        if (rawTitle.isBlank()) return ""
        var cleaned = rawTitle.trim()
            .removeSuffix(" - Apple Podcasts")
            .removeSuffix(" — Apple Podcasts")
            .removeSuffix(" - Apple 播客")
            .removeSuffix(" — Apple 播客")
            .trim()
        if (showName.isNotBlank()) {
            cleaned = cleaned
                .removeSuffix(" - $showName")
                .removeSuffix(" — $showName")
                .removeSuffix(" | $showName")
                .trim()
        }
        return cleaned
    }

    private fun streamRssFeedCandidates(
        feedUrl: String,
        targetTitle: String,
        showName: String
    ): List<PageResolveResult.Found> {
        val targetNorm = normalizeTitleForMatch(targetTitle)
        if (targetNorm.isEmpty()) return emptyList()

        var connection: HttpURLConnection? = null
        var exactMatch: PageResolveResult.Found? = null
        var fuzzyMatch: PageResolveResult.Found? = null

        try {
            val conn = (URL(feedUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = true
                requestMethod = "GET"
                val ua = PodcastWebViewManager.resolvedUserAgent
                if (ua.isNotEmpty()) {
                    setRequestProperty("User-Agent", ua)
                }
                setRequestProperty(
                    "Accept",
                    "application/rss+xml,application/xml,text/xml;q=0.9,*/*;q=0.8"
                )
            }
            connection = conn
            if (conn.responseCode !in 200..299) {
                Log.w(TAG, "HTTP ${conn.responseCode} while streaming RSS $feedUrl")
                return emptyList()
            }

            conn.inputStream.use { rawInput ->
                val boundedInput = BoundedInputStream(rawInput, MAX_RSS_STREAM_BYTES)
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                parser.setInput(boundedInput, null)

                var inItem = false
                var itemTitle = ""
                var itemItunesTitle = ""
                var enclosureUrl = ""
                var enclosureType = ""

                var eventType = parser.eventType
                while (eventType != XmlPullParser.END_DOCUMENT) {
                    when (eventType) {
                        XmlPullParser.START_TAG -> {
                            val tag = parser.name.lowercase()
                            when {
                                tag == "item" -> {
                                    inItem = true
                                    itemTitle = ""
                                    itemItunesTitle = ""
                                    enclosureUrl = ""
                                    enclosureType = ""
                                }

                                inItem && tag == "title" -> {
                                    itemTitle = readParserText(parser)
                                }

                                inItem && tag == "itunes:title" -> {
                                    itemItunesTitle = readParserText(parser)
                                }

                                inItem && tag == "enclosure" -> {
                                    if (enclosureUrl.isEmpty()) {
                                        enclosureUrl =
                                            parser.getAttributeValue(null, "url")?.trim().orEmpty()
                                        enclosureType = parser.getAttributeValue(null, "type")
                                            ?.trim()?.lowercase().orEmpty()
                                    }
                                }
                            }
                        }

                        XmlPullParser.END_TAG -> {
                            if (inItem && parser.name.equals("item", ignoreCase = true)) {
                                inItem = false
                                if (PodcastWebViewManager.isDirectDownloadableHttpUrl(enclosureUrl)) {
                                    val candidates = listOf(itemTitle, itemItunesTitle)
                                        .filter { it.isNotBlank() }
                                    val displayTitle = itemTitle
                                        .ifBlank { itemItunesTitle }
                                        .ifBlank { targetTitle }
                                    for (cand in candidates) {
                                        val candNorm = normalizeTitleForMatch(cand)
                                        if (candNorm == targetNorm) {
                                            exactMatch = PageResolveResult.Found(
                                                audioUrl = enclosureUrl,
                                                title = displayTitle,
                                                showName = showName,
                                                mimeType = enclosureType
                                            )
                                            break
                                        }
                                        if (fuzzyMatch == null &&
                                            targetNorm.length >= 6 &&
                                            candNorm.length >= 6 &&
                                            (candNorm.contains(targetNorm) || targetNorm.contains(candNorm))
                                        ) {
                                            fuzzyMatch = PageResolveResult.Found(
                                                audioUrl = enclosureUrl,
                                                title = displayTitle,
                                                showName = showName,
                                                mimeType = enclosureType
                                            )
                                        }
                                    }
                                    if (exactMatch != null) {
                                        break
                                    }
                                }
                            }
                        }
                    }
                    eventType = parser.next()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "RSS stream parse warning for $feedUrl: ${e.message}")
        } finally {
            connection?.disconnect()
        }

        return listOfNotNull(exactMatch, fuzzyMatch).distinctBy { it.audioUrl }
    }

    private class BoundedInputStream(
        private val delegate: InputStream,
        private val maxBytes: Long
    ) : InputStream() {
        private var bytesRead: Long = 0L

        override fun read(): Int {
            if (bytesRead >= maxBytes) return -1
            val b = delegate.read()
            if (b != -1) bytesRead++
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (bytesRead >= maxBytes) return -1
            val allowed = minOf(len.toLong(), maxBytes - bytesRead).toInt()
            val n = delegate.read(b, off, allowed)
            if (n > 0) bytesRead += n
            return n
        }

        override fun close() {
            delegate.close()
        }
    }

    private fun readParserText(parser: XmlPullParser): String {
        val sb = StringBuilder()
        var depth = 1
        while (depth > 0) {
            when (parser.next()) {
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> sb.append(parser.text.orEmpty())
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return sb.toString().trim()
    }

    private fun normalizeTitleForMatch(title: String): String =
        NORMALIZE_TITLE_REGEX.replace(title.trim().lowercase(), "")

    private fun fetchText(
        urlString: String,
        includeCookies: Boolean,
        maxBytes: Int = MAX_TEXT_BYTES
    ): String? {
        var connection: HttpURLConnection? = null
        return try {
            val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = true
                requestMethod = "GET"
                val ua = PodcastWebViewManager.resolvedUserAgent
                if (ua.isNotEmpty()) {
                    setRequestProperty("User-Agent", ua)
                }
                setRequestProperty("Accept", "text/html,application/xml,application/rss+xml,application/json;q=0.9,*/*;q=0.8")
                setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                if (includeCookies) {
                    val cookie = CookieManager.getInstance().getCookie(urlString)
                    if (!cookie.isNullOrBlank()) {
                        setRequestProperty("Cookie", cookie)
                    }
                }
            }
            connection = conn
            if (conn.responseCode !in 200..299) {
                Log.w(TAG, "HTTP ${conn.responseCode} while resolving $urlString")
                return null
            }
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    total += read
                    if (total > maxBytes) {
                        Log.w(TAG, "Response exceeded $maxBytes bytes for $urlString; truncating")
                        break
                    }
                    out.write(buffer, 0, read)
                }
                out.toString(Charsets.UTF_8.name())
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error resolving $urlString: ${e.message}")
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun parseApplePodcastsEpisodeUrl(rawUrl: String): ParsedUrl {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ParsedUrl.Invalid

        val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return ParsedUrl.Invalid
        val host = uri.host?.lowercase() ?: return ParsedUrl.Invalid
        if (host != "podcasts.apple.com" && !host.endsWith(".podcasts.apple.com")) {
            return ParsedUrl.Invalid
        }

        val segments = uri.pathSegments
        val podcastIdx = segments.indexOf("podcast")
        if (podcastIdx >= 0) {
            val country = if (podcastIdx == 1 && segments[0].length == 2) {
                segments[0].lowercase()
            } else {
                "us"
            }
            val showId = segments.drop(podcastIdx + 1)
                .firstNotNullOfOrNull { SHOW_ID_SEGMENT_REGEX.matchEntire(it)?.groupValues?.get(1) }
                ?: return ParsedUrl.Invalid

            val episodeId = uri.getQueryParameter("i")?.trim().orEmpty()
            if (episodeId.isEmpty() || !episodeId.all { it.isDigit() }) {
                return ParsedUrl.ShowOnly
            }
            return ParsedUrl.Episode(
                originalUrl = trimmed,
                country = country,
                showId = showId,
                episodeId = episodeId
            )
        }

        val episodeIdx = segments.indexOf("episode")
        if (episodeIdx >= 0) {
            val country = if (episodeIdx == 1 && segments[0].length == 2) {
                segments[0].lowercase()
            } else {
                "us"
            }
            val episodeId = segments.drop(episodeIdx + 1)
                .firstNotNullOfOrNull { SHOW_ID_SEGMENT_REGEX.matchEntire(it)?.groupValues?.get(1) }
                ?: return ParsedUrl.Invalid
            return ParsedUrl.Episode(
                originalUrl = trimmed,
                country = country,
                showId = "",
                episodeId = episodeId
            )
        }

        return ParsedUrl.Invalid
    }

    private fun isStreamingManifestUrl(url: String): Boolean {
        val lower = url.trim().lowercase()
        if (lower.startsWith("blob:")) return true
        val path = runCatching { Uri.parse(lower).path }.getOrNull().orEmpty()
        return path.endsWith(".m3u8") || path.endsWith(".mpd")
    }

    private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

    private fun decodeBasicHtmlEntities(text: String): String {
        val namedDecoded = text
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&#x27;", "'", ignoreCase = true)
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
        return NUMERIC_ENTITY_REGEX.replace(namedDecoded) { match ->
            val raw = match.groupValues[1]
            val codePoint = if (raw.startsWith("x", ignoreCase = true)) {
                raw.substring(1).toIntOrNull(16)
            } else {
                raw.toIntOrNull(10)
            }
            if (codePoint != null && Character.isValidCodePoint(codePoint)) {
                String(Character.toChars(codePoint))
            } else {
                match.value
            }
        }
    }

    private data class CandidateBatch(
        val candidates: List<PageResolveResult.Found> = emptyList(),
        val sawUnsupportedStream: Boolean = false,
        val feedUrl: String = "",
        val showName: String = "",
        val isSubscriberOnly: Boolean = false,
        val isExplicit: Boolean = false
    )

    private data class LdEpisodeEntry(
        val title: String,
        val showName: String,
        val found: PageResolveResult.Found?,
        val isUnsupportedStream: Boolean,
        val isSubscriberOnly: Boolean = false
    )

    private data class LookupOutcome(
        val matchedEpisode: Boolean = false,
        val batch: CandidateBatch = CandidateBatch()
    )

    private sealed interface PreflightOutcome {
        data class Ready(
            val finalUrl: String,
            val mimeType: String,
            val includeCookies: Boolean
        ) : PreflightOutcome

        data object UnsupportedStream : PreflightOutcome
        data class Failed(val reason: DownloadFailureReason) : PreflightOutcome
    }

    private sealed interface ParsedUrl {
        data object Invalid : ParsedUrl
        data object ShowOnly : ParsedUrl
        data class Episode(
            val originalUrl: String,
            val country: String,
            val showId: String,
            val episodeId: String
        ) : ParsedUrl
    }
}
