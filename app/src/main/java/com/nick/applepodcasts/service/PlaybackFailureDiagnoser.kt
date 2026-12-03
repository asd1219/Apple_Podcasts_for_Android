package com.nick.applepodcasts.service

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.webkit.WebViewClient
import com.nick.applepodcasts.R
import com.nick.applepodcasts.webview.CurrentPageDomSnapshot
import java.util.concurrent.atomic.AtomicLong

data class PlaybackFailureSignal(
    val type: String = "",
    val blockedUrl: String = "",
    val audioUrl: String = "",
    val episodeUrl: String = "",
    val episodeTitle: String = "",
    val mediaErrorCode: Int = 0,
    val mediaErrorMessage: String = "",
    val isSubscriberOnly: Boolean = false,
    val isExplicit: Boolean = false,
    val isSignedOut: Boolean = false,
    val drmKeySystem: String = "",
    val apiErrorStatus: Int = 0
)

data class SubresourceErrorRecord(
    val url: String,
    val host: String,
    val httpCode: Int = 0,
    val netErrorCode: Int = 0,
    val netErrorDesc: String = "",
    val isRangeOrAudio: Boolean = false,
    val isAppleApi: Boolean = false,
    val timestampElapsedMs: Long = 0L
)

data class PlaybackIssueAlert(
    val id: Long,
    val title: String,
    val message: String
)

object PlaybackFailureDiagnoser {

    private const val RECENT_SUBRESOURCE_WINDOW_MS = 12_000L
    private val alertIdCounter = AtomicLong(1L)

    private val SUBSCRIPTION_URL_KEYWORDS = listOf(
        "subscribe",
        "subscription",
        "offer",
        "upsell",
        "buy",
        "trial",
        "carrier"
    )

    fun diagnoseImmediateAppRedirect(
        context: Context,
        blockedUri: Uri,
        hintSubscriber: Boolean = false
    ): PlaybackIssueAlert {
        val raw = blockedUri.toString().lowercase()
        val isSubscriptionAction = hintSubscriber ||
            SUBSCRIPTION_URL_KEYWORDS.any { keyword -> raw.contains(keyword) }

        return if (isSubscriptionAction) {
            alert(
                title = context.getString(R.string.playback_err_title_app_subscribe),
                message = context.getString(R.string.playback_err_msg_app_subscribe)
            )
        } else {
            alert(
                title = context.getString(R.string.playback_err_title_app_open),
                message = context.getString(R.string.playback_err_msg_app_open)
            )
        }
    }

