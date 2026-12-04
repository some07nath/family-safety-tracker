package com.familysafety.tracker.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "member_history_points",
    indices = [Index(value = ["memberId", "timestamp"])]
)
data class MemberHistoryEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val memberId: String,
    val latitude: Double,
    val longitude: Double,
    val accuracy: Float,
    val speed: Float,
    val bearing: Float,
    val activityType: String,
    val timestamp: Long
)
