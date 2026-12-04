package com.familysafety.tracker

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.familysafety.tracker.data.model.SosAlert
import com.familysafety.tracker.data.repository.LocationRepository
import com.familysafety.tracker.ui.MainActivity

class FamilySafetyApp : Application() {

    lateinit var repository: LocationRepository
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this

        // Initialize OpenStreetMap (OSMDroid) tile caching and user agent
        val config = org.osmdroid.config.Configuration.getInstance()
        config.load(this, getSharedPreferences("osmdroid_prefs", Context.MODE_PRIVATE))
        config.userAgentValue = "FamilySafetyTracker/1.1.0 (Android; com.familysafety.tracker)"
        config.osmdroidBasePath = cacheDir
        config.osmdroidTileCache = java.io.File(cacheDir, "tiles")

        createNotificationChannels()

        repository = LocationRepository(this)
        repository.onExternalSosTriggered = { alert ->
            showIncomingSosNotification(alert)
        }
    }

    private fun showIncomingSosNotification(alert: SosAlert) {
        try {
            val openIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getActivity(this, 911, openIntent, flags)

            val notification = NotificationCompat.Builder(this, CHANNEL_ID_SOS)
                .setContentTitle("EMERGENCY SOS from ${alert.senderName}!")
                .setContentText("Tap to view location (${"%.4f".format(alert.latitude)}, ${"%.4f".format(alert.longitude)}) • Bat: ${alert.batteryLevel}%")
                .setSmallIcon(R.drawable.ic_stat_location)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()

            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(2001, notification)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            val trackingChannel = NotificationChannel(
                CHANNEL_ID_TRACKING,
                getString(R.string.tracking_notification_channel),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.tracking_notification_text)
                setShowBadge(false)
            }

            val sosChannel = NotificationChannel(
                CHANNEL_ID_SOS,
                getString(R.string.sos_notification_channel),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Critical SOS alert notifications with alarm"
                enableVibration(true)
            }

            notificationManager.createNotificationChannel(trackingChannel)
            notificationManager.createNotificationChannel(sosChannel)
        }
    }

    companion object {
        const val CHANNEL_ID_TRACKING = "channel_location_tracking"
        const val CHANNEL_ID_SOS = "channel_sos_emergency"

        lateinit var instance: FamilySafetyApp
            private set
    }
}
