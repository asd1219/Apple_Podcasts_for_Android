package com.nick.applepodcasts.service

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat as MediaNotificationCompat
import androidx.media.session.MediaButtonReceiver
import com.nick.applepodcasts.PodcastApp
import com.nick.applepodcasts.R
import com.nick.applepodcasts.model.PlaybackSnapshot
import com.nick.applepodcasts.webview.PodcastWebViewManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class PlaybackService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var notificationManager: NotificationManager
    private lateinit var mediaSession: MediaSessionCompat
    private lateinit var wakeLock: PowerManager.WakeLock

    private var stateObserverJob: Job? = null
    private var artworkJob: Job? = null
    private var pendingPlayWatchdogJob: Job? = null

    private var latestSnapshot: PlaybackSnapshot = PlaybackSnapshot()
    private var lastMetadataKey: String = ""
    private var lastNotificationKey: String = ""
    private var currentArtworkUrl: String = ""
    private var loadingArtworkUrl: String = ""
    private var artworkFailedAtElapsedMs: Long = 0L
    private var currentArtworkBitmap: Bitmap? = null

    private var isForeground = false
    private var isShuttingDown = false
    private var playRequestedInCurrentCommand = false

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY &&
                latestSnapshot.isPlaying
            ) {
                handlePauseRequest()
            }
        }
    }

    private val mediaSessionCallback = object : MediaSessionCompat.Callback() {
        override fun onMediaButtonEvent(mediaButtonEvent: Intent?): Boolean {
            val keyEvent = extractKeyEvent(mediaButtonEvent)
            if (keyEvent != null) {
                when (keyEvent.keyCode) {
                    KeyEvent.KEYCODE_MEDIA_NEXT,
                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                        if (keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount == 0) {
                            PodcastWebViewManager.seekBySeconds(SEEK_FORWARD_SECONDS)
                        }
                        return true
                    }

                    KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                    KeyEvent.KEYCODE_MEDIA_REWIND -> {
                        if (keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount == 0) {
                            PodcastWebViewManager.seekBySeconds(SEEK_BACKWARD_SECONDS)
                        }
                        return true
                    }
                }
            }
            return super.onMediaButtonEvent(mediaButtonEvent)
        }

        override fun onPlay() {
            handlePlayRequest()
        }

        override fun onPause() {
            handlePauseRequest()
        }

        override fun onStop() {
            handlePauseRequest()
        }

        override fun onSeekTo(pos: Long) {
            PodcastWebViewManager.seekToMs(pos)
        }

        override fun onRewind() {
            PodcastWebViewManager.seekBySeconds(SEEK_BACKWARD_SECONDS)
        }

        override fun onFastForward() {
            PodcastWebViewManager.seekBySeconds(SEEK_FORWARD_SECONDS)
        }

        override fun onSkipToPrevious() {
            PodcastWebViewManager.seekBySeconds(SEEK_BACKWARD_SECONDS)
        }

        override fun onSkipToNext() {
            PodcastWebViewManager.seekBySeconds(SEEK_FORWARD_SECONDS)
        }

        override fun onCustomAction(action: String?, extras: Bundle?) {
            when (action) {
                CUSTOM_ACTION_REPLAY_15 -> PodcastWebViewManager.seekBySeconds(SEEK_BACKWARD_SECONDS)
                CUSTOM_ACTION_FORWARD_30 -> PodcastWebViewManager.seekBySeconds(SEEK_FORWARD_SECONDS)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        PodcastWebViewManager.init(applicationContext)

        notificationManager = getSystemService(NotificationManager::class.java)
        val powerManager = getSystemService(PowerManager::class.java)
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG).apply {
            setReferenceCounted(false)
        }

        val mbrComponent = ComponentName(this, MediaButtonReceiver::class.java)
        val mbrIntent = MediaButtonReceiver.buildMediaButtonPendingIntent(
            this,
            PlaybackStateCompat.ACTION_PLAY_PAUSE
        )
        mediaSession = MediaSessionCompat(this, SESSION_TAG, mbrComponent, mbrIntent).apply {
            setCallback(mediaSessionCallback)
            createContentPendingIntent()?.let { setSessionActivity(it) }
        }

        ContextCompat.registerReceiver(
            this,
            becomingNoisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        stateObserverJob = serviceScope.launch {
            PodcastWebViewManager.playbackState.collect { snapshot ->
                handleSnapshotUpdate(snapshot)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val requiresForegroundContract =
            action == Intent.ACTION_MEDIA_BUTTON || action == ACTION_PLAY

        // Always satisfy Context.startForegroundService() contract immediately, even on
        // ACTION_UP media key events or when already foregrounded (clears AMS fgRequired).
        if (requiresForegroundContract && !isShuttingDown) {
            startForegroundSafely(buildNotification(latestSnapshot))
        }

        playRequestedInCurrentCommand = false
        MediaButtonReceiver.handleIntent(mediaSession, intent)

        when (action) {
            ACTION_TOGGLE_PLAY_PAUSE -> {
                if (latestSnapshot.isPlaying) {
                    handlePauseRequest()
                } else {
                    handlePlayRequest()
                }
            }
            ACTION_PLAY -> handlePlayRequest()
            ACTION_PAUSE -> handlePauseRequest()
            ACTION_REPLAY_15 -> PodcastWebViewManager.seekBySeconds(SEEK_BACKWARD_SECONDS)
            ACTION_FORWARD_30 -> PodcastWebViewManager.seekBySeconds(SEEK_FORWARD_SECONDS)
            ACTION_STOP_AND_EXIT -> stopAndShutdown()
        }

        if (requiresForegroundContract &&
            !isShuttingDown &&
            !latestSnapshot.isPlaying &&
            !playRequestedInCurrentCommand
        ) {
            demoteForegroundIfIdle()
        }

        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        stopAndShutdown()
    }

    override fun onDestroy() {
        stateObserverJob?.cancel()
        artworkJob?.cancel()
        pendingPlayWatchdogJob?.cancel()
        serviceScope.cancel()
        runCatching { unregisterReceiver(becomingNoisyReceiver) }
        releaseWakeLock()
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            isForeground = false
            if (::notificationManager.isInitialized) {
                notificationManager.cancel(NOTIFICATION_ID)
            }
        }
        if (::mediaSession.isInitialized) {
            mediaSession.isActive = false
            mediaSession.release()
        }
        super.onDestroy()
    }

    private fun handlePlayRequest() {
        playRequestedInCurrentCommand = true
        if (!isForeground && !isShuttingDown) {
            startForegroundSafely(buildNotification(latestSnapshot))
        }
        schedulePendingPlayWatchdog()
        PodcastWebViewManager.play()
    }

    private fun handlePauseRequest() {
        pendingPlayWatchdogJob?.cancel()
        PodcastWebViewManager.pause()
    }

    private fun schedulePendingPlayWatchdog() {
        pendingPlayWatchdogJob?.cancel()
        pendingPlayWatchdogJob = serviceScope.launch {
            delay(PLAY_START_GRACE_MS)
            if (!isShuttingDown && !latestSnapshot.isPlaying && isForeground) {
                demoteForegroundIfIdle()
            }
        }
    }

    private fun demoteForegroundIfIdle() {
        if (!isForeground) {
            return
        }
        val mode = if (latestSnapshot.hasMedia) {
            ServiceCompat.STOP_FOREGROUND_DETACH
        } else {
            ServiceCompat.STOP_FOREGROUND_REMOVE
        }
        ServiceCompat.stopForeground(this, mode)
        isForeground = false
        if (!latestSnapshot.hasMedia) {
            notificationManager.cancel(NOTIFICATION_ID)
        }
    }

    private fun handleSnapshotUpdate(snapshot: PlaybackSnapshot) {
        if (isShuttingDown) {
            return
        }
        latestSnapshot = snapshot

        if (snapshot.hasMedia && !mediaSession.isActive) {
            mediaSession.isActive = true
        }

        mediaSession.setPlaybackState(buildPlaybackState(snapshot))
        updateMetadataIfChanged(snapshot)

        val notificationKey = buildNotificationKey(snapshot)
        val notificationChanged = notificationKey != lastNotificationKey

        if (snapshot.isPlaying) {
            pendingPlayWatchdogJob?.cancel()
            acquireWakeLock()
            if (!isForeground) {
                lastNotificationKey = notificationKey
                startForegroundSafely(buildNotification(snapshot))
            } else if (notificationChanged) {
                lastNotificationKey = notificationKey
                postNotificationSafely(buildNotification(snapshot))
            }
        } else {
            releaseWakeLock()
            if (pendingPlayWatchdogJob?.isActive == true) {
                if (notificationChanged) {
                    lastNotificationKey = notificationKey
                    postNotificationSafely(buildNotification(snapshot))
                }
                return
            }
            val wasForeground = isForeground
            if (isForeground) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
                isForeground = false
            }
            if (snapshot.hasMedia && (wasForeground || notificationChanged)) {
                lastNotificationKey = notificationKey
                postNotificationSafely(buildNotification(snapshot))
            }
        }
    }

    private fun updateMetadataIfChanged(snapshot: PlaybackSnapshot) {
        val artworkUrl = snapshot.artworkUrl.trim()
        if (artworkUrl != currentArtworkUrl) {
            currentArtworkUrl = artworkUrl
            artworkFailedAtElapsedMs = 0L
            if (artworkUrl.isEmpty()) {
                artworkJob?.cancel()
                loadingArtworkUrl = ""
                currentArtworkBitmap = null
            } else {
                val cached = ArtworkLoader.getCached(artworkUrl)
                currentArtworkBitmap = cached
                if (cached != null) {
                    artworkJob?.cancel()
                    loadingArtworkUrl = ""
                } else {
                    requestArtworkLoad(artworkUrl)
                }
            }
        } else if (
            artworkUrl.isNotEmpty() &&
            currentArtworkBitmap == null &&
            loadingArtworkUrl != artworkUrl &&
            artworkFailedAtElapsedMs > 0L &&
            SystemClock.elapsedRealtime() - artworkFailedAtElapsedMs >= ARTWORK_RETRY_COOLDOWN_MS
        ) {
            requestArtworkLoad(artworkUrl)
        }

        val metadataKey = buildString {
            append(snapshot.title)
            append('|')
            append(snapshot.artist)
            append('|')
            append(snapshot.album)
            append('|')
            append(snapshot.durationMs)
            append('|')
            append(artworkUrl)
        }

        if (metadataKey != lastMetadataKey) {
            lastMetadataKey = metadataKey
            publishMediaMetadata(snapshot)
        }
    }

    private fun requestArtworkLoad(requestedUrl: String) {
        artworkJob?.cancel()
        loadingArtworkUrl = requestedUrl
        artworkJob = serviceScope.launch {
            val bitmap = ArtworkLoader.load(requestedUrl)
            if (loadingArtworkUrl == requestedUrl) {
                loadingArtworkUrl = ""
            }
            if (isShuttingDown || latestSnapshot.artworkUrl.trim() != requestedUrl) {
                return@launch
            }
            if (bitmap == null) {
                artworkFailedAtElapsedMs = SystemClock.elapsedRealtime()
                return@launch
            }
            artworkFailedAtElapsedMs = 0L
            currentArtworkBitmap = bitmap
            publishMediaMetadata(latestSnapshot)
            mediaSession.setPlaybackState(buildPlaybackState(latestSnapshot))
            if (latestSnapshot.hasMedia) {
                lastNotificationKey = buildNotificationKey(latestSnapshot)
                postNotificationSafely(buildNotification(latestSnapshot))
            }
        }
    }

    private fun publishMediaMetadata(snapshot: PlaybackSnapshot) {
        val title = snapshot.title.ifBlank { getString(R.string.notification_default_title) }
        val artist = snapshot.artist.ifBlank {
            snapshot.album.ifBlank {
                if (snapshot.title.isNotBlank() || snapshot.isPlaying) {
                    getString(R.string.app_name)
                } else {
                    getString(R.string.notification_default_subtitle)
                }
            }
        }
        Log.d(
            TAG,
            "Metadata updated: title='${snapshot.title}', artist='${snapshot.artist}', artwork='${snapshot.artworkUrl}'"
        )
        val builder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artist)
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, snapshot.album)

        if (snapshot.durationMs > 0L) {
            builder.putLong(MediaMetadataCompat.METADATA_KEY_DURATION, snapshot.durationMs)
        }
        currentArtworkBitmap?.let { bitmap ->
            builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ART, bitmap)
            builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, bitmap)
            builder.putBitmap(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON, bitmap)
        }

        mediaSession.setMetadata(builder.build())
    }

    private fun buildPlaybackState(snapshot: PlaybackSnapshot): PlaybackStateCompat {
        val state = when {
            snapshot.isPlaying -> PlaybackStateCompat.STATE_PLAYING
            snapshot.hasMedia -> PlaybackStateCompat.STATE_PAUSED
            else -> PlaybackStateCompat.STATE_NONE
        }
        val actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_STOP or
            PlaybackStateCompat.ACTION_SEEK_TO or
            PlaybackStateCompat.ACTION_REWIND or
            PlaybackStateCompat.ACTION_FAST_FORWARD

        val replayAction = PlaybackStateCompat.CustomAction.Builder(
            CUSTOM_ACTION_REPLAY_15,
            getString(R.string.action_replay_15),
            R.drawable.ic_replay_15
        ).build()

        val forwardAction = PlaybackStateCompat.CustomAction.Builder(
            CUSTOM_ACTION_FORWARD_30,
            getString(R.string.action_forward_30),
            R.drawable.ic_forward_30
        ).build()

        val speed = if (snapshot.isPlaying) snapshot.playbackSpeed else 0f
        val updateTime = snapshot.updatedAtElapsedMs.takeIf { it > 0L }
            ?: SystemClock.elapsedRealtime()

        return PlaybackStateCompat.Builder()
            .setActions(actions)
            .addCustomAction(replayAction)
            .addCustomAction(forwardAction)
            .setState(state, snapshot.positionMs, speed, updateTime)
            .build()
    }

    private fun buildNotification(snapshot: PlaybackSnapshot): Notification {
        val title = snapshot.title.ifBlank { getString(R.string.notification_default_title) }
        val subtitle = snapshot.artist.ifBlank {
            snapshot.album.ifBlank {
                if (snapshot.title.isNotBlank() || snapshot.isPlaying) {
                    getString(R.string.app_name)
                } else {
                    getString(R.string.notification_default_subtitle)
                }
            }
        }

        val replayAction = NotificationCompat.Action(
            R.drawable.ic_replay_15,
            getString(R.string.action_replay_15),
            createServiceActionPendingIntent(ACTION_REPLAY_15, REQUEST_CODE_REPLAY)
        )

        val playPauseAction = if (snapshot.isPlaying) {
            NotificationCompat.Action(
                R.drawable.ic_pause,
                getString(R.string.action_pause),
                createServiceActionPendingIntent(ACTION_PAUSE, REQUEST_CODE_PAUSE)
            )
        } else {
            NotificationCompat.Action(
                R.drawable.ic_play,
                getString(R.string.action_play),
                createServiceActionPendingIntent(
                    ACTION_PLAY,
                    REQUEST_CODE_PLAY,
                    useForegroundService = true
                )
            )
        }

        val forwardAction = NotificationCompat.Action(
            R.drawable.ic_forward_30,
            getString(R.string.action_forward_30),
            createServiceActionPendingIntent(ACTION_FORWARD_30, REQUEST_CODE_FORWARD)
        )

        val builder = NotificationCompat.Builder(this, PodcastApp.CHANNEL_ID_PLAYBACK)
            .setSmallIcon(R.drawable.ic_notification_podcast)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setLargeIcon(currentArtworkBitmap)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setOngoing(snapshot.isPlaying)
            .setSilent(true)
            .addAction(replayAction)
            .addAction(playPauseAction)
            .addAction(forwardAction)
            .setStyle(
                MediaNotificationCompat.MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )

        createContentPendingIntent()?.let { builder.setContentIntent(it) }
        return builder.build()
    }

    private fun createContentPendingIntent(): PendingIntent? {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        } ?: return null

        return PendingIntent.getActivity(
            this,
            REQUEST_CODE_CONTENT,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createServiceActionPendingIntent(
        action: String,
        requestCode: Int,
        useForegroundService: Boolean = false
    ): PendingIntent {
        val intent = Intent(this, PlaybackService::class.java).apply {
            this.action = action
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (useForegroundService) {
            PendingIntent.getForegroundService(this, requestCode, intent, flags)
        } else {
            PendingIntent.getService(this, requestCode, intent, flags)
        }
    }

    private fun startForegroundSafely(notification: Notification) {
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
            isForeground = true
        } catch (e: ForegroundServiceStartNotAllowedException) {
            Log.w(TAG, "Foreground start denied in background; falling back to regular notification", e)
            isForeground = false
            postNotificationSafely(notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "Foreground start security error; falling back to regular notification", e)
            isForeground = false
            postNotificationSafely(notification)
        }
    }

    private fun buildNotificationKey(snapshot: PlaybackSnapshot): String = buildString {
        append(snapshot.isPlaying)
        append('|')
        append(snapshot.title)
        append('|')
        append(snapshot.artist)
        append('|')
        append(snapshot.album)
        append('|')
        append(currentArtworkUrl)
        append('|')
        append(System.identityHashCode(currentArtworkBitmap))
    }

    @Suppress("DEPRECATION")
    private fun extractKeyEvent(intent: Intent?): KeyEvent? {
        if (intent == null) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
        }
    }

    private fun postNotificationSafely(notification: Notification) {
        try {
            notificationManager.notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // Notification permission may be denied on Android 13+; service stays operational
        }
    }

    private fun acquireWakeLock() {
        if (::wakeLock.isInitialized && !wakeLock.isHeld) {
            wakeLock.acquire(MAX_WAKELOCK_MS)
        }
    }

    private fun releaseWakeLock() {
        if (::wakeLock.isInitialized && wakeLock.isHeld) {
            wakeLock.release()
        }
    }

    private fun stopAndShutdown() {
        if (isShuttingDown) {
            return
        }
        isShuttingDown = true
        SleepTimerManager.cancel()
        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        isForeground = false
        notificationManager.cancel(NOTIFICATION_ID)
        if (::mediaSession.isInitialized) {
            mediaSession.isActive = false
        }
        PodcastWebViewManager.stopAndDestroy()
        stopSelf()
    }

    companion object {
        const val ACTION_ENSURE_SERVICE = "com.nick.applepodcasts.action.ENSURE_SERVICE"
        const val ACTION_TOGGLE_PLAY_PAUSE = "com.nick.applepodcasts.action.TOGGLE_PLAY_PAUSE"
        const val ACTION_PLAY = "com.nick.applepodcasts.action.PLAY"
        const val ACTION_PAUSE = "com.nick.applepodcasts.action.PAUSE"
        const val ACTION_REPLAY_15 = "com.nick.applepodcasts.action.REPLAY_15"
        const val ACTION_FORWARD_30 = "com.nick.applepodcasts.action.FORWARD_30"
        const val ACTION_STOP_AND_EXIT = "com.nick.applepodcasts.action.STOP_AND_EXIT"

        private const val CUSTOM_ACTION_REPLAY_15 = "com.nick.applepodcasts.custom.REPLAY_15"
        private const val CUSTOM_ACTION_FORWARD_30 = "com.nick.applepodcasts.custom.FORWARD_30"

        private const val TAG = "PlaybackService"
        private const val SESSION_TAG = "ApplePodcastsSession"
        private const val WAKELOCK_TAG = "ApplePodcasts:PlaybackWakeLock"
        private const val NOTIFICATION_ID = 1001
        private const val SEEK_BACKWARD_SECONDS = -15
        private const val SEEK_FORWARD_SECONDS = 30
        private const val MAX_WAKELOCK_MS = 12 * 60 * 60 * 1000L
        private const val PLAY_START_GRACE_MS = 8_000L
        private const val ARTWORK_RETRY_COOLDOWN_MS = 10_000L

        private const val REQUEST_CODE_CONTENT = 0
        private const val REQUEST_CODE_PLAY = 1
        private const val REQUEST_CODE_PAUSE = 2
        private const val REQUEST_CODE_REPLAY = 3
        private const val REQUEST_CODE_FORWARD = 4

        fun ensureStarted(context: Context) {
            val intent = Intent(context, PlaybackService::class.java).apply {
                action = ACTION_ENSURE_SERVICE
            }
            runCatching { context.startService(intent) }
        }

        fun stopAndExit(context: Context) {
            val appCtx = context.applicationContext
            SleepTimerManager.cancel()
            PodcastWebViewManager.stopAndDestroy()
            runCatching {
                appCtx.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
            }
            runCatching {
                appCtx.stopService(Intent(appCtx, PlaybackService::class.java))
            }
        }
    }
}
