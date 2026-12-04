package com.familysafety.tracker.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            val prefs = context.getSharedPreferences("family_circle_prefs", Context.MODE_PRIVATE)
            val wasRunning = prefs.getBoolean("service_was_running", false)
            if (wasRunning) {
                LocationTrackingService.startService(context)
            }
        }
    }
}
