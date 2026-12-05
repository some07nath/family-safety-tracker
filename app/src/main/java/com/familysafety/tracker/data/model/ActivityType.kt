package com.familysafety.tracker.data.model

enum class ActivityType(val displayName: String) {
    STILL("Stationary"),
    WALKING("Walking"),
    RUNNING("Running"),
    ON_BICYCLE("Cycling"),
    IN_VEHICLE("Driving"),
    UNKNOWN("Unknown");

    companion object {
        fun fromSpeedKmh(speedKmh: Float): ActivityType {
            return when {
                speedKmh.isNaN() || speedKmh < 0f -> UNKNOWN
                speedKmh < 1.5f -> STILL
                speedKmh < 7.5f -> WALKING
                speedKmh < 14.0f -> RUNNING
                speedKmh < 28.0f -> ON_BICYCLE
                else -> IN_VEHICLE
            }
        }
    }
}
