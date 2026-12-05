package com.familysafety.tracker

import android.app.Application
import com.familysafety.tracker.data.repository.LocationRepository

class FamilySafetyApp : Application() {

    lateinit var repository: LocationRepository
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this

        repository = LocationRepository(this)
        repository.schedulePeriodic15MinSync()
    }

    companion object {
        lateinit var instance: FamilySafetyApp
            private set
    }
}
