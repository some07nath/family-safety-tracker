package com.familysafety.tracker.data.model

data class FamilyMember(
    val id: String,
    val name: String,
    val relationship: String,
    val latitude: Double,
    val longitude: Double,
    val accuracy: Float,
    val speedKmh: Float,
    val bearing: Float,
    val batteryLevel: Int,
    val isCharging: Boolean,
    val activityType: ActivityType,
    val lastUpdated: Long,
    val isOnline: Boolean,
    val isCurrentUser: Boolean = false,
    val circleCode: String = "",
    val receivedAt: Long = System.currentTimeMillis()
)

data class LocationLogEntry(
    val latitude: Double,
    val longitude: Double,
    val accuracy: Float,
    val batteryLevel: Int,
    val isCharging: Boolean,
    val activityType: ActivityType,
    val timestamp: Long
)
