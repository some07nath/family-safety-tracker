package com.familysafety.tracker.sync

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.familysafety.tracker.FamilySafetyApp
import com.familysafety.tracker.R
import com.familysafety.tracker.ui.MainActivity
import com.familysafety.tracker.util.TimeFormatUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class BackgroundCheckInService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null
    private var isStartedForeground = false

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForegroundCleanly()
                return START_NOT_STICKY
            }
            ACTION_REFRESH_NOTIFICATION -> {
                if (isStartedForeground) {
                    updateNotification()
                }
                return START_STICKY
            }
        }

        val repository = FamilySafetyApp.instance.repository
        if (!hasAnyLocationPermission(this) ||
            !repository.isSharingEnabled.value ||
            !repository.isKeepAliveServiceEnabled.value
        ) {
            stopForegroundCleanly()
            return START_NOT_STICKY
        }

        if (!isStartedForeground) {
            val notification = buildNotification()
            val started = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                true
            }.getOrDefault(false)

            if (!started) {
                stopSelf()
                return START_NOT_STICKY
            }
            isStartedForeground = true
        } else {
            updateNotification()
        }

        startMonitorLoop()
        return START_STICKY
    }

    private fun startMonitorLoop() {
        if (monitorJob?.isActive == true) return
        monitorJob = serviceScope.launch {
            while (isActive) {
                delay(60_000L)
                if (!isActive) break

                val repository = FamilySafetyApp.instance.repository
                if (!repository.isSharingEnabled.value ||
                    !repository.isKeepAliveServiceEnabled.value ||
                    !hasAnyLocationPermission(this@BackgroundCheckInService)
                ) {
                    stopForegroundCleanly()
                    break
                }

                val now = System.currentTimeMillis()
                val nextAlarmAt = CheckInAlarmScheduler.getNextAlarmTime(this@BackgroundCheckInService)
                val lastSuccess = repository.lastSyncedTime.value

                // Fallback guard: if AlarmManager was delayed past due time (or > 15m30s since last sync)
                val isAlarmOverdue = nextAlarmAt in 1..now
                val isOverInterval = lastSuccess > 0L && (now - lastSuccess) >= 15L * 60L * 1000L + 30_000L

                if (isAlarmOverdue || isOverInterval) {
                    CheckInAlarmScheduler.scheduleNext15MinAlarm(
                        this@BackgroundCheckInService,
                        forceReschedule = true
                    )
                    repository.refreshScheduleStatus()
                    repository.performPeriodicCheckIn(isAlarmTriggered = true)
                    updateNotification()
                }
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val repository = FamilySafetyApp.instance.repository
        if (repository.isSharingEnabled.value) {
            CheckInAlarmScheduler.scheduleNext15MinAlarm(this, forceReschedule = false)
            repository.schedulePeriodic15MinSync()
        }
    }

    private fun stopForegroundCleanly() {
        isStartedForeground = false
        monitorJob?.cancel()
        monitorJob = null
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        isStartedForeground = false
        monitorJob?.cancel()
        serviceScope.cancel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(): Notification {
        val repository = FamilySafetyApp.instance.repository
        val lastSynced = repository.lastSyncedTime.value
        val nextAt = CheckInAlarmScheduler.getNextAlarmTime(this)

        val lastText = if (lastSynced > 0L) {
            "Last: ${TimeFormatUtils.formatClockTime(lastSynced)}"
        } else {
            "Last: Pending"
        }
        val nextText = if (nextAt > 0L) {
            "Next: ${TimeFormatUtils.formatClockTime(nextAt)}"
        } else {
            "Every 15 min"
        }

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Family 15-Min Check-In Active")
            .setContentText("$lastText • $nextText")
            .setSmallIcon(R.drawable.ic_stat_location)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pendingIntent)
            .build()
    }

    private fun updateNotification() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        manager.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "15-Minute Check-In Monitor",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps 15-minute location check-ins reliable when the screen is off"
                setShowBadge(false)
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            manager?.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val CHANNEL_ID = "checkin_keepalive_channel"
        private const val NOTIFICATION_ID = 1502
        private const val ACTION_START = "com.familysafety.tracker.ACTION_KEEPALIVE_START"
        private const val ACTION_STOP = "com.familysafety.tracker.ACTION_KEEPALIVE_STOP"
        private const val ACTION_REFRESH_NOTIFICATION = "com.familysafety.tracker.ACTION_KEEPALIVE_REFRESH"

        fun hasAnyLocationPermission(context: Context): Boolean {
            val fine = ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            val coarse = ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            return fine || coarse
        }

        fun startFromForeground(context: Context) {
            val repository = FamilySafetyApp.instance.repository
            if (!hasAnyLocationPermission(context) ||
                !repository.isSharingEnabled.value ||
                !repository.isKeepAliveServiceEnabled.value
            ) {
                return
            }
            val intent = Intent(context, BackgroundCheckInService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun refreshNotificationIfRunning(context: Context) {
            val repository = FamilySafetyApp.instance.repository
            if (!repository.isSharingEnabled.value || !repository.isKeepAliveServiceEnabled.value) return
            val intent = Intent(context, BackgroundCheckInService::class.java).apply {
                action = ACTION_REFRESH_NOTIFICATION
            }
            runCatching { context.startService(intent) }
        }

        fun stop(context: Context) {
            val intent = Intent(context, BackgroundCheckInService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }
}
