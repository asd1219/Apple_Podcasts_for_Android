package com.nick.applepodcasts.webview

import android.os.SystemClock
import android.webkit.JavascriptInterface
import com.nick.applepodcasts.model.PlaybackSnapshot
import com.nick.applepodcasts.service.PlaybackFailureSignal
import org.json.JSONObject

class PodcastJsBridge(
    private val onStateUpdated: (PlaybackSnapshot) -> Unit,
    private val onEpisodeEnded: () -> Unit,
    private val onPlaybackFailure: (PlaybackFailureSignal) -> Unit
) {

    @JavascriptInterface
    fun onPlaybackStateChanged(json: String) {
        val snapshot = runCatching {
            val obj = JSONObject(json)
            val rawDuration = obj.optDouble("durationMs", 0.0)
            val rawPosition = obj.optDouble("positionMs", 0.0)
            val rawSpeed = obj.optDouble("playbackSpeed", 1.0)

            PlaybackSnapshot(
                isPlaying = obj.optBoolean("isPlaying", false),
                title = obj.optString("title", "").trim(),
                artist = obj.optString("artist", "").trim(),
                album = obj.optString("album", "").trim(),
                artworkUrl = obj.optString("artworkUrl", "").trim(),
                audioUrl = obj.optString("audioUrl", "").trim(),
                durationMs = if (rawDuration.isFinite() && rawDuration > 0.0) rawDuration.toLong() else 0L,
                positionMs = if (rawPosition.isFinite() && rawPosition >= 0.0) rawPosition.toLong() else 0L,
                playbackSpeed = if (rawSpeed.isFinite() && rawSpeed > 0.0) rawSpeed.toFloat() else 1.0f,
                updatedAtElapsedMs = SystemClock.elapsedRealtime()
            )
        }.getOrNull() ?: return

        onStateUpdated(snapshot)
    }

    @JavascriptInterface
    fun onEpisodeEnded() {
        onEpisodeEnded.invoke()
    }

    @JavascriptInterface
    fun onPlaybackFailure(json: String) {
        val signal = runCatching {
            val obj = JSONObject(json)
            PlaybackFailureSignal(
                type = obj.optString("type", "").trim(),
                blockedUrl = obj.optString("blockedUrl", "").trim(),
                audioUrl = obj.optString("audioUrl", "").trim(),
                episodeUrl = obj.optString("episodeUrl", "").trim(),
                episodeTitle = obj.optString("episodeTitle", "").trim(),
                mediaErrorCode = obj.optInt("mediaErrorCode", 0),
                mediaErrorMessage = obj.optString("mediaErrorMessage", "").trim(),
                isSubscriberOnly = obj.optBoolean("isSubscriberOnly", false),
                isExplicit = obj.optBoolean("isExplicit", false),
                isSignedOut = obj.optBoolean("isSignedOut", false),
                drmKeySystem = obj.optString("drmKeySystem", "").trim(),
                apiErrorStatus = obj.optInt("apiErrorStatus", 0)
            )
        }.getOrNull() ?: return

        if (signal.type.isNotEmpty()) {
            onPlaybackFailure.invoke(signal)
        }
    }
}
