package com.familysafety.tracker.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "connected_members")
data class ConnectedMemberEntity(
    @PrimaryKey
    val userId: String,
    val name: String,
    val relationship: String,
    val circleCode: String,
    val latitude: Double,
    val longitude: Double,
    val accuracy: Float,
    val speedKmh: Float,
    val bearing: Float,
    val batteryLevel: Int,
    val isCharging: Boolean,
    val activityType: String,
    val lastUpdated: Long,
    val isOnline: Boolean,
    val receivedAt: Long
)
