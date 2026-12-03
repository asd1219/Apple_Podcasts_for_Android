package com.nick.applepodcasts

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.res.Configuration
import com.nick.applepodcasts.service.CustomProxyManager

class PodcastApp : Application() {

    override fun onCreate() {
        super.onCreate()
        CustomProxyManager.init(this)
        createNotificationChannels()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val playbackChannel = NotificationChannel(
            CHANNEL_ID_PLAYBACK,
            getString(R.string.notification_channel_playback_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_playback_description)
            setShowBadge(false)
            setSound(null, null)
        }
        val downloadChannel = NotificationChannel(
            CHANNEL_ID_DOWNLOAD,
            getString(R.string.notification_channel_download_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_download_description)
            setShowBadge(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(playbackChannel)
        manager.createNotificationChannel(downloadChannel)
    }

    companion object {
        const val CHANNEL_ID_PLAYBACK = "podcast_playback"
        const val CHANNEL_ID_DOWNLOAD = "podcast_download"
    }
}
