package com.nick.applepodcasts.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.nick.applepodcasts.R
import com.nick.applepodcasts.databinding.BottomSheetControlsBinding
import com.nick.applepodcasts.service.AudioDownloader
import com.nick.applepodcasts.service.DownloadResult
import com.nick.applepodcasts.service.PlaybackService
import com.nick.applepodcasts.service.SleepTimerManager
import com.nick.applepodcasts.service.SleepTimerState
import com.nick.applepodcasts.webview.PodcastWebViewManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class ControlBottomSheetDialog(
    private val activity: AppCompatActivity
) {

    private var dialog: BottomSheetDialog? = null
    private var currentBinding: BottomSheetControlsBinding? = null
    private var stateJob: Job? = null
    private var isResolvingDownload = false

    fun show() {
        if (dialog?.isShowing == true || activity.isFinishing || activity.isDestroyed) {
            return
        }

        val binding = BottomSheetControlsBinding.inflate(activity.layoutInflater)
        val sheetDialog = BottomSheetDialog(activity).apply {
            setContentView(binding.root)
            setOnDismissListener {
                if (dialog === this) {
                    stateJob?.cancel()
                    stateJob = null
                    currentBinding = null
                    dialog = null
                }
            }
        }

        currentBinding = binding
        dialog = sheetDialog

        val baseBottomPadding = binding.contentContainer.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val navBar = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            binding.contentContainer.updatePadding(bottom = baseBottomPadding + navBar.bottom)
            insets
        }

        bindActions(binding, sheetDialog)
        updateBatteryStatus(binding, activity)
        updateDownloadButtonState(binding)

        stateJob?.cancel()
        stateJob = activity.lifecycleScope.launch {
            SleepTimerManager.state.collect { state ->
                renderTimerState(binding, state)
            }
        }

        sheetDialog.show()
    }

    fun dismiss() {
        dialog?.dismiss()
    }

    private fun bindActions(
        binding: BottomSheetControlsBinding,
        sheetDialog: BottomSheetDialog
    ) {
        val presetButtons = listOf(
            binding.btnTimer30,
            binding.btnTimer45,
            binding.btnTimer60,
            binding.btnTimer90
        )
        presetButtons.zip(SleepTimerManager.PRESET_MINUTES).forEach { (button, minutes) ->
            button.setOnClickListener {
                SleepTimerManager.startCountdown(minutes)
                sheetDialog.dismiss()
            }
        }

        binding.btnTimerEndOfEpisode.setOnClickListener {
            SleepTimerManager.startEndOfEpisode()
            sheetDialog.dismiss()
        }

        binding.btnTimerExtend15.setOnClickListener {
            SleepTimerManager.extendCountdown(15)
        }

        binding.btnTimerCancel.setOnClickListener {
            SleepTimerManager.cancel()
        }

        binding.btnRefresh.setOnClickListener {
            PodcastWebViewManager.reload()
            sheetDialog.dismiss()
        }

        binding.btnGoHome.setOnClickListener {
            PodcastWebViewManager.loadHome()
            sheetDialog.dismiss()
        }

        binding.btnDownloadAudio.setOnClickListener {
            if (isResolvingDownload) {
                return@setOnClickListener
            }
            isResolvingDownload = true
            currentBinding?.let(::updateDownloadButtonState)

            activity.lifecycleScope.launch {
                try {
                    val result = AudioDownloader.downloadCurrentPageAudio(activity)
                    handleDownloadResult(result)
                } finally {
                    isResolvingDownload = false
                    currentBinding?.let(::updateDownloadButtonState)
                }
            }
        }

        binding.btnSharePage.setOnClickListener {
            sheetDialog.dismiss()
            activity.lifecycleScope.launch {
                val url = PodcastWebViewManager.getCurrentPageUrl()
                    .ifBlank { PodcastWebViewManager.HOME_URL }
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, url)
                }
                runCatching {
                    activity.startActivity(Intent.createChooser(sendIntent, null))
                }
            }
        }

        binding.btnBatteryOptimization.setOnClickListener {
            openBatteryOptimizationSettings(activity)
            sheetDialog.dismiss()
        }

        binding.btnStopAndExit.setOnClickListener {
            sheetDialog.dismiss()
            PlaybackService.stopAndExit(activity)
            activity.finishAndRemoveTask()
        }
    }

    private fun renderTimerState(
        binding: BottomSheetControlsBinding,
        state: SleepTimerState
    ) {
        when (state) {
            SleepTimerState.Inactive -> {
                binding.tvSleepTimerStatus.setText(R.string.sleep_timer_inactive)
                binding.layoutActiveTimerActions.isVisible = false
                binding.btnTimerExtend15.isVisible = false
                binding.btnTimerCancel.isVisible = false
            }

            is SleepTimerState.Countdown -> {
                binding.tvSleepTimerStatus.text = if (state.isFadingOut) {
                    activity.getString(R.string.sleep_timer_fading_out)
                } else {
                    activity.getString(
                        R.string.sleep_timer_remaining_prefix,
                        SleepTimerManager.formatRemaining(state.remainingMs)
                    )
                }
                binding.layoutActiveTimerActions.isVisible = true
                binding.btnTimerExtend15.isVisible = true
                binding.btnTimerCancel.isVisible = true
            }

            SleepTimerState.EndOfEpisode -> {
                binding.tvSleepTimerStatus.setText(R.string.sleep_timer_end_of_episode_active)
                binding.layoutActiveTimerActions.isVisible = true
                binding.btnTimerExtend15.isVisible = false
                binding.btnTimerCancel.isVisible = true
            }
        }
    }

    private fun updateDownloadButtonState(binding: BottomSheetControlsBinding) {
        binding.btnDownloadAudio.isEnabled = !isResolvingDownload
        binding.btnDownloadAudio.setText(
            if (isResolvingDownload) R.string.download_resolving else R.string.action_download_audio
        )
    }

    private fun handleDownloadResult(result: DownloadResult) {
        if (activity.isDestroyed) {
            return
        }
        when (result) {
            is DownloadResult.Started -> {
                Toast.makeText(
                    activity,
                    activity.getString(R.string.download_started, result.fileName),
                    Toast.LENGTH_LONG
                ).show()
                if (dialog?.isShowing == true) {
                    dialog?.dismiss()
                }
            }

            DownloadResult.ShowPageOnly -> {
                Toast.makeText(
                    activity,
                    R.string.download_show_page_hint,
                    Toast.LENGTH_LONG
                ).show()
            }

            DownloadResult.NotAnEpisodePage -> {
                Toast.makeText(
                    activity,
                    R.string.download_not_episode_page,
                    Toast.LENGTH_LONG
                ).show()
            }

            is DownloadResult.Unreachable -> {
                showDownloadErrorDialog(result.reasonMessage)
            }

            DownloadResult.UnsupportedStream -> {
                showDownloadErrorDialog(activity.getString(R.string.download_unsupported_stream))
            }

            DownloadResult.NotFound -> {
                Toast.makeText(
                    activity,
                    R.string.download_page_audio_not_found,
                    Toast.LENGTH_LONG
                ).show()
            }

            is DownloadResult.Failed -> {
                val message = if (result.detail.isNotBlank()) {
                    activity.getString(R.string.download_failed_with_detail, result.detail)
                } else {
                    activity.getString(R.string.download_failed)
                }
                showDownloadErrorDialog(message)
            }
        }
    }

    private fun showDownloadErrorDialog(message: String) {
        if (activity.isFinishing || activity.isDestroyed) {
            return
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.download_error_dialog_title)
            .setMessage(message)
            .setPositiveButton(R.string.download_error_dialog_ok, null)
            .show()
    }

    private fun updateBatteryStatus(binding: BottomSheetControlsBinding, context: Context) {
        val powerManager = context.getSystemService(PowerManager::class.java)
        val isIgnoring = powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true
        binding.btnBatteryOptimization.isVisible = !isIgnoring
    }

    @SuppressLint("BatteryLife")
    private fun openBatteryOptimizationSettings(context: Context) {
        val requestIntent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}")
        )
        val launched = runCatching {
            context.startActivity(requestIntent)
            true
        }.getOrDefault(false)

        if (!launched) {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }
}
