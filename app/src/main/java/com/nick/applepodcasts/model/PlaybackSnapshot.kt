package com.nick.applepodcasts.model

data class PlaybackSnapshot(
    val isPlaying: Boolean = false,
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val artworkUrl: String = "",
    val audioUrl: String = "",
    val durationMs: Long = 0L,
    val positionMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    val updatedAtElapsedMs: Long = 0L
) {
    val hasMedia: Boolean
        get() = title.isNotBlank() || durationMs > 0L || isPlaying
}
