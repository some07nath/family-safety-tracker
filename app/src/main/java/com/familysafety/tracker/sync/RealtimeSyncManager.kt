package com.familysafety.tracker.sync

import com.familysafety.tracker.data.model.ActivityType
import com.familysafety.tracker.data.model.FamilyMember
import com.familysafety.tracker.data.model.LocationLogEntry
import com.familysafety.tracker.util.CircleCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets

enum class SyncConnectionState {
    OFFLINE,
    CONNECTING,
    CONNECTED
}

class RealtimeSyncManager(
    private val userId: String,
    private val onMemberLocationReceived: (member: FamilyMember, isRetained: Boolean) -> Unit,
    private val onMemberPresenceReceived: (userId: String, circleCode: String, isOnline: Boolean, timestamp: Long) -> Unit,
    private val onMemberLogsReceived: (memberId: String, memberName: String, circleCode: String, logs: List<LocationLogEntry>) -> Unit,
    private val onConnectedReady: () -> Unit
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectionMutex = Mutex()

    private val _connectionState = MutableStateFlow(SyncConnectionState.OFFLINE)
    val connectionState = _connectionState.asStateFlow()

    @Volatile
    private var mqttClient: MqttClient? = null

    @Volatile
    private var activeCircles: Set<String> = emptySet()

    @Volatile
    private var primaryCircle: String? = null

    @Volatile
    private var topicHashToCircle: Map<String, String> = emptyMap()

    @Volatile
    private var shouldMaintainConnection: Boolean = false

    private var reconnectJob: Job? = null

    private val brokerEndpoints = listOf(
        "ssl://broker.emqx.io:8883",
        "wss://broker.emqx.io:8084/mqtt",
        "ssl://broker.hivemq.com:8883"
    )

    fun isConnected(): Boolean = mqttClient?.isConnected == true

    fun updateCircles(
        circles: Set<String>,
        primary: String?,
        connectIfActive: Boolean = shouldMaintainConnection
    ) {
        val changed = circles != activeCircles || primary != primaryCircle
        activeCircles = circles
        primaryCircle = primary ?: circles.firstOrNull()
        topicHashToCircle = circles.associateBy { CircleCrypto.topicHash(it) }

        if (circles.isEmpty()) {
            scope.launch { disconnectCleanly(publishOffline = false) }
            return
        }

        if (!connectIfActive) {
            return
        }

        shouldMaintainConnection = true
        if (changed) {
            scope.launch {
                if (isConnected()) {
                    disconnectLockedOnly()
                }
                connectInternal(notifyOnReady = true, allowAutoReconnect = true)
            }
        } else if (!isConnected()) {
            ensureConnected()
        }
    }

    fun ensureConnected() {
        if (activeCircles.isEmpty()) return
        shouldMaintainConnection = true
        if (isConnected()) return
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            connectInternal(notifyOnReady = true, allowAutoReconnect = true)
        }
    }

    suspend fun ensureConnectedBlocking(): Boolean = withContext(Dispatchers.IO) {
        if (activeCircles.isEmpty()) return@withContext false
        if (isConnected()) return@withContext true
        connectInternal(
            notifyOnReady = false,
            allowAutoReconnect = shouldMaintainConnection
        )
    }

    suspend fun connectAndPublishBlocking(
        userName: String,
        member: FamilyMember,
        isOnlinePresence: Boolean,
        recentLogs: List<LocationLogEntry> = emptyList()
    ): Boolean = withContext(Dispatchers.IO) {
        if (activeCircles.isEmpty()) return@withContext false

        if (!isConnected()) {
            val connected = connectInternal(
                notifyOnReady = false,
                allowAutoReconnect = shouldMaintainConnection
            )
            if (!connected) return@withContext false
        }

        val locPublished = publishLocation(
            userName = userName,
            latitude = member.latitude,
            longitude = member.longitude,
            accuracy = member.accuracy,
            speedKmh = member.speedKmh,
            bearing = member.bearing,
            batteryLevel = member.batteryLevel,
            isCharging = member.isCharging,
            activityType = member.activityType,
            timestamp = member.lastUpdated,
            isOnlinePresence = isOnlinePresence
        )

        val logsPublished = if (recentLogs.isNotEmpty()) {
            publishLogBatch(userName, recentLogs)
        } else {
            true
        }

        locPublished && logsPublished
    }

    suspend fun disconnectCleanly(publishOffline: Boolean = true) = withContext(Dispatchers.IO) {
        shouldMaintainConnection = false
        reconnectJob?.cancel()
        reconnectJob = null

        connectionMutex.withLock {
            try {
                val client = mqttClient
                if (client != null) {
                    if (publishOffline && client.isConnected && activeCircles.isNotEmpty()) {
                        publishPresenceWithClient(client, isOnline = false, targetCircles = activeCircles)
                    }
                    if (client.isConnected) {
                        runCatching { client.disconnect(1_500L) }
                    }
                    runCatching { client.close() }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                mqttClient = null
                _connectionState.value = SyncConnectionState.OFFLINE
            }
        }
    }

    private suspend fun disconnectLockedOnly() = connectionMutex.withLock {
        try {
            mqttClient?.let { client ->
                if (client.isConnected) {
                    runCatching { client.disconnect(1_500L) }
                }
                runCatching { client.close() }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            mqttClient = null
            _connectionState.value = SyncConnectionState.OFFLINE
        }
    }

    private suspend fun connectInternal(
        notifyOnReady: Boolean,
        allowAutoReconnect: Boolean
    ): Boolean = connectionMutex.withLock {
        if (activeCircles.isEmpty()) {
            _connectionState.value = SyncConnectionState.OFFLINE
            return false
        }
        if (mqttClient?.isConnected == true) {
            _connectionState.value = SyncConnectionState.CONNECTED
            return true
        }
        if (allowAutoReconnect && !shouldMaintainConnection) {
            _connectionState.value = SyncConnectionState.OFFLINE
            return false
        }

        _connectionState.value = SyncConnectionState.CONNECTING
        val clientId = "fs_${userId.replace("-", "").take(18)}"

        for (endpoint in brokerEndpoints) {
            if (allowAutoReconnect && !shouldMaintainConnection) {
                _connectionState.value = SyncConnectionState.OFFLINE
                return false
            }

            try {
                runCatching { mqttClient?.close() }
                val client = MqttClient(endpoint, clientId, MemoryPersistence())
                client.timeToWait = 5_000L

                client.setCallback(object : MqttCallbackExtended {
                    override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                        _connectionState.value = SyncConnectionState.CONNECTED
                        if (reconnect && shouldMaintainConnection) {
                            scope.launch {
                                subscribeToCircles(client)
                                onConnectedReady()
                            }
                        }
                    }

                    override fun connectionLost(cause: Throwable?) {
                        _connectionState.value = SyncConnectionState.OFFLINE
                        if (shouldMaintainConnection) {
                            scheduleDelayedReconnect()
                        }
                    }

                    override fun messageArrived(topic: String?, message: MqttMessage?) {
                        if (topic == null || message == null || message.payload.isEmpty()) return
                        handleIncomingMessage(topic, message.payload, message.isRetained)
                    }

                    override fun deliveryComplete(token: IMqttDeliveryToken?) {}
                })

                val options = MqttConnectOptions().apply {
                    isCleanSession = true
                    isAutomaticReconnect = allowAutoReconnect
                    connectionTimeout = 5
                    keepAliveInterval = 25

                    val lwtCircle = primaryCircle ?: activeCircles.firstOrNull()
                    if (lwtCircle != null) {
                        val lwtHash = CircleCrypto.topicHash(lwtCircle)
                        val lwtTopic = "familysafety/v1/$lwtHash/p/$userId"
                        val lwtJson = JSONObject().apply {
                            put("userId", userId)
                            put("online", false)
                            put("ts", System.currentTimeMillis())
                        }.toString()
                        val encryptedLwt = CircleCrypto.encrypt(lwtCircle, lwtJson)
                        setWill(lwtTopic, encryptedLwt.toByteArray(StandardCharsets.UTF_8), 1, true)
                    }
                }

                client.connect(options)
                mqttClient = client
                _connectionState.value = SyncConnectionState.CONNECTED
                subscribeToCircles(client)
                if (notifyOnReady) {
                    onConnectedReady()
                }
                return true
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        _connectionState.value = SyncConnectionState.OFFLINE
        if (allowAutoReconnect && shouldMaintainConnection) {
            scheduleDelayedReconnect()
        }
        return false
    }

    private fun scheduleDelayedReconnect() {
        if (!shouldMaintainConnection || activeCircles.isEmpty()) return
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            delay(5_000L)
            if (isActive && shouldMaintainConnection && !isConnected() && activeCircles.isNotEmpty()) {
                connectInternal(notifyOnReady = true, allowAutoReconnect = true)
            }
        }
    }

    private fun subscribeToCircles(client: MqttClient) {
        if (!client.isConnected) return
        for (circleCode in activeCircles) {
            try {
                val hash = CircleCrypto.topicHash(circleCode)
                client.subscribe("familysafety/v1/$hash/m/+", 1)
                client.subscribe("familysafety/v1/$hash/p/+", 1)
                client.subscribe("familysafety/v1/$hash/log/+", 1)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun handleIncomingMessage(topic: String, rawBytes: ByteArray, isRetained: Boolean) {
        val parts = topic.split("/")
        if (parts.size < 5) return
        val topicHash = parts[2]
        val messageType = parts[3]
        val senderId = parts[4]

        if (senderId == userId) return

        val circleCode = topicHashToCircle[topicHash] ?: return
        val encryptedStr = String(rawBytes, StandardCharsets.UTF_8)
        val decryptedJson = CircleCrypto.decrypt(circleCode, encryptedStr) ?: return

        try {
            when (messageType) {
                "m" -> {
                    val obj = JSONObject(decryptedJson)
                    val activityStr = obj.optString("act", ActivityType.STILL.name)
                    val activityType = runCatching { ActivityType.valueOf(activityStr) }
                        .getOrDefault(ActivityType.STILL)

                    val member = FamilyMember(
                        id = obj.optString("userId", senderId),
                        name = obj.optString("name", "Family Member"),
                        relationship = "Connected",
                        latitude = obj.getDouble("lat"),
                        longitude = obj.getDouble("lng"),
                        accuracy = obj.optDouble("acc", 10.0).toFloat(),
                        speedKmh = obj.optDouble("spd", 0.0).toFloat(),
                        bearing = obj.optDouble("brg", 0.0).toFloat(),
                        batteryLevel = obj.optInt("bat", 100),
                        isCharging = obj.optBoolean("chg", false),
                        activityType = activityType,
                        lastUpdated = obj.optLong("ts", System.currentTimeMillis()),
                        isOnline = obj.optBoolean("online", true),
                        isCurrentUser = false,
                        circleCode = circleCode,
                        receivedAt = System.currentTimeMillis()
                    )
                    onMemberLocationReceived(member, isRetained)
                }
                "p" -> {
                    val obj = JSONObject(decryptedJson)
                    val isOnline = obj.optBoolean("online", false)
                    val ts = obj.optLong("ts", System.currentTimeMillis())
                    onMemberPresenceReceived(
                        obj.optString("userId", senderId),
                        circleCode,
                        isOnline,
                        ts
                    )
                }
                "log" -> {
                    val obj = JSONObject(decryptedJson)
                    val memberId = obj.optString("userId", senderId)
                    val memberName = obj.optString("name", "Family Member")
                    val arr = obj.optJSONArray("points") ?: return
                    val logs = mutableListOf<LocationLogEntry>()
                    for (i in 0 until arr.length()) {
                        val item = arr.getJSONObject(i)
                        val act = runCatching {
                            ActivityType.valueOf(item.optString("act", ActivityType.STILL.name))
                        }.getOrDefault(ActivityType.STILL)
                        logs.add(
                            LocationLogEntry(
                                latitude = item.getDouble("lat"),
                                longitude = item.getDouble("lng"),
                                accuracy = item.optDouble("acc", 10.0).toFloat(),
                                batteryLevel = item.optInt("bat", 100),
                                isCharging = item.optBoolean("chg", false),
                                activityType = act,
                                timestamp = item.getLong("ts")
                            )
                        )
                    }
                    if (logs.isNotEmpty()) {
                        onMemberLogsReceived(memberId, memberName, circleCode, logs)
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun publishLocation(
        userName: String,
        latitude: Double,
        longitude: Double,
        accuracy: Float,
        speedKmh: Float,
        bearing: Float,
        batteryLevel: Int,
        isCharging: Boolean,
        activityType: ActivityType,
        timestamp: Long,
        isOnlinePresence: Boolean = true
    ): Boolean {
        val client = mqttClient
        if (client == null || !client.isConnected) {
            if (shouldMaintainConnection) {
                ensureConnected()
            }
            return false
        }
        if (activeCircles.isEmpty()) return false

        val locationJson = JSONObject().apply {
            put("userId", userId)
            put("name", userName)
            put("lat", latitude)
            put("lng", longitude)
            put("acc", accuracy.toDouble())
            put("spd", speedKmh.toDouble())
            put("brg", bearing.toDouble())
            put("bat", batteryLevel)
            put("chg", isCharging)
            put("act", activityType.name)
            put("ts", timestamp)
            put("online", isOnlinePresence)
        }.toString()

        val presenceJson = JSONObject().apply {
            put("userId", userId)
            put("online", isOnlinePresence)
            put("ts", timestamp)
        }.toString()

        var allSucceeded = true
        for (circleCode in activeCircles) {
            try {
                val hash = CircleCrypto.topicHash(circleCode)

                val locPayload = CircleCrypto.encrypt(circleCode, locationJson)
                    .toByteArray(StandardCharsets.UTF_8)
                val locMsg = MqttMessage(locPayload).apply {
                    qos = 1
                    isRetained = true
                }
                client.publish("familysafety/v1/$hash/m/$userId", locMsg)

                val presPayload = CircleCrypto.encrypt(circleCode, presenceJson)
                    .toByteArray(StandardCharsets.UTF_8)
                val presMsg = MqttMessage(presPayload).apply {
                    qos = 1
                    isRetained = true
                }
                client.publish("familysafety/v1/$hash/p/$userId", presMsg)
            } catch (e: Exception) {
                e.printStackTrace()
                allSucceeded = false
            }
        }
        return allSucceeded
    }

    fun publishLogBatch(userName: String, logs: List<LocationLogEntry>): Boolean {
        val client = mqttClient
        if (client == null || !client.isConnected || activeCircles.isEmpty() || logs.isEmpty()) {
            return false
        }

        val cappedLogs = logs.sortedBy { it.timestamp }.takeLast(120)
        val arr = JSONArray()
        for (entry in cappedLogs) {
            arr.put(
                JSONObject().apply {
                    put("lat", entry.latitude)
                    put("lng", entry.longitude)
                    put("acc", entry.accuracy.toDouble())
                    put("bat", entry.batteryLevel)
                    put("chg", entry.isCharging)
                    put("act", entry.activityType.name)
                    put("ts", entry.timestamp)
                }
            )
        }

        val logJson = JSONObject().apply {
            put("userId", userId)
            put("name", userName)
            put("points", arr)
        }.toString()

        var allSucceeded = true
        for (circleCode in activeCircles) {
            try {
                val hash = CircleCrypto.topicHash(circleCode)
                val payload = CircleCrypto.encrypt(circleCode, logJson)
                    .toByteArray(StandardCharsets.UTF_8)
                val msg = MqttMessage(payload).apply {
                    qos = 1
                    isRetained = true
                }
                client.publish("familysafety/v1/$hash/log/$userId", msg)
            } catch (e: Exception) {
                e.printStackTrace()
                allSucceeded = false
            }
        }
        return allSucceeded
    }

    fun publishPresence(isOnline: Boolean, targetCircles: Set<String> = activeCircles): Boolean {
        val client = mqttClient
        if (client == null || !client.isConnected) return false
        return publishPresenceWithClient(client, isOnline, targetCircles)
    }

    private fun publishPresenceWithClient(
        client: MqttClient,
        isOnline: Boolean,
        targetCircles: Set<String>
    ): Boolean {
        val presenceJson = JSONObject().apply {
            put("userId", userId)
            put("online", isOnline)
            put("ts", System.currentTimeMillis())
        }.toString()

        var anySucceeded = false
        for (circleCode in targetCircles) {
            try {
                val hash = CircleCrypto.topicHash(circleCode)
                val payload = CircleCrypto.encrypt(circleCode, presenceJson)
                    .toByteArray(StandardCharsets.UTF_8)
                val msg = MqttMessage(payload).apply {
                    qos = 1
                    isRetained = true
                }
                client.publish("familysafety/v1/$hash/p/$userId", msg)
                anySucceeded = true
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        return anySucceeded
    }

    fun clearRetainedForCircle(circleCode: String) {
        val client = mqttClient ?: return
        if (!client.isConnected) return
        try {
            val hash = CircleCrypto.topicHash(circleCode)
            val empty = ByteArray(0)
            client.publish("familysafety/v1/$hash/m/$userId", MqttMessage(empty).apply {
                qos = 1
                isRetained = true
            })
            client.publish("familysafety/v1/$hash/p/$userId", MqttMessage(empty).apply {
                qos = 1
                isRetained = true
            })
            client.publish("familysafety/v1/$hash/log/$userId", MqttMessage(empty).apply {
                qos = 1
                isRetained = true
            })
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}
