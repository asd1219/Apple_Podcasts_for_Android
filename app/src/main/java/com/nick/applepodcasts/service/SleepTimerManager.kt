package com.nick.applepodcasts.service

import android.os.SystemClock
import com.nick.applepodcasts.webview.PodcastWebViewManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

sealed interface SleepTimerState {
    data object Inactive : SleepTimerState

    data class Countdown(
        val remainingMs: Long,
        val totalMs: Long,
        val isFadingOut: Boolean = false
    ) : SleepTimerState

    data object EndOfEpisode : SleepTimerState
}

object SleepTimerManager {

    val PRESET_MINUTES = listOf(30, 45, 60, 90)
    const val FADE_OUT_DURATION_MS = 8_000L
    private const val FADE_STEP_INTERVAL_MS = 250L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var timerJob: Job? = null

    private val _state = MutableStateFlow<SleepTimerState>(SleepTimerState.Inactive)
    val state: StateFlow<SleepTimerState> = _state.asStateFlow()

    fun startCountdown(minutes: Int) {
        if (minutes <= 0) {
            return
        }
        cleanupActiveTimerEffects()
        val totalMs = minutes * 60_000L
        runCountdownLoop(durationMs = totalMs, totalMs = totalMs)
    }

    fun extendCountdown(extraMinutes: Int = 15) {
        if (extraMinutes <= 0) {
            return
        }
        val current = _state.value as? SleepTimerState.Countdown ?: return
        cleanupActiveTimerEffects()
        val extraMs = extraMinutes * 60_000L
        val newRemainingMs = current.remainingMs.coerceAtLeast(0L) + extraMs
        val newTotalMs = current.totalMs + extraMs
        runCountdownLoop(durationMs = newRemainingMs, totalMs = newTotalMs)
    }

    private fun runCountdownLoop(durationMs: Long, totalMs: Long) {
        val endAtElapsedMs = SystemClock.elapsedRealtime() + durationMs

        timerJob = scope.launch {
            while (isActive) {
                val remainingMs = endAtElapsedMs - SystemClock.elapsedRealtime()
                if (remainingMs <= 0L) {
                    PodcastWebViewManager.finishTimerFadeAndPause()
                    _state.value = SleepTimerState.Inactive
                    break
                }

                if (remainingMs <= FADE_OUT_DURATION_MS) {
                    val volumeFraction = (remainingMs.toFloat() / FADE_OUT_DURATION_MS)
                        .coerceIn(0f, 1f)
                    PodcastWebViewManager.setVolume(volumeFraction)
                    _state.value = SleepTimerState.Countdown(
                        remainingMs = remainingMs,
                        totalMs = totalMs,
                        isFadingOut = true
                    )
                    delay(minOf(FADE_STEP_INTERVAL_MS, remainingMs))
                } else {
                    _state.value = SleepTimerState.Countdown(
                        remainingMs = remainingMs,
                        totalMs = totalMs,
                        isFadingOut = false
                    )
                    val untilFadeMs = remainingMs - FADE_OUT_DURATION_MS
                    val nextTickMs = (remainingMs % 1000L).let { if (it == 0L) 1000L else it }
                    delay(minOf(untilFadeMs, nextTickMs).coerceAtLeast(50L))
                }
            }
        }
    }

    fun startEndOfEpisode() {
        cleanupActiveTimerEffects()
        PodcastWebViewManager.setStopAtEpisodeEnd(true)
        _state.value = SleepTimerState.EndOfEpisode

        timerJob = scope.launch {
            PodcastWebViewManager.episodeEndedEvents.first()
            _state.value = SleepTimerState.Inactive
        }
    }

    fun cancel() {
        cleanupActiveTimerEffects()
        _state.value = SleepTimerState.Inactive
    }

    fun formatRemaining(remainingMs: Long): String {
        val totalSeconds = (remainingMs.coerceAtLeast(0L) + 999L) / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    private fun cleanupActiveTimerEffects() {
        timerJob?.cancel()
        timerJob = null

        when (val current = _state.value) {
            is SleepTimerState.Countdown -> {
                if (current.isFadingOut) {
                    PodcastWebViewManager.restoreVolume()
                }
            }
            SleepTimerState.EndOfEpisode -> {
                PodcastWebViewManager.setStopAtEpisodeEnd(false)
            }
            SleepTimerState.Inactive -> Unit
        }
    }
}
