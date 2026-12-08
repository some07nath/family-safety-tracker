package com.familysafety.tracker.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "member_location_logs",
    indices = [Index(value = ["memberId", "timestamp"], unique = true)]
)
data class MemberLogEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val memberId: String,
    val latitude: Double,
    val longitude: Double,
    val accuracy: Float,
    val batteryLevel: Int,
    val isCharging: Boolean,
    val activityType: String,
    val timestamp: Long
)
