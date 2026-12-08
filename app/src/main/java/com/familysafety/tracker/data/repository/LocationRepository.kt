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
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.familysafety.tracker.data.local.AppDatabase
import com.familysafety.tracker.data.local.ConnectedMemberEntity
import com.familysafety.tracker.data.local.MemberLogEntity
import com.familysafety.tracker.data.local.OfflineLocationEntity
import com.familysafety.tracker.data.model.ActivityType
import com.familysafety.tracker.data.model.FamilyMember
import com.familysafety.tracker.data.model.LocationLogEntry
import com.familysafety.tracker.sync.BackgroundCheckInService
import com.familysafety.tracker.sync.CheckInAlarmScheduler
import com.familysafety.tracker.sync.LocationSyncWorker
import com.familysafety.tracker.sync.PeriodicLocationWorker
import com.familysafety.tracker.sync.RealtimeSyncManager
import com.familysafety.tracker.sync.SyncConnectionState
import com.familysafety.tracker.util.CircleCrypto
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
    private val syncMutex = Mutex()

    val unsyncedCountFlow: Flow<Int> = locationDao.getUnsyncedCountFlow()

    private val _familyMembers = MutableStateFlow<List<FamilyMember>>(emptyList())
    val familyMembers: StateFlow<List<FamilyMember>> = _familyMembers.asStateFlow()

    private val _memberLogCounts = MutableStateFlow<Map<String, Int>>(emptyMap())
    val memberLogCounts: StateFlow<Map<String, Int>> = _memberLogCounts.asStateFlow()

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

    private val _isKeepAliveServiceEnabled = MutableStateFlow(true)
    val isKeepAliveServiceEnabled: StateFlow<Boolean> = _isKeepAliveServiceEnabled.asStateFlow()

    private val _isNetworkOnline = MutableStateFlow(false)
    val isNetworkOnline: StateFlow<Boolean> = _isNetworkOnline.asStateFlow()

    private val _hasLocationPermission = MutableStateFlow(false)
    val hasLocationPermission: StateFlow<Boolean> = _hasLocationPermission.asStateFlow()

    private val _hasBackgroundLocationPermission = MutableStateFlow(false)
    val hasBackgroundLocationPermission: StateFlow<Boolean> = _hasBackgroundLocationPermission.asStateFlow()

    private val _isGpsEnabled = MutableStateFlow(true)
    val isGpsEnabled: StateFlow<Boolean> = _isGpsEnabled.asStateFlow()

    private val _isSyncingNow = MutableStateFlow(false)
    val isSyncingNow: StateFlow<Boolean> = _isSyncingNow.asStateFlow()

    private val _lastSyncedTime = MutableStateFlow(0L)
    val lastSyncedTime: StateFlow<Long> = _lastSyncedTime.asStateFlow()

    private val _nextCheckInTime = MutableStateFlow(0L)
    val nextCheckInTime: StateFlow<Long> = _nextCheckInTime.asStateFlow()

    private val _canScheduleExactAlarms = MutableStateFlow(true)
    val canScheduleExactAlarms: StateFlow<Boolean> = _canScheduleExactAlarms.asStateFlow()

    private val presenceMap = ConcurrentHashMap<String, Boolean>()
    private val remoteMembersMap = ConcurrentHashMap<String, FamilyMember>()

    @Volatile
    private var currentUserMember: FamilyMember? = null

    @Volatile
    private var isForeground: Boolean = false

    @Volatile
    private var lastPublishedMillis: Long = 0L

    private var foregroundLoopJob: Job? = null

    private lateinit var realtimeSync: RealtimeSyncManager
    val syncConnectionState: StateFlow<SyncConnectionState>

    init {
        val currentAndroidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty()
        val boundAndroidId = prefs.getString("bound_android_id", null)
        val identityVersion = prefs.getInt("identity_version", 0)
        val needsFreshDeviceIdentity = identityVersion < 2 ||
            (currentAndroidId.isNotEmpty() && boundAndroidId != null && boundAndroidId != currentAndroidId)

        if (needsFreshDeviceIdentity) {
            val freshUserId = UUID.randomUUID().toString()
            val freshPrimary = CircleCrypto.generateCircleCode()
            prefs.edit()
                .putString("user_id", freshUserId)
                .putString("primary_circle_code", freshPrimary)
                .putStringSet("connected_circles", setOf(freshPrimary))
                .putString("bound_android_id", currentAndroidId)
                .putInt("identity_version", 2)
                .apply()
        } else if (boundAndroidId == null && currentAndroidId.isNotEmpty()) {
            prefs.edit().putString("bound_android_id", currentAndroidId).apply()
        }

        val storedId = prefs.getString("user_id", null)
        _userId = if (!storedId.isNullOrBlank()) {
            storedId
        } else {
            UUID.randomUUID().toString().also {
                prefs.edit().putString("user_id", it).apply()
            }
        }

        val defaultName = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Me"
        _userName.value = prefs.getString("user_name", defaultName) ?: defaultName
        _isSharingEnabled.value = prefs.getBoolean("sharing_enabled", true)
        _isKeepAliveServiceEnabled.value = prefs.getBoolean("keepalive_service_enabled", true)
        _lastSyncedTime.value = prefs.getLong("last_synced_time", 0L)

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
            onMemberLogsReceived = { memberId, memberName, circleCode, logs ->
                handleRemoteMemberLogs(memberId, memberName, circleCode, logs)
            },
            onConnectedReady = {
                repoScope.launch {
                    if (!isForeground) return@launch
                    val me = currentUserMember
                    if (_isSharingEnabled.value && me != null) {
                        val selfLogs = getSelf24hLogs()
                        val sent = realtimeSync.publishLocation(
                            userName = _userName.value,
                            latitude = me.latitude,
                            longitude = me.longitude,
                            accuracy = me.accuracy,
                            speedKmh = me.speedKmh,
                            bearing = me.bearing,
                            batteryLevel = me.batteryLevel,
                            isCharging = me.isCharging,
                            activityType = me.activityType,
                            timestamp = me.lastUpdated,
                            isOnlinePresence = true
                        )
                        if (selfLogs.isNotEmpty()) {
                            realtimeSync.publishLogBatch(_userName.value, selfLogs)
                        }
                        if (sent) {
                            markSyncedNow()
                        }
                    } else if (!_isSharingEnabled.value) {
                        realtimeSync.publishPresence(false)
                    }
                    syncPendingLocations()
                }
            }
        )
        syncConnectionState = realtimeSync.connectionState

        _isNetworkOnline.value = isOnline()
        checkLocationReadiness()
        registerNetworkObserver()

        realtimeSync.updateCircles(
            _connectedCircles.value,
            _myCircleCode.value,
            connectIfActive = false
        )

        repoScope.launch {
            if (needsFreshDeviceIdentity) {
                locationDao.deleteAllConnectedMembers()
                locationDao.deleteAllRemoteMemberLogs()
            }
            pruneOldData()
            loadCachedMembersFromDb()
            refreshLogCounts()
        }
    }

    fun schedulePeriodic15MinSync() {
        val periodicWork = PeriodicWorkRequestBuilder<PeriodicLocationWorker>(
            15, TimeUnit.MINUTES
        ).build()

        workManager.enqueueUniquePeriodicWork(
            "Periodic15MinLocationCheckIn",
            ExistingPeriodicWorkPolicy.KEEP,
            periodicWork
        )

        if (_isSharingEnabled.value) {
            CheckInAlarmScheduler.scheduleNext15MinAlarm(context, forceReschedule = false)
        } else {
            CheckInAlarmScheduler.cancelAlarm(context)
        }
        refreshScheduleStatus()
    }

    fun refreshScheduleStatus() {
        _canScheduleExactAlarms.value = CheckInAlarmScheduler.canScheduleExactAlarms(context)
        _nextCheckInTime.value = if (_isSharingEnabled.value) {
            CheckInAlarmScheduler.getNextAlarmTime(context)
        } else {
            0L
        }
    }

    fun onAppForegrounded() {
        isForeground = true
        checkLocationReadiness()
        refreshScheduleStatus()
        _isNetworkOnline.value = isOnline()
        refreshCurrentUserLocation()
        realtimeSync.updateCircles(
            _connectedCircles.value,
            _myCircleCode.value,
            connectIfActive = true
        )
        BackgroundCheckInService.startFromForeground(context)
        startForegroundLoop()
    }

    fun onAppBackgrounded() {
        isForeground = false
        foregroundLoopJob?.cancel()
        foregroundLoopJob = null
        currentUserMember = currentUserMember?.copy(isOnline = false)
        rebuildMembersFlow()
        repoScope.launch {
            realtimeSync.disconnectCleanly(publishOffline = true)
        }
    }

    private fun startForegroundLoop() {
        foregroundLoopJob?.cancel()
        foregroundLoopJob = repoScope.launch {
            while (isActive && isForeground) {
                delay(30_000L)
                if (!isActive || !isForeground) break

                checkRemoteMemberStaleness()
                val (granted, _) = checkLocationReadiness()
                if (granted) {
                    refreshCurrentUserLocation()
                }

                val now = System.currentTimeMillis()
                val me = currentUserMember
                if (_isSharingEnabled.value && isOnline() && me != null && (now - lastPublishedMillis) >= 28_000L) {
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
                        timestamp = now,
                        isOnlinePresence = true
                    )
                    if (published) {
                        currentUserMember = me.copy(lastUpdated = now, isOnline = true)
                        markSyncedNow(now)
                        rebuildMembersFlow()
                    }
                }
            }
        }
    }

    private suspend fun checkRemoteMemberStaleness() {
        val now = System.currentTimeMillis()
        var changed = false
        for ((id, member) in remoteMembersMap) {
            if (member.isOnline && (now - member.receivedAt) > 90_000L) {
                presenceMap[id] = false
                val offlineMember = member.copy(isOnline = false)
                remoteMembersMap[id] = offlineMember
                locationDao.upsertConnectedMember(offlineMember.toEntity())
                changed = true
            }
        }
        if (changed) {
            rebuildMembersFlow()
        }
    }

    private suspend fun loadCachedMembersFromDb() {
        val cached = locationDao.getAllConnectedMembers()
        for (entity in cached) {
            val activity = runCatching { ActivityType.valueOf(entity.activityType) }
                .getOrDefault(ActivityType.UNKNOWN)
            remoteMembersMap.putIfAbsent(
                entity.userId,
                FamilyMember(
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
                presenceMap[member.id] = member.isOnline
                member.isOnline
            }

            val existing = remoteMembersMap[member.id]
            val updatedMember = if (existing != null && existing.lastUpdated > member.lastUpdated) {
                existing.copy(isOnline = resolvedOnline, receivedAt = System.currentTimeMillis())
            } else {
                member.copy(isOnline = resolvedOnline, receivedAt = System.currentTimeMillis())
            }
            remoteMembersMap[member.id] = updatedMember
            locationDao.upsertConnectedMember(updatedMember.toEntity())

            // Save remote live/check-in point to 24h log if within last 24h
            val cutoff24h = System.currentTimeMillis() - LOG_RETENTION_MS
            if (member.lastUpdated >= cutoff24h) {
                locationDao.insertMemberLogs(
                    listOf(
                        MemberLogEntity(
                            memberId = member.id,
                            latitude = member.latitude,
                            longitude = member.longitude,
                            accuracy = member.accuracy,
                            batteryLevel = member.batteryLevel,
                            isCharging = member.isCharging,
                            activityType = member.activityType.name,
                            timestamp = member.lastUpdated
                        )
                    )
                )
                locationDao.deleteMemberLogsOlderThan(cutoff24h)
                refreshLogCounts()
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
                    circleCode = existing.circleCode.ifEmpty { circleCode },
                    receivedAt = if (isOnline) System.currentTimeMillis() else existing.receivedAt
                )
                remoteMembersMap[senderId] = updated
                locationDao.upsertConnectedMember(updated.toEntity())
                rebuildMembersFlow()
            }
        }
    }

    private fun handleRemoteMemberLogs(
        memberId: String,
        memberName: String,
        circleCode: String,
        logs: List<LocationLogEntry>
    ) {
        repoScope.launch {
            val now = System.currentTimeMillis()
            val cutoff24h = now - LOG_RETENTION_MS
            val validEntities = logs
                .filter { it.timestamp >= cutoff24h - CLOCK_SKEW_BUFFER_MS }
                .map { entry ->
                    MemberLogEntity(
                        memberId = memberId,
                        latitude = entry.latitude,
                        longitude = entry.longitude,
                        accuracy = entry.accuracy,
                        batteryLevel = entry.batteryLevel,
                        isCharging = entry.isCharging,
                        activityType = entry.activityType.name,
                        timestamp = entry.timestamp
                    )
                }

            if (validEntities.isNotEmpty()) {
                locationDao.insertMemberLogs(validEntities)
                locationDao.deleteMemberLogsOlderThan(cutoff24h)

                val newest = validEntities.maxByOrNull { it.timestamp }
                val existing = remoteMembersMap[memberId]
                if (newest != null && (existing == null || newest.timestamp > existing.lastUpdated)) {
                    val updated = FamilyMember(
                        id = memberId,
                        name = existing?.name ?: memberName,
                        relationship = existing?.relationship ?: "Connected",
                        latitude = newest.latitude,
                        longitude = newest.longitude,
                        accuracy = newest.accuracy,
                        speedKmh = existing?.speedKmh ?: 0f,
                        bearing = existing?.bearing ?: 0f,
                        batteryLevel = newest.batteryLevel,
                        isCharging = newest.isCharging,
                        activityType = runCatching { ActivityType.valueOf(newest.activityType) }
                            .getOrDefault(ActivityType.STILL),
                        lastUpdated = newest.timestamp,
                        isOnline = existing?.isOnline ?: false,
                        isCurrentUser = false,
                        circleCode = existing?.circleCode?.ifEmpty { circleCode } ?: circleCode,
                        receivedAt = now
                    )
                    remoteMembersMap[memberId] = updated
                    locationDao.upsertConnectedMember(updated.toEntity())
                    rebuildMembersFlow()
                }
                refreshLogCounts()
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
                        if (isForeground) {
                            realtimeSync.ensureConnected()
                            delay(1_200L)
                            syncPendingLocations()
                        } else if (_isSharingEnabled.value && locationDao.getUnsyncedLocations().isNotEmpty()) {
                            syncPendingLocations()
                        }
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

        val bgGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            granted && ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            granted
        }
        _hasBackgroundLocationPermission.value = bgGranted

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

            fusedClient.lastLocation.addOnSuccessListener { loc ->
                if (loc != null) {
                    repoScope.launch {
                        recordLocation(loc, batteryPct, isCharging, publishNow = isForeground, forceLog = false)
                    }
                    onLocationFound?.invoke(loc.latitude, loc.longitude)
                } else {
                    tryLocationManagerFallback(batteryPct, isCharging, onLocationFound)
                }
            }

            val cts = CancellationTokenSource()
            fusedClient.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cts.token)
                .addOnSuccessListener { freshLoc ->
                    if (freshLoc != null) {
                        val (bat, chg) = readBatteryStatus()
                        repoScope.launch {
                            recordLocation(freshLoc, bat, chg, publishNow = isForeground, forceLog = false)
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
        val best = getLocationManagerFallback() ?: return
        repoScope.launch {
            recordLocation(best, batteryPct, isCharging, publishNow = isForeground, forceLog = false)
        }
        onLocationFound?.invoke(best.latitude, best.longitude)
    }

    @SuppressLint("MissingPermission")
    private fun getLocationManagerFallback(): Location? {
        return try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val candidates = listOfNotNull(
                runCatching { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) }.getOrNull(),
                runCatching { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull(),
                runCatching { lm.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER) }.getOrNull()
            )
            candidates.maxByOrNull { it.time }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun fetchCurrentLocationWithPriority(
        fusedClient: FusedLocationProviderClient,
        priority: Int,
        timeoutMs: Long
    ): Location? {
        return withTimeoutOrNull(timeoutMs) {
            val cts = CancellationTokenSource()
            try {
                fusedClient.getCurrentLocation(priority, cts.token).await()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                null
            } finally {
                cts.cancel()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun fetchBestLocationBlocking(gpsTimeoutMs: Long = 8_000L): Location? {
        val fusedClient = LocationServices.getFusedLocationProviderClient(context)

        // Stage 1: High-accuracy GPS/Wi-Fi fix
        val highAcc = fetchCurrentLocationWithPriority(
            fusedClient,
            Priority.PRIORITY_HIGH_ACCURACY,
            timeoutMs = (gpsTimeoutMs / 2L).coerceAtLeast(3_500L)
        )
        if (highAcc != null) return highAcc

        // Stage 2: Fast indoor Wi-Fi / Cell tower fix
        val balanced = fetchCurrentLocationWithPriority(
            fusedClient,
            Priority.PRIORITY_BALANCED_POWER_ACCURACY,
            timeoutMs = (gpsTimeoutMs / 2L).coerceAtLeast(2_500L)
        )
        if (balanced != null) return balanced

        // Stage 3: Cached lastLocation / LocationManager fallback
        val last = withTimeoutOrNull(2_000L) {
            runCatching { fusedClient.lastLocation.await() }.getOrNull()
        }
        return last ?: getLocationManagerFallback()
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

    private suspend fun recordLocation(
        location: Location,
        batteryLevel: Int,
        isCharging: Boolean,
        publishNow: Boolean,
        forceLog: Boolean
    ): Pair<FamilyMember, Long?> = withContext(Dispatchers.IO) {
        val timestamp = System.currentTimeMillis()
        val online = isOnline()
        _isNetworkOnline.value = online

        val rawSpeed = if (location.hasSpeed()) location.speed.coerceAtLeast(0f) else 0f
        val speedKmh = rawSpeed * 3.6f
        val activityType = ActivityType.fromSpeedKmh(speedKmh)
        val bearing = if (location.hasBearing()) location.bearing else 0f

        val me = FamilyMember(
            id = "user_me",
            name = _userName.value,
            relationship = "Self",
            latitude = location.latitude,
            longitude = location.longitude,
            accuracy = location.accuracy,
            speedKmh = speedKmh,
            bearing = bearing,
            batteryLevel = batteryLevel,
            isCharging = isCharging,
            activityType = activityType,
            lastUpdated = timestamp,
            isOnline = online && isForeground && _isSharingEnabled.value,
            isCurrentUser = true,
            circleCode = _myCircleCode.value,
            receivedAt = timestamp
        )
        currentUserMember = me
        rebuildMembersFlow()

        if (!_isSharingEnabled.value) {
            return@withContext Pair(me, null)
        }

        // Persist to 24-hour local log if forced (periodic/offline/sync) OR spaced >= 2m OR moved >= 30m
        val latestLog = locationDao.getLatestMemberLog("user_me")
        val shouldInsertLog = forceLog || !online || latestLog == null ||
            (timestamp - latestLog.timestamp) >= 120_000L ||
            distanceMeters(latestLog.latitude, latestLog.longitude, location.latitude, location.longitude) >= 30f

        if (shouldInsertLog) {
            locationDao.insertMemberLogs(
                listOf(
                    MemberLogEntity(
                        memberId = "user_me",
                        latitude = location.latitude,
                        longitude = location.longitude,
                        accuracy = location.accuracy,
                        batteryLevel = batteryLevel,
                        isCharging = isCharging,
                        activityType = activityType.name,
                        timestamp = timestamp
                    )
                )
            )
            pruneOldData(timestamp)
            refreshLogCounts()
        }

        var insertedQueueId: Long? = null
        if (!online || forceLog || !publishNow) {
            val entity = OfflineLocationEntity(
                latitude = location.latitude,
                longitude = location.longitude,
                accuracy = location.accuracy,
                speed = rawSpeed,
                bearing = bearing,
                batteryLevel = batteryLevel,
                isCharging = isCharging,
                activityType = activityType.name,
                timestamp = timestamp,
                isSynced = false
            )
            insertedQueueId = locationDao.insert(entity)
        }

        if (publishNow && online) {
            val sent = realtimeSync.publishLocation(
                userName = _userName.value,
                latitude = me.latitude,
                longitude = me.longitude,
                accuracy = me.accuracy,
                speedKmh = me.speedKmh,
                bearing = me.bearing,
                batteryLevel = me.batteryLevel,
                isCharging = me.isCharging,
                activityType = me.activityType,
                timestamp = timestamp,
                isOnlinePresence = isForeground
            )
            if (sent) {
                if (insertedQueueId != null) {
                    locationDao.markAsSynced(listOf(insertedQueueId))
                }
                markSyncedNow(timestamp)
            } else {
                scheduleOfflineSync()
            }
        } else if (!online) {
            scheduleOfflineSync()
        }

        Pair(me, insertedQueueId)
    }

    suspend fun sendLocationNow(): Boolean = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            val (granted, _) = checkLocationReadiness()
            if (!granted) return@withContext false

            _isSyncingNow.value = true
            try {
                val online = isOnline()
                _isNetworkOnline.value = online

                val (loc, preConnected) = coroutineScope {
                    val locDeferred = async { fetchBestLocationBlocking(8_000L) }
                    val mqttDeferred = async {
                        if (online) realtimeSync.ensureConnectedBlocking() else false
                    }
                    Pair(locDeferred.await(), mqttDeferred.await())
                }

                if (loc == null) return@withContext false
                val (batteryPct, isCharging) = readBatteryStatus()
                val (me, _) = recordLocation(loc, batteryPct, isCharging, publishNow = false, forceLog = true)

                if (!online) {
                    if (_isSharingEnabled.value) {
                        scheduleOfflineSync()
                    }
                    return@withContext false
                }

                val selfLogs = getSelf24hLogs()
                val presenceOnline = isForeground && _isSharingEnabled.value
                val published = if (preConnected || realtimeSync.isConnected()) {
                    realtimeSync.connectAndPublishBlocking(
                        userName = _userName.value,
                        member = me,
                        isOnlinePresence = presenceOnline,
                        recentLogs = selfLogs
                    )
                } else {
                    realtimeSync.connectAndPublishBlocking(
                        userName = _userName.value,
                        member = me,
                        isOnlinePresence = presenceOnline,
                        recentLogs = selfLogs
                    )
                }

                if (published) {
                    markAllUnsyncedAsSynced()
                    markSyncedNow()
                    prefs.edit().putLong("last_checkin_success_at", System.currentTimeMillis()).apply()
                } else if (_isSharingEnabled.value) {
                    scheduleOfflineSync()
                }

                if (!isForeground) {
                    realtimeSync.disconnectCleanly(publishOffline = false)
                }

                published
            } finally {
                _isSyncingNow.value = false
                BackgroundCheckInService.refreshNotificationIfRunning(context)
            }
        }
    }

    suspend fun performPeriodicCheckIn(isAlarmTriggered: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            val (granted, _) = checkLocationReadiness()
            if (!granted || !_isSharingEnabled.value) return@withContext false

            val now = System.currentTimeMillis()
            val lastSuccess = prefs.getLong("last_checkin_success_at", 0L)
            // Deduplicate only if a previous check-in ACTUALLY SUCCEEDED recently
            if (!isAlarmTriggered && (now - lastSuccess) < 8L * 60L * 1000L) {
                if (locationDao.getUnsyncedLocations().isEmpty()) {
                    return@withContext true
                }
            }

            val online = isOnline()
            _isNetworkOnline.value = online

            // Run GPS fix and MQTT connection IN PARALLEL so check-in completes in 2-5 seconds
            val (loc, _) = coroutineScope {
                val locDeferred = async {
                    fetchBestLocationBlocking(
                        gpsTimeoutMs = if (isAlarmTriggered) 7_000L else 9_000L
                    )
                }
                val mqttDeferred = async {
                    if (online) realtimeSync.ensureConnectedBlocking() else false
                }
                Pair(locDeferred.await(), mqttDeferred.await())
            }

            if (loc == null) {
                if (online) {
                    return@withContext syncPendingLocationsInternal() > 0
                }
                return@withContext false
            }

            val (batteryPct, isCharging) = readBatteryStatus()
            val (me, _) = recordLocation(loc, batteryPct, isCharging, publishNow = false, forceLog = true)

            if (!online) {
                scheduleOfflineSync()
                return@withContext false
            }

            _isSyncingNow.value = true
            try {
                val selfLogs = getSelf24hLogs()
                val presenceOnline = isForeground
                val published = realtimeSync.connectAndPublishBlocking(
                    userName = _userName.value,
                    member = me,
                    isOnlinePresence = presenceOnline,
                    recentLogs = selfLogs
                )

                if (published) {
                    markAllUnsyncedAsSynced()
                    markSyncedNow()
                    prefs.edit().putLong("last_checkin_success_at", System.currentTimeMillis()).apply()
                } else {
                    scheduleOfflineSync()
                }

                if (!isForeground) {
                    realtimeSync.disconnectCleanly(publishOffline = false)
                }

                published
            } finally {
                _isSyncingNow.value = false
                BackgroundCheckInService.refreshNotificationIfRunning(context)
            }
        }
    }

    private suspend fun markAllUnsyncedAsSynced() {
        val unsynced = locationDao.getUnsyncedLocations()
        if (unsynced.isNotEmpty()) {
            locationDao.markAsSynced(unsynced.map { it.id })
        }
        pruneOldData()
    }

    private suspend fun pruneOldData(now: Long = System.currentTimeMillis()) {
        val cutoff24h = now - LOG_RETENTION_MS
        locationDao.deleteOldSyncedLocations(cutoff24h)
        // Keep unsynced logs up to 48 hours if completely disconnected
        locationDao.deleteOfflinePointsOlderThan(now - (48L * 60L * 60L * 1000L))
        locationDao.deleteMemberLogsOlderThan(cutoff24h)
    }

    private suspend fun getSelf24hLogs(): List<LocationLogEntry> {
        val cutoff24h = System.currentTimeMillis() - LOG_RETENTION_MS
        val storedLogs = locationDao.getMemberLogsSince("user_me", cutoff24h)
        val unsynced = locationDao.getUnsyncedLocationsSince(cutoff24h)

        val merged = LinkedHashMap<Long, LocationLogEntry>()
        for (entity in storedLogs) {
            merged[entity.timestamp] = LocationLogEntry(
                latitude = entity.latitude,
                longitude = entity.longitude,
                accuracy = entity.accuracy,
                batteryLevel = entity.batteryLevel,
                isCharging = entity.isCharging,
                activityType = runCatching { ActivityType.valueOf(entity.activityType) }
                    .getOrDefault(ActivityType.STILL),
                timestamp = entity.timestamp
            )
        }
        for (entity in unsynced) {
            merged.putIfAbsent(
                entity.timestamp,
                LocationLogEntry(
                    latitude = entity.latitude,
                    longitude = entity.longitude,
                    accuracy = entity.accuracy,
                    batteryLevel = entity.batteryLevel,
                    isCharging = entity.isCharging,
                    activityType = runCatching { ActivityType.valueOf(entity.activityType) }
                        .getOrDefault(ActivityType.STILL),
                    timestamp = entity.timestamp
                )
            )
        }
        return merged.values.sortedBy { it.timestamp }.takeLast(120)
    }

    suspend fun getLogsForMember24h(memberId: String): List<LocationLogEntry> = withContext(Dispatchers.IO) {
        val cutoff24h = System.currentTimeMillis() - LOG_RETENTION_MS
        locationDao.getMemberLogsSince(memberId, cutoff24h).map { entity ->
            LocationLogEntry(
                latitude = entity.latitude,
                longitude = entity.longitude,
                accuracy = entity.accuracy,
                batteryLevel = entity.batteryLevel,
                isCharging = entity.isCharging,
                activityType = runCatching { ActivityType.valueOf(entity.activityType) }
                    .getOrDefault(ActivityType.STILL),
                timestamp = entity.timestamp
            )
        }
    }

    private suspend fun refreshLogCounts() {
        val cutoff24h = System.currentTimeMillis() - LOG_RETENTION_MS
        val counts = locationDao.getLogCountsSince(cutoff24h)
        _memberLogCounts.value = counts.associate { it.memberId to it.logCount }
    }

    private fun markSyncedNow(timestamp: Long = System.currentTimeMillis()) {
        lastPublishedMillis = timestamp
        _lastSyncedTime.value = timestamp
        prefs.edit().putLong("last_synced_time", timestamp).apply()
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
            if (me != null && isForeground && _isSharingEnabled.value && isOnline()) {
                val sent = realtimeSync.publishLocation(
                    userName = clean,
                    latitude = me.latitude,
                    longitude = me.longitude,
                    accuracy = me.accuracy,
                    speedKmh = me.speedKmh,
                    bearing = me.bearing,
                    batteryLevel = me.batteryLevel,
                    isCharging = me.isCharging,
                    activityType = me.activityType,
                    timestamp = System.currentTimeMillis(),
                    isOnlinePresence = true
                )
                if (sent) {
                    markSyncedNow()
                }
            }
        }
    }

    fun setSharingEnabled(enabled: Boolean) {
        _isSharingEnabled.value = enabled
        prefs.edit().putBoolean("sharing_enabled", enabled).apply()
        if (enabled) {
            CheckInAlarmScheduler.scheduleNext15MinAlarm(context, forceReschedule = true)
            BackgroundCheckInService.startFromForeground(context)
        } else {
            CheckInAlarmScheduler.cancelAlarm(context)
            BackgroundCheckInService.stop(context)
        }
        refreshScheduleStatus()
        repoScope.launch {
            if (enabled) {
                val me = currentUserMember
                if (me != null && isForeground && isOnline()) {
                    val sent = realtimeSync.publishLocation(
                        userName = _userName.value,
                        latitude = me.latitude,
                        longitude = me.longitude,
                        accuracy = me.accuracy,
                        speedKmh = me.speedKmh,
                        bearing = me.bearing,
                        batteryLevel = me.batteryLevel,
                        isCharging = me.isCharging,
                        activityType = me.activityType,
                        timestamp = System.currentTimeMillis(),
                        isOnlinePresence = true
                    )
                    if (sent) {
                        currentUserMember = me.copy(isOnline = true)
                        markSyncedNow()
                        rebuildMembersFlow()
                    }
                } else {
                    refreshCurrentUserLocation()
                }
            } else {
                currentUserMember = currentUserMember?.copy(isOnline = false)
                rebuildMembersFlow()
                realtimeSync.publishPresence(false)
            }
        }
    }

    fun setKeepAliveServiceEnabled(enabled: Boolean) {
        _isKeepAliveServiceEnabled.value = enabled
        prefs.edit().putBoolean("keepalive_service_enabled", enabled).apply()
        if (enabled && _isSharingEnabled.value) {
            BackgroundCheckInService.startFromForeground(context)
        } else {
            BackgroundCheckInService.stop(context)
        }
    }

    fun joinCircle(rawInput: String): JoinCircleResult {
        val normalized = CircleCrypto.normalizeCode(rawInput) ?: return JoinCircleResult.InvalidCode
        val currentSet = _connectedCircles.value.toMutableSet()
        if (currentSet.contains(normalized)) {
            return JoinCircleResult.AlreadyJoined(normalized)
        }

        var oldPrimaryToClear: String? = null
        if (remoteMembersMap.isEmpty()) {
            val oldPrimary = _myCircleCode.value
            if (oldPrimary.isNotEmpty() && oldPrimary != normalized) {
                oldPrimaryToClear = oldPrimary
            }
            currentSet.clear()
            currentSet.add(normalized)
            _myCircleCode.value = normalized
            currentUserMember = currentUserMember?.copy(circleCode = normalized)
            rebuildMembersFlow()
            prefs.edit().putString("primary_circle_code", normalized).apply()
        } else {
            currentSet.add(normalized)
        }

        _connectedCircles.value = currentSet
        prefs.edit().putStringSet("connected_circles", currentSet).apply()
        repoScope.launch {
            if (oldPrimaryToClear != null) {
                realtimeSync.publishPresence(false, setOf(oldPrimaryToClear))
                realtimeSync.clearRetainedForCircle(oldPrimaryToClear)
            }
            realtimeSync.updateCircles(currentSet, _myCircleCode.value, connectIfActive = isForeground)
        }
        return JoinCircleResult.Success(normalized)
    }

    fun generateNewPrimaryCircle() {
        val oldPrimary = _myCircleCode.value
        val newCode = CircleCrypto.generateCircleCode()
        val updatedSet = _connectedCircles.value.toMutableSet()

        if (oldPrimary.isNotEmpty()) {
            updatedSet.remove(oldPrimary)
        }

        updatedSet.add(newCode)
        _myCircleCode.value = newCode
        _connectedCircles.value = updatedSet
        currentUserMember = currentUserMember?.copy(circleCode = newCode)
        prefs.edit()
            .putString("primary_circle_code", newCode)
            .putStringSet("connected_circles", updatedSet)
            .apply()

        repoScope.launch {
            if (oldPrimary.isNotEmpty()) {
                realtimeSync.publishPresence(false, setOf(oldPrimary))
                realtimeSync.clearRetainedForCircle(oldPrimary)
                locationDao.deleteMembersByCircle(oldPrimary)
                val removedIds = remoteMembersMap.values.filter { it.circleCode == oldPrimary }.map { it.id }
                removedIds.forEach { locationDao.deleteLogsForMember(it) }
                remoteMembersMap.entries.removeAll { it.value.circleCode == oldPrimary }
                refreshLogCounts()
                rebuildMembersFlow()
            }
            realtimeSync.updateCircles(updatedSet, newCode, connectIfActive = isForeground)
        }
    }

    fun removeConnectedMember(memberId: String) {
        val removed = remoteMembersMap.remove(memberId)
        rebuildMembersFlow()
        repoScope.launch {
            locationDao.deleteConnectedMember(memberId)
            locationDao.deleteLogsForMember(memberId)
            refreshLogCounts()
            if (removed != null && removed.circleCode.isNotEmpty()) {
                val stillHasMembersInCircle = remoteMembersMap.values.any { it.circleCode == removed.circleCode }
                if (!stillHasMembersInCircle && removed.circleCode != _myCircleCode.value) {
                    val updatedSet = _connectedCircles.value.toMutableSet()
                    updatedSet.remove(removed.circleCode)
                    realtimeSync.publishPresence(false, setOf(removed.circleCode))
                    realtimeSync.clearRetainedForCircle(removed.circleCode)
                    _connectedCircles.value = updatedSet
                    prefs.edit().putStringSet("connected_circles", updatedSet).apply()
                    realtimeSync.updateCircles(updatedSet, _myCircleCode.value, connectIfActive = isForeground)
                }
            }
        }
    }

    fun clearAllConnectedMembers() {
        val oldCircles = _connectedCircles.value
        remoteMembersMap.clear()
        val freshCode = CircleCrypto.generateCircleCode()
        val newSet = setOf(freshCode)
        _myCircleCode.value = freshCode
        _connectedCircles.value = newSet
        currentUserMember = currentUserMember?.copy(circleCode = freshCode)
        rebuildMembersFlow()
        prefs.edit()
            .putString("primary_circle_code", freshCode)
            .putStringSet("connected_circles", newSet)
            .apply()

        repoScope.launch {
            if (oldCircles.isNotEmpty()) {
                realtimeSync.publishPresence(false, oldCircles)
                oldCircles.forEach { realtimeSync.clearRetainedForCircle(it) }
            }
            locationDao.deleteAllConnectedMembers()
            locationDao.deleteAllRemoteMemberLogs()
            refreshLogCounts()
            realtimeSync.updateCircles(newSet, freshCode, connectIfActive = isForeground)
        }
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
        syncMutex.withLock {
            syncPendingLocationsInternal()
        }
    }

    private suspend fun syncPendingLocationsInternal(): Int {
        if (!isOnline()) return 0

        val unsynced = locationDao.getUnsyncedLocations()
        if (unsynced.isEmpty()) return 0
        if (!_isSharingEnabled.value) return 0

        _isSyncingNow.value = true
        try {
            val latest = unsynced.last()
            val latestMember = FamilyMember(
                id = "user_me",
                name = _userName.value,
                relationship = "Self",
                latitude = latest.latitude,
                longitude = latest.longitude,
                accuracy = latest.accuracy,
                speedKmh = latest.speed * 3.6f,
                bearing = latest.bearing,
                batteryLevel = latest.batteryLevel,
                isCharging = latest.isCharging,
                activityType = runCatching { ActivityType.valueOf(latest.activityType) }
                    .getOrDefault(ActivityType.UNKNOWN),
                lastUpdated = latest.timestamp,
                isOnline = isForeground,
                isCurrentUser = true,
                circleCode = _myCircleCode.value,
                receivedAt = System.currentTimeMillis()
            )

            // Ensure all unsynced offline entries from last 24h are stored in self logs & shared
            val cutoff24h = System.currentTimeMillis() - LOG_RETENTION_MS
            val offlineLogEntities = unsynced
                .filter { it.timestamp >= cutoff24h }
                .map {
                    MemberLogEntity(
                        memberId = "user_me",
                        latitude = it.latitude,
                        longitude = it.longitude,
                        accuracy = it.accuracy,
                        batteryLevel = it.batteryLevel,
                        isCharging = it.isCharging,
                        activityType = it.activityType,
                        timestamp = it.timestamp
                    )
                }
            if (offlineLogEntities.isNotEmpty()) {
                locationDao.insertMemberLogs(offlineLogEntities)
                refreshLogCounts()
            }

            val selfLogs24h = getSelf24hLogs()
            val published = realtimeSync.connectAndPublishBlocking(
                userName = _userName.value,
                member = latestMember,
                isOnlinePresence = isForeground,
                recentLogs = selfLogs24h
            )

            if (!isForeground) {
                realtimeSync.disconnectCleanly(publishOffline = false)
            }

            if (published) {
                locationDao.markAsSynced(unsynced.map { it.id })
                pruneOldData()
                markSyncedNow()
                prefs.edit().putLong("last_checkin_success_at", System.currentTimeMillis()).apply()
                return unsynced.size
            }
            return 0
        } finally {
            _isSyncingNow.value = false
            BackgroundCheckInService.refreshNotificationIfRunning(context)
        }
    }

    private fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val results = FloatArray(1)
        Location.distanceBetween(lat1, lon1, lat2, lon2, results)
        return results[0]
    }

    private fun FamilyMember.toEntity(): ConnectedMemberEntity {
        return ConnectedMemberEntity(
            userId = id,
            name = name,
            relationship = relationship,
            circleCode = circleCode,
            latitude = latitude,
            longitude = longitude,
            accuracy = accuracy,
            speedKmh = speedKmh,
            bearing = bearing,
            batteryLevel = batteryLevel,
            isCharging = isCharging,
            activityType = activityType.name,
            lastUpdated = lastUpdated,
            isOnline = isOnline,
            receivedAt = receivedAt
        )
    }

    companion object {
        const val LOG_RETENTION_MS = 24L * 60L * 60L * 1000L
        private const val CLOCK_SKEW_BUFFER_MS = 60L * 60L * 1000L
    }
}
