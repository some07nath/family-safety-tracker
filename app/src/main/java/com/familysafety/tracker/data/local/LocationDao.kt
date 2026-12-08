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

    @Query("SELECT * FROM offline_location_points WHERE isSynced = 0 AND timestamp >= :minTimestamp ORDER BY timestamp ASC")
    suspend fun getUnsyncedLocationsSince(minTimestamp: Long): List<OfflineLocationEntity>

    @Query("SELECT * FROM offline_location_points WHERE isSynced = 0 ORDER BY timestamp ASC")
    suspend fun getUnsyncedLocations(): List<OfflineLocationEntity>

    @Query("UPDATE offline_location_points SET isSynced = 1 WHERE id IN (:ids)")
    suspend fun markAsSynced(ids: List<Long>)

    @Query("DELETE FROM offline_location_points WHERE isSynced = 1 AND timestamp < :olderThanTimestamp")
    suspend fun deleteOldSyncedLocations(olderThanTimestamp: Long)

    @Query("DELETE FROM offline_location_points WHERE timestamp < :olderThanTimestamp")
    suspend fun deleteOfflinePointsOlderThan(olderThanTimestamp: Long)

    @Query("SELECT COUNT(*) FROM offline_location_points WHERE isSynced = 0")
    fun getUnsyncedCountFlow(): Flow<Int>

    // --- Connected Family Members (Last Known Locations Preserved Offline) ---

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

    // --- 24-Hour Location Logs (Self + Connected Members) ---

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMemberLogs(logs: List<MemberLogEntity>)

    @Query("SELECT * FROM member_location_logs WHERE memberId = :memberId AND timestamp >= :sinceTimestamp ORDER BY timestamp DESC")
    suspend fun getMemberLogsSince(memberId: String, sinceTimestamp: Long): List<MemberLogEntity>

    @Query("SELECT * FROM member_location_logs WHERE memberId = :memberId ORDER BY timestamp DESC LIMIT 1")
    suspend fun getLatestMemberLog(memberId: String): MemberLogEntity?

    @Query("SELECT memberId, COUNT(*) as logCount FROM member_location_logs WHERE timestamp >= :sinceTimestamp GROUP BY memberId")
    suspend fun getLogCountsSince(sinceTimestamp: Long): List<MemberLogCount>

    @Query("DELETE FROM member_location_logs WHERE timestamp < :olderThanTimestamp")
    suspend fun deleteMemberLogsOlderThan(olderThanTimestamp: Long)

    @Query("DELETE FROM member_location_logs WHERE memberId = :memberId")
    suspend fun deleteLogsForMember(memberId: String)

    @Query("DELETE FROM member_location_logs WHERE memberId != 'user_me'")
    suspend fun deleteAllRemoteMemberLogs()
}

data class MemberLogCount(
    val memberId: String,
    val logCount: Int
)
