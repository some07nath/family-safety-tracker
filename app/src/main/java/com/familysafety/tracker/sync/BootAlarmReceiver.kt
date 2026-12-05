package com.familysafety.tracker.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.familysafety.tracker.FamilySafetyApp

class BootAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val prefs = context.getSharedPreferences("family_circle_prefs", Context.MODE_PRIVATE)
            if (prefs.getBoolean("sharing_enabled", true)) {
                CheckInAlarmScheduler.scheduleNext15MinAlarm(context, forceReschedule = true)
                FamilySafetyApp.instance.repository.schedulePeriodic15MinSync()
            }
        }
    }
}