    suspend fun diagnose(
        context: Context,
        signal: PlaybackFailureSignal,
        recentErrors: List<SubresourceErrorRecord>,
        snapshotProvider: suspend () -> CurrentPageDomSnapshot
    ): PlaybackIssueAlert {
        val nowElapsed = SystemClock.elapsedRealtime()
        val freshErrors = recentErrors.filter {
            nowElapsed - it.timestampElapsedMs in 0..RECENT_SUBRESOURCE_WINDOW_MS
        }

        // 1. Blocked app jump / subscription upsell buttons
        when (signal.type) {
            "app_scheme_blocked", "open_in_app_blocked" -> {
                val uri = runCatching { Uri.parse(signal.blockedUrl) }.getOrNull() ?: Uri.EMPTY
                return diagnoseImmediateAppRedirect(context, uri, signal.isSubscriberOnly)
            }

            "subscriber_upsell" -> {
                return subscriberAlert(context, signal.isSignedOut)
            }
        }

        // 2. DRM / FairPlay unsupported on Android WebView
        if (signal.type == "drm_unsupported" || signal.drmKeySystem.isNotBlank()) {
            return alert(
                title = context.getString(R.string.playback_err_title_drm),
                message = context.getString(R.string.playback_err_msg_drm)
            )
        }

        // 3. Match recent WebViewClient subresource audio errors (captures exact HTTP status / net::ERR_*)
        val matchedAudioErr = findMatchingAudioSubresourceError(signal.audioUrl, freshErrors)
        if (matchedAudioErr != null) {
            if ((matchedAudioErr.httpCode == 401 || matchedAudioErr.httpCode == 403) &&
                signal.isSubscriberOnly
            ) {
                return subscriberAlert(context, signal.isSignedOut)
            }
            formatSubresourceAudioError(context, matchedAudioErr)?.let { return it }
        }

        // 4. DOM & Apple Media API entitlement checks
        if (signal.isSubscriberOnly) {
            return subscriberAlert(context, signal.isSignedOut)
        }
        if (signal.isExplicit && signal.isSignedOut) {
            return explicitAlert(context, isSignedOut = true)
        }

        val apiStatus = signal.apiErrorStatus.takeIf { it > 0 }
            ?: freshErrors.lastOrNull { it.isAppleApi && it.httpCode in setOf(401, 402, 403) }?.httpCode
            ?: 0
        if (apiStatus in setOf(401, 402, 403)) {
            if (signal.isExplicit) {
                return explicitAlert(context, signal.isSignedOut)
            }
            return alert(
                title = context.getString(R.string.playback_err_title_auth),
                message = if (signal.isSignedOut) {
                    context.getString(R.string.playback_err_msg_api_auth_signed_out, apiStatus)
                } else {
                    context.getString(R.string.playback_err_msg_api_auth_signed_in, apiStatus)
                }
            )
        }

        // 5. Direct preflight probe if JS already captured an HTTP(S) audio URL
        val rawAudioUrl = signal.audioUrl.trim()
        if (rawAudioUrl.startsWith("http://", ignoreCase = true) ||
            rawAudioUrl.startsWith("https://", ignoreCase = true)
        ) {
            when (val directProbe = PageAudioResolver.probeAudioUrl(rawAudioUrl)) {
                is PageResolveResult.Unreachable -> {
                    return formatDownloadFailureReason(context, directProbe.reason)
                }

                PageResolveResult.UnsupportedStream -> {
                    return alert(
                        title = context.getString(R.string.playback_err_title_drm),
                        message = context.getString(R.string.playback_err_msg_drm)
                    )
                }

                is PageResolveResult.Found -> {
                    val host = extractHostOrFallback(context, directProbe.audioUrl)
                    return alert(
                        title = context.getString(R.string.playback_err_title_decode),
                        message = context.getString(R.string.playback_err_msg_decode, host)
                    )
                }

                else -> Unit
            }
        }

        // 6. Full episode probe (DOM serverData / iTunes Lookup / HTML / RSS)
        val domSnapshot = snapshotProvider()
        val targetEpUrl = signal.episodeUrl.ifBlank { domSnapshot.url }
        val episodeProbe = PageAudioResolver.probeEpisode(domSnapshot, targetEpUrl)

        if (episodeProbe.isSubscriberOnly) {
            return subscriberAlert(context, signal.isSignedOut)
        }

        when (val resolved = episodeProbe.resolveResult) {
            is PageResolveResult.Unreachable -> {
                return formatDownloadFailureReason(context, resolved.reason)
            }

            PageResolveResult.UnsupportedStream -> {
                return alert(
                    title = context.getString(R.string.playback_err_title_drm),
                    message = context.getString(R.string.playback_err_msg_drm)
                )
            }

            is PageResolveResult.Found -> {
                if (episodeProbe.isExplicit && signal.isSignedOut) {
                    return explicitAlert(context, isSignedOut = true)
                }
                val host = extractHostOrFallback(context, resolved.audioUrl)
                return alert(
                    title = context.getString(R.string.playback_err_title_decode),
                    message = context.getString(R.string.playback_err_msg_decode, host)
                )
            }

            else -> {
                if (episodeProbe.isExplicit || signal.isExplicit) {
                    return explicitAlert(context, signal.isSignedOut)
                }
                if (rawAudioUrl.startsWith("blob:", ignoreCase = true)) {
                    return subscriberAlert(context, signal.isSignedOut)
                }
            }
        }

        return alert(
            title = context.getString(R.string.playback_err_title_generic),
            message = context.getString(R.string.playback_err_msg_generic)
        )
    }

    private fun findMatchingAudioSubresourceError(
        audioUrl: String,
        freshErrors: List<SubresourceErrorRecord>
    ): SubresourceErrorRecord? {
        val audioCandidates = freshErrors.filter { it.isRangeOrAudio && !it.isAppleApi }
        if (audioCandidates.isEmpty()) {
            return null
        }
        val targetHost = runCatching { Uri.parse(audioUrl).host?.lowercase().orEmpty() }
            .getOrDefault("")
        if (targetHost.isNotEmpty()) {
            audioCandidates.lastOrNull { it.host.equals(targetHost, ignoreCase = true) }
                ?.let { return it }
        }
        // Redirected audio streams (e.g. podtrac -> megaphone) fail on the final host
        return audioCandidates.lastOrNull()
    }

