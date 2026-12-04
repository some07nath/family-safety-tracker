package com.familysafety.tracker.data.repository

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.familysafety.tracker.data.local.AppDatabase
import com.familysafety.tracker.data.local.ConnectedMemberEntity
import com.familysafety.tracker.data.local.MemberHistoryEntity
import com.familysafety.tracker.data.local.OfflineLocationEntity
import com.familysafety.tracker.data.model.ActivityType
import com.familysafety.tracker.data.model.FamilyMember
import com.familysafety.tracker.data.model.LocationPoint
import com.familysafety.tracker.data.model.SosAlert
import com.familysafety.tracker.sync.LocationSyncWorker
import com.familysafety.tracker.sync.RealtimeSyncManager
import com.familysafety.tracker.sync.SyncConnectionState
import com.familysafety.tracker.util.CircleCrypto
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

sealed class JoinCircleResult {
    data class Success(val code: String) : JoinCircleResult()
    data class AlreadyJoined(val code: String) : JoinCircleResult()
    object InvalidCode : JoinCircleResult()
}

class LocationRepository(private val context: Context) {

    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val db = AppDatabase.getInstance(context)
    private val locationDao = db.locationDao()
    private val workManager = WorkManager.getInstance(context)
    private val prefs = context.getSharedPreferences("family_circle_prefs", Context.MODE_PRIVATE)

    val unsyncedCountFlow: Flow<Int> = locationDao.getUnsyncedCountFlow()

    private val _familyMembers = MutableStateFlow<List<FamilyMember>>(emptyList())
    val familyMembers: StateFlow<List<FamilyMember>> = _familyMembers.asStateFlow()

    private val _userId: String
    val userId: String get() = _userId

    private val _userName = MutableStateFlow("Me")
    val userName: StateFlow<String> = _userName.asStateFlow()

    private val _myCircleCode = MutableStateFlow("")
    val myCircleCode: StateFlow<String> = _myCircleCode.asStateFlow()

    private val _connectedCircles = MutableStateFlow<Set<String>>(emptySet())
    val connectedCircles: StateFlow<Set<String>> = _connectedCircles.asStateFlow()

    private val _isSharingEnabled = MutableStateFlow(true)
    val isSharingEnabled: StateFlow<Boolean> = _isSharingEnabled.asStateFlow()

    private val _isNetworkOnline = MutableStateFlow(false)
    val isNetworkOnline: StateFlow<Boolean> = _isNetworkOnline.asStateFlow()

    private val _hasLocationPermission = MutableStateFlow(false)
    val hasLocationPermission: StateFlow<Boolean> = _hasLocationPermission.asStateFlow()

    private val _isGpsEnabled = MutableStateFlow(true)
    val isGpsEnabled: StateFlow<Boolean> = _isGpsEnabled.asStateFlow()

    private val _incomingSosAlert = MutableStateFlow<SosAlert?>(null)
    val incomingSosAlert: StateFlow<SosAlert?> = _incomingSosAlert.asStateFlow()

    var onExternalSosTriggered: ((SosAlert) -> Unit)? = null

    private val presenceMap = ConcurrentHashMap<String, Boolean>()
    private var currentUserMember: FamilyMember? = null
    private val remoteMembersMap = ConcurrentHashMap<String, FamilyMember>()

    private lateinit var realtimeSync: RealtimeSyncManager
    val syncConnectionState: StateFlow<SyncConnectionState>

