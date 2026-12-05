package com.familysafety.tracker.sync

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

object CheckInAlarmScheduler {

    const val CHECK_IN_INTERVAL_MS = 15L * 60L * 1000L
    private const val PREFS_NAME = "family_circle_prefs"
    private const val KEY_NEXT_ALARM_AT = "next_alarm_trigger_at"
    private const val REQUEST_CODE = 15001

    fun canScheduleExactAlarms(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        return alarmManager.canScheduleExactAlarms()
    }

    fun getNextAlarmTime(context: Context): Long {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getLong(KEY_NEXT_ALARM_AT, 0L)
    }

    fun scheduleNext15MinAlarm(context: Context, forceReschedule: Boolean = false): Long {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean("sharing_enabled", true)) {
            cancelAlarm(context)
            return 0L
        }

        val now = System.currentTimeMillis()
        val savedTrigger = prefs.getLong(KEY_NEXT_ALARM_AT, 0L)
        val existingPending = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            buildAlarmIntent(context),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )

        if (!forceReschedule && existingPending != null && savedTrigger > now) {
            return savedTrigger
        }

        val triggerAt = now + CHECK_IN_INTERVAL_MS
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return 0L
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            buildAlarmIntent(context),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        try {
            if (canScheduleExactAlarms(context)) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
            }
        } catch (_: SecurityException) {
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
        }

        prefs.edit().putLong(KEY_NEXT_ALARM_AT, triggerAt).apply()
        return triggerAt
    }

    fun cancelAlarm(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val existingPending = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            buildAlarmIntent(context),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (existingPending != null) {
            alarmManager?.cancel(existingPending)
            existingPending.cancel()
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_NEXT_ALARM_AT, 0L)
            .apply()
    }

    private fun buildAlarmIntent(context: Context): Intent {
        return Intent(context, CheckInAlarmReceiver::class.java).apply {
            action = "com.familysafety.tracker.ACTION_PERIODIC_CHECKIN_ALARM"
        }
    }
}
