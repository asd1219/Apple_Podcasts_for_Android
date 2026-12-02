package com.nick.applepodcasts

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.nick.applepodcasts.databinding.ActivityMainBinding
import com.nick.applepodcasts.service.PlaybackIssueAlert
import com.nick.applepodcasts.service.PlaybackService
import com.nick.applepodcasts.service.SleepTimerManager
import com.nick.applepodcasts.service.SleepTimerState
import com.nick.applepodcasts.ui.ControlBottomSheetDialog
import com.nick.applepodcasts.ui.DraggableFloatingHelper
import com.nick.applepodcasts.webview.PodcastWebViewManager
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var floatingHelper: DraggableFloatingHelper
    private lateinit var controlSheet: ControlBottomSheetDialog
    private var playbackIssueDialog: AlertDialog? = null
    private var dialogShownWhilePlaying: Boolean = false
    private var dialogShownTrackKey: String = ""

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(
                this,
                R.string.notification_permission_rationale,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        applySystemBarAppearance(resources.configuration)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        PodcastWebViewManager.handleIncomingIntent(intent)
        PlaybackService.ensureStarted(this)
        PodcastWebViewManager.attachTo(binding.webViewContainer, this)

        controlSheet = ControlBottomSheetDialog(this)
        floatingHelper = DraggableFloatingHelper(binding.floatingTimerButton) {
            controlSheet.show()
        }.apply {
            attach()
        }

        binding.btnRetryLoad.setOnClickListener {
            PodcastWebViewManager.retryAfterError()
        }
        binding.btnErrorGoHome.setOnClickListener {
            PodcastWebViewManager.loadHome()
        }

        setupWindowInsets()
        setupBackNavigation()
        observeStates()
        requestNotificationPermissionIfNeeded()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        PodcastWebViewManager.handleIncomingIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        PlaybackService.ensureStarted(this)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applySystemBarAppearance(newConfig)
    }

    override fun onDestroy() {
        playbackIssueDialog?.dismiss()
        playbackIssueDialog = null
        controlSheet.dismiss()
        floatingHelper.detach()
        PodcastWebViewManager.detachFrom(binding.webViewContainer, this)
        super.onDestroy()
    }

    private fun applySystemBarAppearance(configuration: Configuration) {
        val isNight = (configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }
    }

    private fun setupWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val contentInsets = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            binding.webViewContainer.setPadding(
                contentInsets.left,
                contentInsets.top,
                contentInsets.right,
                contentInsets.bottom
            )
            val errorPadPx = (32 * resources.displayMetrics.density).toInt()
            binding.errorOverlay.setPadding(
                errorPadPx + systemBars.left,
                errorPadPx + systemBars.top,
                errorPadPx + systemBars.right,
                errorPadPx + systemBars.bottom
            )

            val indicatorLp = binding.loadingIndicator.layoutParams as? FrameLayout.LayoutParams
            if (indicatorLp != null && indicatorLp.topMargin != systemBars.top) {
                indicatorLp.topMargin = systemBars.top
                binding.loadingIndicator.layoutParams = indicatorLp
            }

            floatingHelper.updateSafeInsets(
                top = systemBars.top,
                bottom = systemBars.bottom,
                left = systemBars.left,
                right = systemBars.right
            )
            insets
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    when {
                        PodcastWebViewManager.canGoBack() -> PodcastWebViewManager.goBack()
                        PodcastWebViewManager.playbackState.value.isPlaying -> moveTaskToBack(true)
                        else -> finish()
                    }
                }
            }
        )
    }

    private fun observeStates() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    PodcastWebViewManager.isLoading.collect { loading ->
                        binding.loadingIndicator.isVisible = loading
                    }
                }
                launch {
                    PodcastWebViewManager.loadProgress.collect { progress ->
                        if (progress in 15..99) {
                            if (binding.loadingIndicator.isIndeterminate) {
                                binding.loadingIndicator.isIndeterminate = false
                            }
                            binding.loadingIndicator.setProgressCompat(progress, true)
                        } else if (progress < 15 && !binding.loadingIndicator.isIndeterminate) {
                            binding.loadingIndicator.isIndeterminate = true
                        }
                    }
                }
                launch {
                    PodcastWebViewManager.hasPageLoadError.collect { hasError ->
                        binding.errorOverlay.isVisible = hasError
                    }
                }
                launch {
                    SleepTimerManager.state.collect { state ->
                        renderFloatingButton(state)
                    }
                }
                launch {
                    PodcastWebViewManager.playbackIssues.collect { issue ->
                        showPlaybackIssueDialog(issue)
                    }
                }
                launch {
                    PodcastWebViewManager.playbackState.collect { snapshot ->
                        if (snapshot.isPlaying && playbackIssueDialog?.isShowing == true) {
                            val currentKey = "${snapshot.title}|${snapshot.audioUrl}"
                            val newlyStarted = !dialogShownWhilePlaying ||
                                currentKey != dialogShownTrackKey
                            if (newlyStarted) {
                                playbackIssueDialog?.dismiss()
                                playbackIssueDialog = null
                            }
                        }
                    }
                }
            }
        }
    }

    private fun showPlaybackIssueDialog(issue: PlaybackIssueAlert) {
        if (isFinishing || isDestroyed) {
            return
        }
        val currentSnapshot = PodcastWebViewManager.playbackState.value
        dialogShownWhilePlaying = currentSnapshot.isPlaying
        dialogShownTrackKey = "${currentSnapshot.title}|${currentSnapshot.audioUrl}"

        playbackIssueDialog?.dismiss()
        playbackIssueDialog = MaterialAlertDialogBuilder(this)
            .setTitle(issue.title)
            .setMessage(issue.message)
            .setPositiveButton(R.string.playback_err_dialog_ok, null)
            .setOnDismissListener { dialog ->
                if (playbackIssueDialog === dialog) {
                    playbackIssueDialog = null
                }
            }
            .show()
    }

    private fun renderFloatingButton(state: SleepTimerState) {
        when (state) {
            SleepTimerState.Inactive -> {
                binding.floatingTimerButton.setBackgroundResource(R.drawable.bg_floating_pill)
                binding.tvFloatingCountdown.isVisible = false
            }

            is SleepTimerState.Countdown -> {
                binding.floatingTimerButton.setBackgroundResource(R.drawable.bg_floating_pill_active)
                binding.tvFloatingCountdown.isVisible = true
                binding.tvFloatingCountdown.text = SleepTimerManager.formatRemaining(state.remainingMs)
            }

            SleepTimerState.EndOfEpisode -> {
                binding.floatingTimerButton.setBackgroundResource(R.drawable.bg_floating_pill_active)
                binding.tvFloatingCountdown.isVisible = true
                binding.tvFloatingCountdown.setText(R.string.sleep_timer_end_of_episode_short)
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