    init {
        val storedId = prefs.getString("user_id", null)
        _userId = if (!storedId.isNullOrBlank()) {
            storedId
        } else {
            UUID.randomUUID().toString().also {
                prefs.edit().putString("user_id", it).apply()
            }
        }

        val defaultName = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Family Member"
        _userName.value = prefs.getString("user_name", defaultName) ?: defaultName
        _isSharingEnabled.value = prefs.getBoolean("sharing_enabled", true)

        val savedPrimary = prefs.getString("primary_circle_code", null)
            ?: CircleCrypto.generateCircleCode().also {
                prefs.edit().putString("primary_circle_code", it).apply()
            }
        _myCircleCode.value = savedPrimary

        val savedSet = prefs.getStringSet("connected_circles", null)?.toMutableSet() ?: mutableSetOf()
        if (savedSet.isEmpty()) {
            savedSet.add(savedPrimary)
            prefs.edit().putStringSet("connected_circles", savedSet).apply()
        }
        _connectedCircles.value = savedSet

        realtimeSync = RealtimeSyncManager(
            userId = _userId,
            onMemberLocationReceived = { member, isRetained ->
                handleRemoteMemberLocation(member, isRetained)
            },
            onMemberPresenceReceived = { senderId, circleCode, isOnline, ts ->
                handleRemoteMemberPresence(senderId, circleCode, isOnline, ts)
            },
            onMemberHistoryBatchReceived = { senderId, points ->
                handleRemoteHistoryBatch(senderId, points)
            },
            onSosReceived = { alert ->
                _incomingSosAlert.value = alert
                onExternalSosTriggered?.invoke(alert)
            },
            onConnectedReady = {
                repoScope.launch {
                    val me = currentUserMember
                    if (_isSharingEnabled.value && me != null) {
                        realtimeSync.publishLocation(
                            userName = _userName.value,
                            latitude = me.latitude,
                            longitude = me.longitude,
                            accuracy = me.accuracy,
                            speedKmh = me.speedKmh,
                            bearing = me.bearing,
                            batteryLevel = me.batteryLevel,
                            isCharging = me.isCharging,
                            activityType = me.activityType,
                            timestamp = me.lastUpdated
                        )
                    } else if (!_isSharingEnabled.value) {
                        realtimeSync.publishPresence(false)
                    }
                    syncPendingLocations()
                }
            }
        )
        syncConnectionState = realtimeSync.connectionState

        _isNetworkOnline.value = isOnline()
        registerNetworkObserver()

        repoScope.launch {
            loadCachedMembersFromDb()
            realtimeSync.updateCircles(_connectedCircles.value, _myCircleCode.value)
        }

        startHeartbeatAndStalenessLoop()
        refreshCurrentUserLocation()
    }

    private suspend fun loadCachedMembersFromDb() {
        val cached = locationDao.getAllConnectedMembers()
        for (entity in cached) {
            val activity = runCatching { ActivityType.valueOf(entity.activityType) }
                .getOrDefault(ActivityType.STILL)
            // Treat cached members as offline until live presence arrives from broker
            remoteMembersMap[entity.userId] = FamilyMember(
                id = entity.userId,
                name = entity.name,
                relationship = entity.relationship,
                latitude = entity.latitude,
                longitude = entity.longitude,
                accuracy = entity.accuracy,
                speedKmh = entity.speedKmh,
                bearing = entity.bearing,
                batteryLevel = entity.batteryLevel,
                isCharging = entity.isCharging,
                activityType = activity,
                lastUpdated = entity.lastUpdated,
                isOnline = false,
                isCurrentUser = false,
                circleCode = entity.circleCode,
                receivedAt = entity.receivedAt
            )
        }
        rebuildMembersFlow()
    }

    private fun handleRemoteMemberLocation(member: FamilyMember, isRetained: Boolean) {
        repoScope.launch {
            val knownPresence = presenceMap[member.id]
            val resolvedOnline = if (isRetained) {
                knownPresence ?: false
            } else {
                presenceMap[member.id] = true
                true
            }

            val updatedMember = member.copy(
                isOnline = resolvedOnline,
                receivedAt = System.currentTimeMillis()
            )
            remoteMembersMap[member.id] = updatedMember

            locationDao.upsertConnectedMember(
                ConnectedMemberEntity(
                    userId = updatedMember.id,
                    name = updatedMember.name,
                    relationship = updatedMember.relationship,
                    circleCode = updatedMember.circleCode,
                    latitude = updatedMember.latitude,
                    longitude = updatedMember.longitude,
                    accuracy = updatedMember.accuracy,
                    speedKmh = updatedMember.speedKmh,
                    bearing = updatedMember.bearing,
                    batteryLevel = updatedMember.batteryLevel,
                    isCharging = updatedMember.isCharging,
                    activityType = updatedMember.activityType.name,
                    lastUpdated = updatedMember.lastUpdated,
                    isOnline = updatedMember.isOnline,
                    receivedAt = updatedMember.receivedAt
                )
            )

            // Save to route history if not redundant
            val latest = locationDao.getLatestHistoryPoint(updatedMember.id)
            if (latest == null ||
                updatedMember.lastUpdated - latest.timestamp >= 15_000L ||
                distanceMeters(latest.latitude, latest.longitude, updatedMember.latitude, updatedMember.longitude) >= 15f
            ) {
                locationDao.insertHistoryPoint(
                    MemberHistoryEntity(
                        memberId = updatedMember.id,
                        latitude = updatedMember.latitude,
                        longitude = updatedMember.longitude,
                        accuracy = updatedMember.accuracy,
                        speed = updatedMember.speedKmh / 3.6f,
                        bearing = updatedMember.bearing,
                        activityType = updatedMember.activityType.name,
                        timestamp = updatedMember.lastUpdated
                    )
                )
            }

            rebuildMembersFlow()
        }
    }