    private fun formatSubresourceAudioError(
        context: Context,
        err: SubresourceErrorRecord
    ): PlaybackIssueAlert? {
        val host = err.host.ifBlank { context.getString(R.string.common_unknown_host) }
        if (err.httpCode > 0) {
            return when (err.httpCode) {
                401, 403 -> alert(
                    title = context.getString(R.string.playback_err_title_access_denied),
                    message = context.getString(
                        R.string.playback_err_msg_access_denied,
                        err.httpCode,
                        host
                    )
                )

                451 -> alert(
                    title = context.getString(R.string.playback_err_title_access_denied),
                    message = context.getString(
                        R.string.playback_err_msg_geo_blocked,
                        err.httpCode,
                        host
                    )
                )

                404, 410 -> alert(
                    title = context.getString(R.string.playback_err_title_source_gone),
                    message = context.getString(
                        R.string.playback_err_msg_source_gone,
                        err.httpCode,
                        host
                    )
                )

                in 500..599 -> alert(
                    title = context.getString(R.string.playback_err_title_server),
                    message = context.getString(
                        R.string.playback_err_msg_server,
                        err.httpCode,
                        host
                    )
                )

                else -> null
            }
        }

        val desc = err.netErrorDesc.uppercase()
        if (desc.contains("ERR_ABORTED")) {
            return null
        }
        return when {
            err.netErrorCode == WebViewClient.ERROR_HOST_LOOKUP ||
                desc.contains("NAME_NOT_RESOLVED") -> alert(
                title = context.getString(R.string.playback_err_title_network),
                message = context.getString(R.string.playback_err_msg_dns, host)
            )

            err.netErrorCode == WebViewClient.ERROR_FAILED_SSL_HANDSHAKE ||
                desc.contains("SSL") ||
                desc.contains("CERT") -> alert(
                title = context.getString(R.string.playback_err_title_network),
                message = context.getString(R.string.playback_err_msg_ssl, host)
            )

            err.netErrorCode == WebViewClient.ERROR_TIMEOUT ||
                err.netErrorCode == WebViewClient.ERROR_CONNECT ||
                err.netErrorCode == WebViewClient.ERROR_IO ||
                desc.contains("TIMED_OUT") ||
                desc.contains("CONNECTION_") ||
                desc.contains("ADDRESS_UNREACHABLE") ||
                desc.contains("NETWORK_") -> alert(
                title = context.getString(R.string.playback_err_title_network),
                message = context.getString(R.string.playback_err_msg_timeout, host)
            )

            else -> null
        }
    }

    private fun formatDownloadFailureReason(
        context: Context,
        reason: DownloadFailureReason
    ): PlaybackIssueAlert {
        val unknownHost = context.getString(R.string.common_unknown_host)
        return when (reason) {
            is DownloadFailureReason.AccessDenied -> alert(
                title = context.getString(R.string.playback_err_title_access_denied),
                message = context.getString(
                    R.string.playback_err_msg_access_denied,
                    reason.httpCode,
                    reason.host.ifBlank { unknownHost }
                )
            )

            is DownloadFailureReason.SourceGone -> alert(
                title = context.getString(R.string.playback_err_title_source_gone),
                message = context.getString(
                    R.string.playback_err_msg_source_gone,
                    reason.httpCode,
                    reason.host.ifBlank { unknownHost }
                )
            )

            is DownloadFailureReason.ServerError -> alert(
                title = context.getString(R.string.playback_err_title_server),
                message = context.getString(
                    R.string.playback_err_msg_server,
                    reason.httpCode,
                    reason.host.ifBlank { unknownHost }
                )
            )

            is DownloadFailureReason.NetworkTimeout -> alert(
                title = context.getString(R.string.playback_err_title_network),
                message = context.getString(
                    R.string.playback_err_msg_timeout,
                    reason.host.ifBlank { unknownHost }
                )
            )

            is DownloadFailureReason.DnsError -> alert(
                title = context.getString(R.string.playback_err_title_network),
                message = context.getString(
                    R.string.playback_err_msg_dns,
                    reason.host.ifBlank { unknownHost }
                )
            )

            is DownloadFailureReason.SslError -> alert(
                title = context.getString(R.string.playback_err_title_network),
                message = context.getString(
                    R.string.playback_err_msg_ssl,
                    reason.host.ifBlank { unknownHost }
                )
            )

            is DownloadFailureReason.NetworkError -> alert(
                title = context.getString(R.string.playback_err_title_network),
                message = context.getString(
                    R.string.playback_err_msg_timeout,
                    reason.host.ifBlank { unknownHost }
                )
            )

            DownloadFailureReason.TooManyRedirects,
            DownloadFailureReason.NotAudioFile,
            DownloadFailureReason.EmptyFile -> alert(
                title = context.getString(R.string.playback_err_title_generic),
                message = context.getString(R.string.playback_err_msg_generic)
            )
        }
    }

    private fun subscriberAlert(context: Context, isSignedOut: Boolean): PlaybackIssueAlert =
        alert(
            title = context.getString(R.string.playback_err_title_subscriber),
            message = if (isSignedOut) {
                context.getString(R.string.playback_err_msg_subscriber_signed_out)
            } else {
                context.getString(R.string.playback_err_msg_subscriber_signed_in)
            }
        )

    private fun explicitAlert(context: Context, isSignedOut: Boolean): PlaybackIssueAlert =
        alert(
            title = context.getString(R.string.playback_err_title_explicit),
            message = if (isSignedOut) {
                context.getString(R.string.playback_err_msg_explicit_signed_out)
            } else {
                context.getString(R.string.playback_err_msg_explicit_signed_in)
            }
        )

    private fun extractHostOrFallback(context: Context, url: String): String =
        runCatching { Uri.parse(url).host.orEmpty() }
            .getOrDefault("")
            .ifBlank { context.getString(R.string.common_unknown_host) }

    private fun alert(title: String, message: String): PlaybackIssueAlert =
        PlaybackIssueAlert(
            id = alertIdCounter.getAndIncrement(),
            title = title,
            message = message
        )
}
