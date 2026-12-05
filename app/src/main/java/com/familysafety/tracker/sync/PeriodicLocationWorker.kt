package com.familysafety.tracker.sync

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.familysafety.tracker.FamilySafetyApp

class PeriodicLocationWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val repository = FamilySafetyApp.instance.repository
        return try {
            if (repository.isSharingEnabled.value) {
                CheckInAlarmScheduler.scheduleNext15MinAlarm(applicationContext, forceReschedule = false)
                repository.refreshScheduleStatus()
            }
            repository.performPeriodicCheckIn(isAlarmTriggered = false)
            Result.success()
        } catch (e: Exception) {
            e.printStackTrace()
            Result.retry()
        }
    }
}