    private fun handleRemoteMemberPresence(
        senderId: String,
        circleCode: String,
        isOnline: Boolean,
        timestamp: Long
    ) {
        repoScope.launch {
            presenceMap[senderId] = isOnline
            val existing = remoteMembersMap[senderId]
            if (existing != null) {
                val updated = existing.copy(
                    isOnline = isOnline,
                    receivedAt = if (isOnline) System.currentTimeMillis() else existing.receivedAt
                )
                remoteMembersMap[senderId] = updated
                locationDao.upsertConnectedMember(
                    ConnectedMemberEntity(
                        userId = updated.id,
                        name = updated.name,
                        relationship = updated.relationship,
                        circleCode = updated.circleCode.ifEmpty { circleCode },
                        latitude = updated.latitude,
                        longitude = updated.longitude,
                        accuracy = updated.accuracy,
                        speedKmh = updated.speedKmh,
                        bearing = updated.bearing,
                        batteryLevel = updated.batteryLevel,
                        isCharging = updated.isCharging,
                        activityType = updated.activityType.name,
                        lastUpdated = updated.lastUpdated,
                        isOnline = isOnline,
                        receivedAt = updated.receivedAt
                    )
                )
                rebuildMembersFlow()
            }
        }
    }

    private fun handleRemoteHistoryBatch(memberId: String, points: List<LocationPoint>) {
        repoScope.launch {
            for (point in points) {
                locationDao.insertHistoryPoint(
                    MemberHistoryEntity(
                        memberId = memberId,
                        latitude = point.latitude,
                        longitude = point.longitude,
                        accuracy = point.accuracy,
                        speed = point.speed,
                        bearing = point.bearing,
                        activityType = point.activityType.name,
                        timestamp = point.timestamp
                    )
                )
            }
        }
    }

    private fun startHeartbeatAndStalenessLoop() {
        repoScope.launch {
            while (isActive) {
                delay(25_000L)
                val now = System.currentTimeMillis()

                // 1. Mark members offline if no live update/heartbeat in last 90 seconds
                var changed = false
                for ((id, member) in remoteMembersMap) {
                    if (member.isOnline && (now - member.receivedAt) > 90_000L) {
                        presenceMap[id] = false
                        val offlineMember = member.copy(isOnline = false)
                        remoteMembersMap[id] = offlineMember
                        locationDao.upsertConnectedMember(
                            ConnectedMemberEntity(
                                userId = offlineMember.id,
                                name = offlineMember.name,
                                relationship = offlineMember.relationship,
                                circleCode = offlineMember.circleCode,
                                latitude = offlineMember.latitude,
                                longitude = offlineMember.longitude,
                                accuracy = offlineMember.accuracy,
                                speedKmh = offlineMember.speedKmh,
                                bearing = offlineMember.bearing,
                                batteryLevel = offlineMember.batteryLevel,
                                isCharging = offlineMember.isCharging,
                                activityType = offlineMember.activityType.name,
                                lastUpdated = offlineMember.lastUpdated,
                                isOnline = false,
                                receivedAt = offlineMember.receivedAt
                            )
                        )
                        changed = true
                    }
                }
                if (changed) {
                    rebuildMembersFlow()
                }

                // 2. Heartbeat publish current user presence & location if sharing & online
                val me = currentUserMember
                if (_isSharingEnabled.value && isOnline() && me != null) {
                    val published = realtimeSync.publishLocation(
                        userName = _userName.value,
                        latitude = me.latitude,
                        longitude = me.longitude,
                        accuracy = me.accuracy,
                        speedKmh = me.speedKmh,
                        bearing = me.bearing,
                        batteryLevel = me.batteryLevel,
                        isCharging = me.isCharging,
                        activityType = me.activityType,
                        timestamp = now
                    )
                    if (published) {
                        currentUserMember = me.copy(lastUpdated = now, isOnline = true)
                        rebuildMembersFlow()
                    }
                }
            }
        }
    }

