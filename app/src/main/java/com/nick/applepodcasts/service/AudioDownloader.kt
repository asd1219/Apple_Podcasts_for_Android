package com.nick.applepodcasts.service

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.util.Log
import android.webkit.CookieManager
import com.nick.applepodcasts.R
import com.nick.applepodcasts.webview.PodcastWebViewManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed interface DownloadResult {
    data class Started(val fileName: String) : DownloadResult
    data class Unreachable(val reasonMessage: String) : DownloadResult
    data object ShowPageOnly : DownloadResult
    data object NotAnEpisodePage : DownloadResult
    data object UnsupportedStream : DownloadResult
    data object NotFound : DownloadResult
    data class Failed(val detail: String = "") : DownloadResult
}

object AudioDownloader {

    private const val TAG = "AudioDownloader"
    private val SUPPORTED_EXTENSIONS = setOf(
        "mp3",
        "m4a",
        "aac",
        "ogg",
        "opus",
        "wav",
        "flac",
        "webm"
    )
    private val INVALID_FILENAME_CHARS = Regex("""[\\/:*?"<>|\r\n\t]+""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")

    suspend fun downloadCurrentPageAudio(context: Context): DownloadResult {
        val appContext = context.applicationContext
        val domSnapshot = PodcastWebViewManager.captureCurrentPageSnapshot()
        return when (val resolved = PageAudioResolver.resolve(domSnapshot)) {
            is PageResolveResult.Found -> withContext(Dispatchers.IO) {
                enqueueDownload(
                    context = appContext,
                    directUrl = resolved.audioUrl,
                    title = resolved.title,
                    showName = resolved.showName,
                    mimeType = resolved.mimeType,
                    includeCookies = resolved.includeCookies
                )
            }

            is PageResolveResult.Unreachable -> DownloadResult.Unreachable(
                formatFailureReason(appContext, resolved.reason)
            )

            PageResolveResult.UnsupportedStream -> DownloadResult.UnsupportedStream
            PageResolveResult.ShowPageOnly -> DownloadResult.ShowPageOnly
            PageResolveResult.NotAnEpisodePage -> DownloadResult.NotAnEpisodePage
            PageResolveResult.NotFound -> DownloadResult.NotFound
        }
    }

    private fun enqueueDownload(
        context: Context,
        directUrl: String,
        title: String,
        showName: String,
        mimeType: String,
        includeCookies: Boolean
    ): DownloadResult {
        val downloadManager = context.getSystemService(DownloadManager::class.java)
            ?: return DownloadResult.Failed()
        val extension = inferExtension(directUrl, mimeType)
        val fileName = buildFileName(title, showName, extension)

        return try {
            val request = DownloadManager.Request(Uri.parse(directUrl)).apply {
                setTitle(title.ifBlank { fileName })
                setDescription(showName.ifBlank { context.getString(R.string.app_name) })
                setMimeType(resolveDownloadMimeType(extension, mimeType))
                setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS,
                    "ApplePodcasts/$fileName"
                )
                setAllowedOverMetered(true)
                setAllowedOverRoaming(true)

                if (includeCookies) {
                    val cookie = CookieManager.getInstance().getCookie(directUrl)
                    if (!cookie.isNullOrBlank()) {
                        addRequestHeader("Cookie", cookie)
                    }
                }
                val ua = PodcastWebViewManager.resolvedUserAgent
                if (ua.isNotBlank()) {
                    addRequestHeader("User-Agent", ua)
                }
            }
            downloadManager.enqueue(request)
            DownloadResult.Started(fileName)
        } catch (e: Exception) {
            Log.w(TAG, "DownloadManager enqueue failed for $directUrl: ${e.message}")
            DownloadResult.Failed(e.message.orEmpty())
        }
    }

    private fun formatFailureReason(context: Context, reason: DownloadFailureReason): String {
        val fallbackHost = "unknown"
        return when (reason) {
            is DownloadFailureReason.AccessDenied -> context.getString(
                R.string.download_err_access_denied,
                reason.httpCode,
                reason.host.ifBlank { fallbackHost }
            )

            is DownloadFailureReason.SourceGone -> context.getString(
                R.string.download_err_source_gone,
                reason.httpCode,
                reason.host.ifBlank { fallbackHost }
            )

            is DownloadFailureReason.ServerError -> context.getString(
                R.string.download_err_server,
                reason.httpCode,
                reason.host.ifBlank { fallbackHost }
            )

            is DownloadFailureReason.NetworkTimeout -> context.getString(
                R.string.download_err_timeout,
                reason.host.ifBlank { fallbackHost }
            )

            is DownloadFailureReason.SslError -> context.getString(
                R.string.download_err_ssl,
                reason.host.ifBlank { fallbackHost }
            )

            is DownloadFailureReason.DnsError -> context.getString(
                R.string.download_err_dns,
                reason.host.ifBlank { fallbackHost }
            )

            is DownloadFailureReason.NetworkError -> context.getString(
                R.string.download_err_network,
                reason.host.ifBlank { fallbackHost },
                reason.detail.ifBlank { "连接中断" }
            )

            DownloadFailureReason.TooManyRedirects ->
                context.getString(R.string.download_err_too_many_redirects)

            DownloadFailureReason.NotAudioFile ->
                context.getString(R.string.download_err_not_audio)

            DownloadFailureReason.EmptyFile ->
                context.getString(R.string.download_err_empty_file)
        }
    }

    private fun buildFileName(title: String, showName: String, extension: String): String {
        val cleanShow = showName.trim()
        val cleanTitle = title.trim()

        val rawBase = when {
            cleanShow.isNotBlank() && cleanTitle.isNotBlank() && cleanShow != cleanTitle ->
                "$cleanShow - $cleanTitle"
            cleanTitle.isNotBlank() -> cleanTitle
            cleanShow.isNotBlank() -> cleanShow
            else -> "podcast_${System.currentTimeMillis()}"
        }

        val safeBase = rawBase
            .replace(INVALID_FILENAME_CHARS, "_")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim(' ', '.')
            .take(80)
            .trim(' ', '.')
            .ifBlank { "podcast_${System.currentTimeMillis()}" }

        return "$safeBase.$extension"
    }

    private fun inferExtension(url: String, mimeType: String): String {
        val path = runCatching { Uri.parse(url).path }.getOrNull().orEmpty()
        val dotIndex = path.lastIndexOf('.')
        if (dotIndex >= 0 && dotIndex < path.length - 1) {
            val ext = path.substring(dotIndex + 1).lowercase()
            if (ext in SUPPORTED_EXTENSIONS) {
                return ext
            }
        }
        return when (mimeType.lowercase()) {
            "audio/mp4", "audio/x-m4a", "audio/m4a", "video/mp4" -> "m4a"
            "audio/aac", "audio/x-aac" -> "aac"
            "audio/ogg", "application/ogg" -> "ogg"
            "audio/opus" -> "opus"
            "audio/wav", "audio/x-wav", "audio/wave" -> "wav"
            "audio/flac", "audio/x-flac" -> "flac"
            "audio/webm" -> "webm"
            else -> "mp3"
        }
    }

    private fun resolveDownloadMimeType(extension: String, detectedMime: String): String {
        if (detectedMime.startsWith("audio/")) {
            return detectedMime
        }
        return when (extension) {
            "m4a" -> "audio/mp4"
            "aac" -> "audio/aac"
            "ogg" -> "audio/ogg"
            "opus" -> "audio/opus"
            "wav" -> "audio/wav"
            "flac" -> "audio/flac"
            "webm" -> "audio/webm"
            else -> "audio/mpeg"
        }
    }
}
