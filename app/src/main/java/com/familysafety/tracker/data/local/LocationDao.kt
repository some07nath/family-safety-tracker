package com.familysafety.tracker.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface LocationDao {

    // --- Offline Sync Queue (Current User) ---

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: OfflineLocationEntity): Long

    @Query("SELECT * FROM offline_location_points WHERE isSynced = 0 ORDER BY timestamp ASC")
    suspend fun getUnsyncedLocations(): List<OfflineLocationEntity>

    @Query("UPDATE offline_location_points SET isSynced = 1 WHERE id IN (:ids)")
    suspend fun markAsSynced(ids: List<Long>)

    @Query("DELETE FROM offline_location_points WHERE isSynced = 1 AND timestamp < :olderThanTimestamp")
    suspend fun deleteOldSyncedLocations(olderThanTimestamp: Long)

    @Query("SELECT COUNT(*) FROM offline_location_points WHERE isSynced = 0")
    fun getUnsyncedCountFlow(): Flow<Int>

    // --- Connected Family Members (Last Known Online Locations Preserved Offline) ---

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertConnectedMember(member: ConnectedMemberEntity)

    @Query("SELECT * FROM connected_members ORDER BY name ASC")
    suspend fun getAllConnectedMembers(): List<ConnectedMemberEntity>

    @Query("SELECT * FROM connected_members WHERE userId = :userId LIMIT 1")
    suspend fun getConnectedMember(userId: String): ConnectedMemberEntity?

    @Query("DELETE FROM connected_members WHERE userId = :userId")
    suspend fun deleteConnectedMember(userId: String)

    @Query("DELETE FROM connected_members WHERE circleCode = :circleCode")
    suspend fun deleteMembersByCircle(circleCode: String)

    @Query("DELETE FROM connected_members")
    suspend fun deleteAllConnectedMembers()

    // --- Route History for Timeline Playback ---

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertHistoryPoint(point: MemberHistoryEntity): Long

    @Query("SELECT * FROM member_history_points WHERE memberId = :memberId AND timestamp BETWEEN :startTime AND :endTime ORDER BY timestamp ASC")
    suspend fun getHistoryForMember(memberId: String, startTime: Long, endTime: Long): List<MemberHistoryEntity>

    @Query("SELECT * FROM member_history_points WHERE memberId = :memberId ORDER BY timestamp DESC LIMIT 1")
    suspend fun getLatestHistoryPoint(memberId: String): MemberHistoryEntity?
}
