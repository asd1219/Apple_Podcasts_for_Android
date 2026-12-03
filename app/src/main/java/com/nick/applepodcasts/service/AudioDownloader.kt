package com.nick.applepodcasts.service

import android.app.DownloadManager
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.webkit.CookieManager
import androidx.core.app.NotificationCompat
import com.nick.applepodcasts.PodcastApp
import com.nick.applepodcasts.R
import com.nick.applepodcasts.webview.PodcastWebViewManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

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
    private const val PROXY_DOWNLOAD_TIMEOUT_MS = 20_000
    private const val MAX_REDIRECTS = 6
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val notificationIdSeq = AtomicInteger(3100)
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
                if (CustomProxyManager.isActive) {
                    enqueueProxiedDownload(
                        context = appContext,
                        directUrl = resolved.audioUrl,
                        title = resolved.title,
                        showName = resolved.showName,
                        mimeType = resolved.mimeType,
                        includeCookies = resolved.includeCookies
                    )
                } else {
                    enqueueDownload(
                        context = appContext,
                        directUrl = resolved.audioUrl,
                        title = resolved.title,
                        showName = resolved.showName,
                        mimeType = resolved.mimeType,
                        includeCookies = resolved.includeCookies
                    )
                }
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

    private fun enqueueProxiedDownload(
        context: Context,
        directUrl: String,
        title: String,
        showName: String,
        mimeType: String,
        includeCookies: Boolean
    ): DownloadResult {
        val extension = inferExtension(directUrl, mimeType)
        val fileName = buildFileName(title, showName, extension)
        val resolvedMime = resolveDownloadMimeType(extension, mimeType)
        val displayTitle = title.ifBlank { fileName }
        val notificationId = notificationIdSeq.incrementAndGet()

        downloadScope.launch {
            runProxiedDownload(
                context = context,
                directUrl = directUrl,
                displayTitle = displayTitle,
                fileName = fileName,
                mimeType = resolvedMime,
                includeCookies = includeCookies,
                notificationId = notificationId
            )
        }
        return DownloadResult.Started(fileName)
    }

    private fun runProxiedDownload(
        context: Context,
        directUrl: String,
        displayTitle: String,
        fileName: String,
        mimeType: String,
        includeCookies: Boolean,
        notificationId: Int
    ) {
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        postDownloadNotification(
            notificationManager = notificationManager,
            context = context,
            notificationId = notificationId,
            title = displayTitle,
            text = context.getString(R.string.download_progress_starting),
            progress = 0,
            max = 0,
            indeterminate = true,
            ongoing = true
        )

        val resolver = context.contentResolver
        var insertedUri: Uri? = null
        var connection: HttpURLConnection? = null

        try {
            connection = openFollowingRedirects(context, directUrl, includeCookies)
            val code = connection.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }

            val totalBytes = connection.contentLengthLong
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(
                    MediaStore.Downloads.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DOWNLOADS}/ApplePodcasts"
                )
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val targetUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException(context.getString(R.string.download_err_create_file))
            insertedUri = targetUri

            var downloaded = 0L
            var lastNotifyMs = 0L

            connection.inputStream.use { input ->
                resolver.openOutputStream(targetUri)?.use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read

                        val now = System.currentTimeMillis()
                        if (now - lastNotifyMs >= 600L) {
                            lastNotifyMs = now
                            if (totalBytes > 0L) {
                                val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                postDownloadNotification(
                                    notificationManager = notificationManager,
                                    context = context,
                                    notificationId = notificationId,
                                    title = displayTitle,
                                    text = "$pct%",
                                    progress = pct,
                                    max = 100,
                                    indeterminate = false,
                                    ongoing = true
                                )
                            }
                        }
                    }
                    output.flush()
                } ?: throw IllegalStateException(context.getString(R.string.download_err_write_file))
            }

            val doneValues = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(targetUri, doneValues, null, null)

            postDownloadNotification(
                notificationManager = notificationManager,
                context = context,
                notificationId = notificationId,
                title = displayTitle,
                text = context.getString(R.string.download_completed_notification, fileName),
                progress = 0,
                max = 0,
                indeterminate = false,
                ongoing = false
            )
        } catch (e: Exception) {
            Log.w(TAG, "Proxied download failed for $directUrl: ${e.message}", e)
            insertedUri?.let { uri ->
                runCatching { resolver.delete(uri, null, null) }
            }
            postDownloadNotification(
                notificationManager = notificationManager,
                context = context,
                notificationId = notificationId,
                title = displayTitle,
                text = context.getString(
                    R.string.download_failed_notification,
                    e.message.orEmpty().ifBlank { context.getString(R.string.download_err_network_generic) }
                ),
                progress = 0,
                max = 0,
                indeterminate = false,
                ongoing = false
            )
        } finally {
            connection?.disconnect()
        }
    }

    private fun openFollowingRedirects(
        context: Context,
        startUrl: String,
        includeCookies: Boolean
    ): HttpURLConnection {
        var currentUrl = startUrl
        var redirects = 0
        while (redirects <= MAX_REDIRECTS) {
            val conn = CustomProxyManager.openHttpConnection(URL(currentUrl)).apply {
                connectTimeout = PROXY_DOWNLOAD_TIMEOUT_MS
                readTimeout = PROXY_DOWNLOAD_TIMEOUT_MS
                instanceFollowRedirects = false
                requestMethod = "GET"
                val ua = PodcastWebViewManager.resolvedUserAgent
                if (ua.isNotBlank()) {
                    setRequestProperty("User-Agent", ua)
                }
                if (includeCookies) {
                    val cookie = CookieManager.getInstance().getCookie(currentUrl)
                    if (!cookie.isNullOrBlank()) {
                        setRequestProperty("Cookie", cookie)
                    }
                }
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IllegalStateException(
                        context.getString(R.string.download_err_redirect_missing_location)
                    )
                }
                currentUrl = URL(URL(currentUrl), location).toString()
                redirects++
                continue
            }
            return conn
        }
        throw IllegalStateException(
            context.getString(R.string.download_err_too_many_redirects_short)
        )
    }

    private fun postDownloadNotification(
        notificationManager: NotificationManager?,
        context: Context,
        notificationId: Int,
        title: String,
        text: String,
        progress: Int,
        max: Int,
        indeterminate: Boolean,
        ongoing: Boolean
    ) {
        if (notificationManager == null) return
        runCatching {
            val builder = NotificationCompat.Builder(context, PodcastApp.CHANNEL_ID_DOWNLOAD)
                .setSmallIcon(R.drawable.ic_download)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(ongoing)
                .setOnlyAlertOnce(true)
                .setAutoCancel(!ongoing)
            if (ongoing) {
                builder.setProgress(max, progress, indeterminate)
            }
            notificationManager.notify(notificationId, builder.build())
        }
    }

    private fun formatFailureReason(context: Context, reason: DownloadFailureReason): String {
        val fallbackHost = context.getString(R.string.common_unknown_host)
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
                reason.detail.ifBlank {
                    context.getString(R.string.download_err_connection_interrupted)
                }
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
