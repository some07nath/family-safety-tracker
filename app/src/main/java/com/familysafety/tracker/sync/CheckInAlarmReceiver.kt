package com.familysafety.tracker.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import com.familysafety.tracker.FamilySafetyApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class CheckInAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val repository = FamilySafetyApp.instance.repository
        if (!repository.isSharingEnabled.value) {
            CheckInAlarmScheduler.cancelAlarm(context)
            repository.refreshScheduleStatus()
            return
        }

        // Schedule the next 15-minute Doze-resistant wakeup immediately
        CheckInAlarmScheduler.scheduleNext15MinAlarm(context, forceReschedule = true)
        repository.refreshScheduleStatus()

        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = runCatching {
            powerManager?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "FamilySafety:CheckInAlarmWakeLock"
            )?.apply {
                setReferenceCounted(false)
                acquire(25_000L)
            }
        }.getOrNull()

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val completed = withTimeoutOrNull(18_000L) {
                    repository.performPeriodicCheckIn(isAlarmTriggered = true)
                }
                if (completed == null) {
                    repository.scheduleOfflineSync()
                }
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                runCatching {
                    if (wakeLock?.isHeld == true) {
                        wakeLock.release()
                    }
                }
                pendingResult.finish()
            }
        }
    }
}
