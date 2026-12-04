package com.familysafety.tracker.sync

import com.familysafety.tracker.data.local.OfflineLocationEntity
import com.familysafety.tracker.data.model.ActivityType
import com.familysafety.tracker.data.model.FamilyMember
import com.familysafety.tracker.data.model.LocationPoint
import com.familysafety.tracker.data.model.SosAlert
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
    private val onMemberHistoryBatchReceived: (memberId: String, points: List<LocationPoint>) -> Unit,
    private val onSosReceived: (SosAlert) -> Unit,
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
    private var reconnectJob: Job? = null

    private val brokerEndpoints = listOf(
        "ssl://broker.emqx.io:8883",
        "wss://broker.emqx.io:8084/mqtt",
        "ssl://broker.hivemq.com:8883"
    )

    fun isConnected(): Boolean = mqttClient?.isConnected == true

    fun updateCircles(circles: Set<String>, primary: String?) {
        val changed = circles != activeCircles || primary != primaryCircle
        activeCircles = circles
        primaryCircle = primary ?: circles.firstOrNull()
        topicHashToCircle = circles.associateBy { CircleCrypto.topicHash(it) }

        if (circles.isEmpty()) {
            scope.launch { disconnectInternal() }
            return
        }

        if (changed) {
            scope.launch {
                if (isConnected()) {
                    // Re-connect cleanly so LWT covers the primary circle and subscriptions match
                    disconnectInternal()
                }
                connectInternal()
            }
        } else if (!isConnected()) {
            ensureConnected()
        }
    }

    fun ensureConnected() {
        if (activeCircles.isEmpty() || isConnected()) return
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            connectInternal()
        }
    }

    private suspend fun connectInternal() = connectionMutex.withLock {
        if (activeCircles.isEmpty()) {
            _connectionState.value = SyncConnectionState.OFFLINE
            return
        }
        if (mqttClient?.isConnected == true) {
            _connectionState.value = SyncConnectionState.CONNECTED
            return
        }

        _connectionState.value = SyncConnectionState.CONNECTING
        val clientId = "fs_${userId.replace("-", "").take(18)}"

        for (endpoint in brokerEndpoints) {
            try {
                runCatching { mqttClient?.close() }
                val client = MqttClient(endpoint, clientId, MemoryPersistence())
                client.timeToWait = 8_000L

                client.setCallback(object : MqttCallbackExtended {
                    override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                        _connectionState.value = SyncConnectionState.CONNECTED
                        if (reconnect) {
                            scope.launch {
                                subscribeToCircles(client)
                                onConnectedReady()
                            }
                        }
                    }

                    override fun connectionLost(cause: Throwable?) {
                        _connectionState.value = SyncConnectionState.OFFLINE
                        scheduleDelayedReconnect()
                    }

                    override fun messageArrived(topic: String?, message: MqttMessage?) {
                        if (topic == null || message == null || message.payload.isEmpty()) return
                        handleIncomingMessage(topic, message.payload, message.isRetained)
                    }

                    override fun deliveryComplete(token: IMqttDeliveryToken?) {}
                })

                val options = MqttConnectOptions().apply {
                    isCleanSession = true
                    isAutomaticReconnect = true
                    connectionTimeout = 8
                    keepAliveInterval = 25

                    // Register Last Will and Testament (LWT) on primary circle presence topic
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
                onConnectedReady()
                return
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        _connectionState.value = SyncConnectionState.OFFLINE
        scheduleDelayedReconnect()
    }

    private fun scheduleDelayedReconnect() {
        if (activeCircles.isEmpty()) return
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            delay(5_000L)
            if (isActive && !isConnected() && activeCircles.isNotEmpty()) {
                connectInternal()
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
                client.subscribe("familysafety/v1/$hash/h/+", 1)
                client.subscribe("familysafety/v1/$hash/sos/+", 1)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun handleIncomingMessage(topic: String, rawBytes: ByteArray, isRetained: Boolean) {
        // Expected topic: familysafety/v1/<topicHash>/<type>/<senderId>
        val parts = topic.split("/")
        if (parts.size < 5) return
        val topicHash = parts[2]
        val messageType = parts[3]
        val senderId = parts[4]

        // Ignore own messages echoed back from broker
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
                "h" -> {
                    val obj = JSONObject(decryptedJson)
                    val arr = obj.optJSONArray("points") ?: return
                    val points = mutableListOf<LocationPoint>()
                    for (i in 0 until arr.length()) {
                        val item = arr.getJSONObject(i)
                        val act = runCatching {
                            ActivityType.valueOf(item.optString("act", ActivityType.STILL.name))
                        }.getOrDefault(ActivityType.STILL)
                        points.add(
                            LocationPoint(
                                latitude = item.getDouble("lat"),
                                longitude = item.getDouble("lng"),
                                accuracy = item.optDouble("acc", 10.0).toFloat(),
                                speed = item.optDouble("spd", 0.0).toFloat(),
                                bearing = item.optDouble("brg", 0.0).toFloat(),
                                timestamp = item.optLong("ts", System.currentTimeMillis()),
                                activityType = act
                            )
                        )
                    }
                    if (points.isNotEmpty()) {
                        onMemberHistoryBatchReceived(senderId, points)
                    }
                }
                "sos" -> {
                    val obj = JSONObject(decryptedJson)
                    val alert = SosAlert(
                        senderId = obj.optString("userId", senderId),
                        senderName = obj.optString("name", "Family Member"),
                        latitude = obj.getDouble("lat"),
                        longitude = obj.getDouble("lng"),
                        batteryLevel = obj.optInt("bat", 100),
                        timestamp = obj.optLong("ts", System.currentTimeMillis()),
                        circleCode = circleCode
                    )
                    onSosReceived(alert)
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
        timestamp: Long
    ): Boolean {
        val client = mqttClient
        if (client == null || !client.isConnected) {
            ensureConnected()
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
            put("online", true)
        }.toString()

        val presenceJson = JSONObject().apply {
            put("userId", userId)
            put("online", true)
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

    fun publishPresence(isOnline: Boolean, targetCircles: Set<String> = activeCircles): Boolean {
        val client = mqttClient
        if (client == null || !client.isConnected) return false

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

    fun publishOfflineBatch(points: List<OfflineLocationEntity>): Boolean {
        val client = mqttClient
        if (client == null || !client.isConnected || points.isEmpty()) return false

        val arr = JSONArray()
        for (p in points) {
            arr.put(JSONObject().apply {
                put("lat", p.latitude)
                put("lng", p.longitude)
                put("acc", p.accuracy.toDouble())
                put("spd", p.speed.toDouble())
                put("brg", p.bearing.toDouble())
                put("act", p.activityType)
                put("ts", p.timestamp)
            })
        }
        val batchJson = JSONObject().apply {
            put("userId", userId)
            put("points", arr)
        }.toString()

        var allSucceeded = true
        for (circleCode in activeCircles) {
            try {
                val hash = CircleCrypto.topicHash(circleCode)
                val payload = CircleCrypto.encrypt(circleCode, batchJson)
                    .toByteArray(StandardCharsets.UTF_8)
                val msg = MqttMessage(payload).apply {
                    qos = 1
                    isRetained = false
                }
                client.publish("familysafety/v1/$hash/h/$userId", msg)
            } catch (e: Exception) {
                e.printStackTrace()
                allSucceeded = false
            }
        }
        return allSucceeded
    }

    fun publishSosAlert(
        userName: String,
        latitude: Double,
        longitude: Double,
        batteryLevel: Int
    ): Boolean {
        val client = mqttClient
        if (client == null || !client.isConnected || activeCircles.isEmpty()) return false

        val sosJson = JSONObject().apply {
            put("userId", userId)
            put("name", userName)
            put("lat", latitude)
            put("lng", longitude)
            put("bat", batteryLevel)
            put("ts", System.currentTimeMillis())
        }.toString()

        var anySucceeded = false
        for (circleCode in activeCircles) {
            try {
                val hash = CircleCrypto.topicHash(circleCode)
                val payload = CircleCrypto.encrypt(circleCode, sosJson)
                    .toByteArray(StandardCharsets.UTF_8)
                val msg = MqttMessage(payload).apply {
                    qos = 1
                    isRetained = false
                }
                client.publish("familysafety/v1/$hash/sos/$userId", msg)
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
        scope.launch {
            try {
                val hash = CircleCrypto.topicHash(circleCode)
                client.publish("familysafety/v1/$hash/m/$userId", MqttMessage(ByteArray(0)).apply {
                    qos = 1
                    isRetained = true
                })
                client.publish("familysafety/v1/$hash/p/$userId", MqttMessage(ByteArray(0)).apply {
                    qos = 1
                    isRetained = true
                })
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private suspend fun disconnectInternal() = connectionMutex.withLock {
        try {
            mqttClient?.let { client ->
                if (client.isConnected) {
                    client.disconnect(2000L)
                }
                client.close()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            mqttClient = null
            _connectionState.value = SyncConnectionState.OFFLINE
        }
    }
}