    private fun registerNetworkObserver() {
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    _isNetworkOnline.value = true
                    repoScope.launch {
                        realtimeSync.ensureConnected()
                        delay(1500L)
                        syncPendingLocations()
                    }
                }

                override fun onLost(network: Network) {
                    val online = isOnline()
                    _isNetworkOnline.value = online
                    if (!online) {
                        currentUserMember?.let {
                            currentUserMember = it.copy(isOnline = false)
                            rebuildMembersFlow()
                        }
                    }
                }
            })
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun checkLocationReadiness(): Pair<Boolean, Boolean> {
        val fine = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val granted = fine || coarse
        _hasLocationPermission.value = granted

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val gpsEnabled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lm.isLocationEnabled
        } else {
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
        _isGpsEnabled.value = gpsEnabled
        return Pair(granted, gpsEnabled)
    }

    @SuppressLint("MissingPermission")
    fun refreshCurrentUserLocation(onLocationFound: ((Double, Double) -> Unit)? = null) {
        val (granted, _) = checkLocationReadiness()
        if (!granted) return

        try {
            val fusedClient = LocationServices.getFusedLocationProviderClient(context)
            val (batteryPct, isCharging) = readBatteryStatus()

            // 1. Immediate cached lastLocation
            fusedClient.lastLocation.addOnSuccessListener { loc ->
                if (loc != null) {
                    repoScope.launch {
                        recordUserLocation(
                            latitude = loc.latitude,
                            longitude = loc.longitude,
                            accuracy = loc.accuracy,
                            speed = loc.speed,
                            bearing = loc.bearing,
                            batteryLevel = batteryPct,
                            isCharging = isCharging,
                            activityType = currentUserMember?.activityType ?: ActivityType.STILL
                        )
                    }
                    onLocationFound?.invoke(loc.latitude, loc.longitude)
                } else {
                    // Fallback to Android LocationManager cache while fresh fix runs
                    tryLocationManagerFallback(batteryPct, isCharging, onLocationFound)
                }
            }

            // 2. Fresh high-accuracy real-time fix immediately
            val cts = CancellationTokenSource()
            fusedClient.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cts.token)
                .addOnSuccessListener { freshLoc ->
                    if (freshLoc != null) {
                        val (bat, chg) = readBatteryStatus()
                        repoScope.launch {
                            recordUserLocation(
                                latitude = freshLoc.latitude,
                                longitude = freshLoc.longitude,
                                accuracy = freshLoc.accuracy,
                                speed = freshLoc.speed,
                                bearing = freshLoc.bearing,
                                batteryLevel = bat,
                                isCharging = chg,
                                activityType = currentUserMember?.activityType ?: ActivityType.STILL
                            )
                        }
                        onLocationFound?.invoke(freshLoc.latitude, freshLoc.longitude)
                    }
                }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    @SuppressLint("MissingPermission")
    private fun tryLocationManagerFallback(
        batteryPct: Int,
        isCharging: Boolean,
        onLocationFound: ((Double, Double) -> Unit)?
    ) {
        try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val gps = runCatching { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) }.getOrNull()
            val net = runCatching { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull()
            val best: Location? = when {
                gps != null && net != null -> if (gps.time >= net.time) gps else net
                gps != null -> gps
                else -> net
            }
            if (best != null) {
                repoScope.launch {
                    recordUserLocation(
                        latitude = best.latitude,
                        longitude = best.longitude,
                        accuracy = best.accuracy,
                        speed = best.speed,
                        bearing = best.bearing,
                        batteryLevel = batteryPct,
                        isCharging = isCharging,
                        activityType = ActivityType.STILL
                    )
                }
                onLocationFound?.invoke(best.latitude, best.longitude)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun readBatteryStatus(): Pair<Int, Boolean> {
        return try {
            val batteryStatus = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val pct = if (level >= 0 && scale > 0) (level * 100) / scale else 100
            val status = batteryStatus?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            Pair(pct, charging)
        } catch (_: Exception) {
            Pair(100, false)
        }
    }

    fun isOnline(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val activeNetwork = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(activeNetwork) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    suspend fun recordUserLocation(
        latitude: Double,
        longitude: Double,
        accuracy: Float,
        speed: Float,
        bearing: Float,
        batteryLevel: Int,
        isCharging: Boolean,
        activityType: ActivityType
    ) = withContext(Dispatchers.IO) {
        val timestamp = System.currentTimeMillis()
        val online = isOnline()
        _isNetworkOnline.value = online

        val speedKmh = speed * 3.6f

        // Update in-memory user card immediately so UI shows real-time position
        currentUserMember = FamilyMember(
            id = "user_me",
            name = _userName.value,
            relationship = "Self",
            latitude = latitude,
            longitude = longitude,
            accuracy = accuracy,
            speedKmh = speedKmh,
            bearing = bearing,
            batteryLevel = batteryLevel,
            isCharging = isCharging,
            activityType = activityType,
            lastUpdated = timestamp,
            isOnline = online,
            isCurrentUser = true,
            circleCode = _myCircleCode.value,
            receivedAt = timestamp
        )
        rebuildMembersFlow()

        // Store in route history if moved or interval elapsed
        val lastHistory = locationDao.getLatestHistoryPoint("user_me")
        if (lastHistory == null ||
            (timestamp - lastHistory.timestamp) >= 15_000L ||
            distanceMeters(lastHistory.latitude, lastHistory.longitude, latitude, longitude) >= 15f
        ) {
            locationDao.insertHistoryPoint(
                MemberHistoryEntity(
                    memberId = "user_me",
                    latitude = latitude,
                    longitude = longitude,
                    accuracy = accuracy,
                    speed = speed,
                    bearing = bearing,
                    activityType = activityType.name,
                    timestamp = timestamp
                )
            )
        }

        val entity = OfflineLocationEntity(
            latitude = latitude,
            longitude = longitude,
            accuracy = accuracy,
            speed = speed,
            bearing = bearing,
            batteryLevel = batteryLevel,
            isCharging = isCharging,
            activityType = activityType.name,
            timestamp = timestamp,
            isSynced = false
        )
        val insertedId = locationDao.insert(entity)

        if (online && _isSharingEnabled.value) {
            val sent = realtimeSync.publishLocation(
                userName = _userName.value,
                latitude = latitude,
                longitude = longitude,
                accuracy = accuracy,
                speedKmh = speedKmh,
                bearing = bearing,
                batteryLevel = batteryLevel,
                isCharging = isCharging,
                activityType = activityType,
                timestamp = timestamp
            )
            if (sent) {
                locationDao.markAsSynced(listOf(insertedId))
            } else {
                scheduleOfflineSync()
            }
        } else if (!online) {
            scheduleOfflineSync()
        }
    }

    private fun rebuildMembersFlow() {
        val list = mutableListOf<FamilyMember>()
        currentUserMember?.let { list.add(it) }
        val sortedRemotes = remoteMembersMap.values.sortedWith(
            compareByDescending<FamilyMember> { it.isOnline }.thenBy { it.name.lowercase() }
        )
        list.addAll(sortedRemotes)
        _familyMembers.value = list
    }

    fun updateUserName(newName: String) {
        val clean = newName.trim().ifEmpty { "Me" }
        _userName.value = clean
        prefs.edit().putString("user_name", clean).apply()
        currentUserMember = currentUserMember?.copy(name = clean)
        rebuildMembersFlow()

        repoScope.launch {
            val me = currentUserMember
            if (me != null && _isSharingEnabled.value && isOnline()) {
                realtimeSync.publishLocation(
                    userName = clean,
                    latitude = me.latitude,
                    longitude = me.longitude,
                    accuracy = me.accuracy,
                    speedKmh = me.speedKmh,
                    bearing = me.bearing,
                    batteryLevel = me.batteryLevel,
                    isCharging = me.isCharging,
                    activityType = me.activityType,
                    timestamp = System.currentTimeMillis()
                )
            }
        }
    }

    fun setSharingEnabled(enabled: Boolean) {
        _isSharingEnabled.value = enabled
        prefs.edit().putBoolean("sharing_enabled", enabled).apply()
        repoScope.launch {
            if (enabled) {
                val me = currentUserMember
                if (me != null && isOnline()) {
                    realtimeSync.publishLocation(
                        userName = _userName.value,
                        latitude = me.latitude,
                        longitude = me.longitude,
                        accuracy = me.accuracy,
                        speedKmh = me.speedKmh,
                        bearing = me.bearing,
                        batteryLevel = me.batteryLevel,
                        isCharging = me.isCharging,
                        activityType = me.activityType,
                        timestamp = System.currentTimeMillis()
                    )
                }
            } else {
                realtimeSync.publishPresence(false)
            }
        }
    }

    fun joinCircle(rawInput: String): JoinCircleResult {
        val normalized = CircleCrypto.normalizeCode(rawInput) ?: return JoinCircleResult.InvalidCode
        val currentSet = _connectedCircles.value.toMutableSet()
        if (currentSet.contains(normalized)) {
            return JoinCircleResult.AlreadyJoined(normalized)
        }

        // If user has no remote members yet, switch primary circle directly to the scanned/entered code
        // so both users share the exact same circle QR & code.
        if (remoteMembersMap.isEmpty()) {
            val oldPrimary = _myCircleCode.value
            if (oldPrimary.isNotEmpty() && oldPrimary != normalized) {
                realtimeSync.clearRetainedForCircle(oldPrimary)
            }
            currentSet.clear()
            currentSet.add(normalized)
            _myCircleCode.value = normalized
            prefs.edit().putString("primary_circle_code", normalized).apply()
        } else {
            currentSet.add(normalized)
        }

        _connectedCircles.value = currentSet
        prefs.edit().putStringSet("connected_circles", currentSet).apply()
        realtimeSync.updateCircles(currentSet, _myCircleCode.value)
        return JoinCircleResult.Success(normalized)
    }

    fun generateNewPrimaryCircle() {
        val oldPrimary = _myCircleCode.value
        val newCode = CircleCrypto.generateCircleCode()
        val updatedSet = _connectedCircles.value.toMutableSet()

        if (oldPrimary.isNotEmpty()) {
            realtimeSync.publishPresence(false, setOf(oldPrimary))
            realtimeSync.clearRetainedForCircle(oldPrimary)
            updatedSet.remove(oldPrimary)
            repoScope.launch {
                locationDao.deleteMembersByCircle(oldPrimary)
                remoteMembersMap.entries.removeAll { it.value.circleCode == oldPrimary }
                rebuildMembersFlow()
            }
        }

        updatedSet.add(newCode)
        _myCircleCode.value = newCode
        _connectedCircles.value = updatedSet
        prefs.edit()
            .putString("primary_circle_code", newCode)
            .putStringSet("connected_circles", updatedSet)
            .apply()

        realtimeSync.updateCircles(updatedSet, newCode)
    }

    fun removeConnectedMember(memberId: String) {
        val removed = remoteMembersMap.remove(memberId)
        rebuildMembersFlow()
        repoScope.launch {
            locationDao.deleteConnectedMember(memberId)
            if (removed != null && removed.circleCode.isNotEmpty()) {
                val stillHasMembersInCircle = remoteMembersMap.values.any { it.circleCode == removed.circleCode }
                if (!stillHasMembersInCircle && removed.circleCode != _myCircleCode.value) {
                    val updatedSet = _connectedCircles.value.toMutableSet()
                    updatedSet.remove(removed.circleCode)
                    realtimeSync.publishPresence(false, setOf(removed.circleCode))
                    realtimeSync.clearRetainedForCircle(removed.circleCode)
                    _connectedCircles.value = updatedSet
                    prefs.edit().putStringSet("connected_circles", updatedSet).apply()
                    realtimeSync.updateCircles(updatedSet, _myCircleCode.value)
                }
            }
        }
    }

    fun clearAllConnectedMembers() {
        val oldCircles = _connectedCircles.value
        if (oldCircles.isNotEmpty()) {
            realtimeSync.publishPresence(false, oldCircles)
            oldCircles.forEach { realtimeSync.clearRetainedForCircle(it) }
        }
        remoteMembersMap.clear()
        rebuildMembersFlow()
        val freshCode = CircleCrypto.generateCircleCode()
        val newSet = setOf(freshCode)
        _myCircleCode.value = freshCode
        _connectedCircles.value = newSet
        prefs.edit()
            .putString("primary_circle_code", freshCode)
            .putStringSet("connected_circles", newSet)
            .apply()

        repoScope.launch {
            locationDao.deleteAllConnectedMembers()
        }
        realtimeSync.updateCircles(newSet, freshCode)
    }

    fun dismissIncomingSos() {
        _incomingSosAlert.value = null
    }

    fun sendSosViaRealtimeSync(latitude: Double, longitude: Double, batteryLevel: Int): Boolean {
        return realtimeSync.publishSosAlert(_userName.value, latitude, longitude, batteryLevel)
    }

    fun scheduleOfflineSync() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val syncWork = OneTimeWorkRequestBuilder<LocationSyncWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .build()

        workManager.enqueueUniqueWork(
            "SyncOfflineLocationQueue",
            ExistingWorkPolicy.KEEP,
            syncWork
        )
    }

    suspend fun syncPendingLocations(): Int = withContext(Dispatchers.IO) {
        if (!isOnline()) return@withContext 0

        val unsynced = locationDao.getUnsyncedLocations()
        if (unsynced.isEmpty()) return@withContext 0

        if (!realtimeSync.isConnected()) {
            realtimeSync.ensureConnected()
            repeat(8) {
                if (realtimeSync.isConnected()) return@repeat
                delay(500L)
            }
        }

        if (!realtimeSync.isConnected()) return@withContext 0

        val batchOk = realtimeSync.publishOfflineBatch(unsynced)
        val latest = unsynced.last()
        val latestOk = if (_isSharingEnabled.value) {
            realtimeSync.publishLocation(
                userName = _userName.value,
                latitude = latest.latitude,
                longitude = latest.longitude,
                accuracy = latest.accuracy,
                speedKmh = latest.speed * 3.6f,
                bearing = latest.bearing,
                batteryLevel = latest.batteryLevel,
                isCharging = latest.isCharging,
                activityType = runCatching { ActivityType.valueOf(latest.activityType) }
                    .getOrDefault(ActivityType.STILL),
                timestamp = latest.timestamp
            )
        } else {
            true
        }

        if (batchOk && latestOk) {
            locationDao.markAsSynced(unsynced.map { it.id })
            // Prune synced items older than 7 days
            locationDao.deleteOldSyncedLocations(System.currentTimeMillis() - 7L * 24 * 3600 * 1000)
            return@withContext unsynced.size
        }
        return@withContext 0
    }

    suspend fun getRouteHistoryForMember(
        memberId: String,
        startTime: Long,
        endTime: Long
    ): List<LocationPoint> = withContext(Dispatchers.IO) {
        val records = locationDao.getHistoryForMember(memberId, startTime, endTime)
        records.map { entity ->
            LocationPoint(
                latitude = entity.latitude,
                longitude = entity.longitude,
                accuracy = entity.accuracy,
                speed = entity.speed,
                bearing = entity.bearing,
                timestamp = entity.timestamp,
                activityType = runCatching { ActivityType.valueOf(entity.activityType) }
                    .getOrDefault(ActivityType.UNKNOWN)
            )
        }
    }

    private fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val results = FloatArray(1)
        Location.distanceBetween(lat1, lon1, lat2, lon2, results)
        return results[0]
    }
}
