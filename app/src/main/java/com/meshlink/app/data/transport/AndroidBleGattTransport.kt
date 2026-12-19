package com.meshlink.app.data.transport

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import com.meshlink.app.data.transport.framing.FrameReassembler
import com.meshlink.app.data.transport.framing.MeshLinkFrame
import com.meshlink.app.domain.models.BleHandshake
import com.meshlink.app.domain.models.LogLevel
import com.meshlink.app.domain.models.MessagePacket
import com.meshlink.app.domain.models.NetworkLogEntry
import com.meshlink.app.domain.models.Node
import com.meshlink.app.domain.models.NodeStatus
import com.meshlink.app.utils.JsonSerializer
import com.meshlink.app.security.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay
import com.meshlink.app.data.transport.framing.BleFragments
import com.meshlink.app.data.transport.framing.FragmentAssembler
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Connection states for the explicit BLE Peer Connection State Machine.
 */
enum class BleConnectionState {
    DISCOVERED,
    CONNECTING,
    GATT_CONNECTED,
    SERVICE_DISCOVERY,
    CHARACTERISTICS_READY,
    NOTIFICATIONS_ENABLING,
    HANDSHAKE_SENT,
    HANDSHAKE_RECEIVED,
    READY,
    DISCONNECTING,
    DISCONNECTED,
    ERROR
}

/**
 * Isolated per-peer session state for multi-peer BLE mesh communication.
 */
internal sealed interface TlsEvent {
    data class Incoming(val bytes: ByteArray): TlsEvent
    data class Outgoing(val packet: MessagePacket): TlsEvent
}

class BlePeerSession(
    val device: BluetoothDevice,
    val address: String,
    var gatt: BluetoothGatt? = null,
    var isSubscribed: Boolean = false,
    var nodeId: String? = null,
    var displayName: String? = null,
    val expectedPeerId: String? = null,
    val outgoing: Boolean = false,
    @Volatile var state: BleConnectionState = BleConnectionState.DISCOVERED,
    var negotiatedMtu: Int = 23,
    val reassembler: FragmentAssembler = FragmentAssembler(),
    @Volatile var writeStarted: Long? = null,
    @Volatile var completion: CompletableDeferred<Int>? = null,
    var lastSeen: Long = System.currentTimeMillis(),
    val txMutex: Mutex = Mutex()
) {
    internal val queueBudget = BleQueueBudget()
    internal val tlsEvents = FairMailbox<TlsEvent> { event ->
        when(event) {
            is TlsEvent.Incoming -> 0
            is TlsEvent.Outgoing -> if(event.packet.control != null || event.packet.ackFor != null) 1 else 2
        }
    }
    internal var worker: Job? = null
    internal val created = android.os.SystemClock.elapsedRealtime()
    internal var rateStart = 0L
    internal var receivedCount = 0
    @Volatile internal var closedBy: String? = null
    @Volatile internal var lastAuthenticatedRx: Long? = null
    @Synchronized internal fun close(reason: String) {
        if (closedBy == null) closedBy = reason
        state = BleConnectionState.DISCONNECTING
        completion?.complete(BluetoothGatt.GATT_FAILURE)
        tlsEvents.close(); worker?.cancel(kotlinx.coroutines.CancellationException("BLE session closed"))
    }

    val usableChunkSize: Int
        get() = (negotiatedMtu - 3).coerceIn(20, 512)
}

/**
 * Experimental Dual-Role BLE GATT Mesh Transport for Android (Review III).
 *
 * Core Features:
 * 1. Dual-Role simultaneous Bluetooth Low Energy (Server/Peripheral + Client/Central).
 * 2. Binary Framing with CRC-16-CCITT packet integrity verification.
 * 3. Rejection of corrupted frames before reaching RoutingEngine or SeenMessageManager.
 * 4. Explicit 12-state Connection State Machine with application-level HELLO handshake.
 * 5. Dynamic negotiated MTU tracking and MTU-aware chunk fragmentation per peer.
 * 6. Per-peer serialized write queue with mutex to prevent GATT write collisions on relays.
 */
class AndroidBleGattTransport(
    private val context: Context,
    private val identity: Identity = Identity(context),
    private val maxConnections: Int = 4
) : MeshTransport {

    companion object {
        private const val TAG = "AndroidBleTransport"

        // Standard MeshLink Protocol UUIDs
        val SERVICE_UUID: UUID = UUID.fromString("a17e0001-83b8-4f28-9e44-1c9c8de4a630")
        val TX_CHAR_UUID: UUID = UUID.fromString("a17e0002-83b8-4f28-9e44-1c9c8de4a630") // Client Write / Server Receive
        val RX_CHAR_UUID: UUID = UUID.fromString("a17e0003-83b8-4f28-9e44-1c9c8de4a630") // Server Notify / Client Receive
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    private val bluetoothManager: BluetoothManager? by lazy {
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    }

    private val bluetoothAdapter: BluetoothAdapter? by lazy {
        bluetoothManager?.adapter
    }

    private val transportScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 512)
    // Diagnostics never compete with packet receipts or disconnect notifications.
    private val _diagnostics = MutableSharedFlow<NetworkLogEntry>(extraBufferCapacity = 64, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    val diagnostics = _diagnostics.asSharedFlow()
    private val criticalEvents = Channel<TransportEvent>(512)
    private val eventPump = kotlinx.coroutines.CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
        for (event in criticalEvents) _events.emit(event)
    }
    override val events: SharedFlow<TransportEvent> = _events.asSharedFlow()

    private val _isRunning = MutableStateFlow(false)
    override val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    @Volatile private var localNode: Node? = null
    fun updateProfile(node: Node) {
        if (node.nodeId == localNode?.nodeId) localNode = node
    }
    private var watchdog: kotlinx.coroutines.Job? = null
    private var radioRecoveryJob: kotlinx.coroutines.Job? = null
    private var radioReceiverRegistered = false
    private var advertiseFailures = 0
    private var scanFailures = 0
    @Volatile private var lastDiscoveryRefreshMs = 0L
    @Volatile var onRadioStateChanged: (() -> Unit)? = null

    private val radioStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (!_isRunning.value) return
            val relevant = when (intent.action) {
                WifiManager.WIFI_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN)
                    state == WifiManager.WIFI_STATE_DISABLED || state == WifiManager.WIFI_STATE_ENABLED
                }
                Intent.ACTION_AIRPLANE_MODE_CHANGED -> true
                else -> false
            }
            if (!relevant) return
            emitLog("BLE-RADIO", "Radio state changed (${intent.action}); scheduling BLE discovery refresh & link probe", LogLevel.INFO)
            scheduleRadioRecovery()
        }
    }

    private fun scheduleRadioRecovery() {
        radioRecoveryJob?.cancel()
        radioRecoveryJob = transportScope.launch {
            delay(1_200)
            if (!_isRunning.value || bluetoothAdapter?.isEnabled != true) return@launch
            refreshRadioDiscovery()
            onRadioStateChanged?.invoke()
        }
    }

    /** Refreshes BLE scan/advertise and clears transient retry backoffs without tearing down healthy GATT sessions. */
    @SuppressLint("MissingPermission")
    fun refreshRadioDiscovery() {
        if (!_isRunning.value || !hasRequiredPermissions() || bluetoothAdapter?.isEnabled != true) return
        lastDiscoveryRefreshMs = android.os.SystemClock.elapsedRealtime()
        connectionPolicy.clearRetries()
        runCatching {
            stopScanning()
            startScanning()
        }
        if (!isAdvertising) {
            runCatching { localNode?.let { startAdvertising(it) } }
        }
    }

    // Peripheral (GATT Server) components
    private var gattServer: BluetoothGattServer? = null
    private var leAdvertiser: BluetoothLeAdvertiser? = null
    private var isAdvertising = false

    // Central (GATT Client) components
    private var leScanner: BluetoothLeScanner? = null
    private var isScanning = false

    // Per-Peer Sessions: [DeviceAddress -> BlePeerSession]
    val rejectedEndpoints = MutableStateFlow<Set<String>>(emptySet())
    @Synchronized private fun reject(address: String) { rejectedEndpoints.value = (rejectedEndpoints.value + address).toList().takeLast(128).toSet() }
    private val peerSessions = ConcurrentHashMap<String, BlePeerSession>()

    // Node ID <-> Address mappings
    private val endpointToNodeMap = ConcurrentHashMap<String, Node>()
    // Keep Android's scanned device handle, including its LE address type.
    private val recentDevices = java.util.Collections.synchronizedMap(object : LinkedHashMap<String, BluetoothDevice>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, BluetoothDevice>?) = size > 128
    })
    private val nodeToEndpointMap = ConcurrentHashMap<String, String>()

    @Volatile private var demoTopology = com.meshlink.app.domain.network.DemoTopology()
    fun configureDemo(topology: com.meshlink.app.domain.network.DemoTopology) {
        check(!_isRunning.value) { "Stop BLE before changing its permitted neighbors" }
        demoTopology = topology
    }
    fun isReadyPeer(nodeId: String, endpoint: String?): Boolean = peerSessions[endpoint ?: ""]?.let {
        it.state == BleConnectionState.READY && it.worker?.isActive == true && it.nodeId == nodeId && demoTopology.permits(nodeId)
    } == true
    private fun permittedCandidate(nodeId: String): Boolean = !demoTopology.enabled || demoTopology.permittedIds.any {
        it == nodeId || "discovered-${hex(token(it))}" == nodeId
    }
    private val transferId = AtomicInteger()
    private val serverTxMutex = Mutex()
    private val connectionPolicy = BleConnectionPolicy(maxConnections)
    private fun token(id: String) = MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).take(8).toByteArray()
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    // =========================================================================
    // PERMISSIONS
    // =========================================================================
    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasRequiredPermissions(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (!hasPermission(Manifest.permission.BLUETOOTH_SCAN) ||
                !hasPermission(Manifest.permission.BLUETOOTH_CONNECT) ||
                !hasPermission(Manifest.permission.BLUETOOTH_ADVERTISE)
            ) {
                return false
            }
        } else {
            if (!hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) ||
                !hasPermission(Manifest.permission.BLUETOOTH) ||
                !hasPermission(Manifest.permission.BLUETOOTH_ADMIN)
            ) {
                return false
            }
        }
        return true
    }

    // =========================================================================
    // LIFECYCLE
    // =========================================================================
    @SuppressLint("MissingPermission")
    override fun start(localNode: Node) {
        if (_isRunning.value) return
        this.localNode = localNode

        emitLog(
            tag = "BLE-INIT",
            message = "Starting BLE GATT Transport for '${localNode.nodeName}' [${localNode.nodeId}]",
            level = LogLevel.INFO,
            nodeId = localNode.nodeId
        )

        if (!hasRequiredPermissions()) {
            emitLog(
                tag = "BLE-ERROR",
                message = "Missing required Bluetooth permissions. Please grant Bluetooth permissions in Android Settings.",
                level = LogLevel.ERROR
            )
            emitEvent(TransportEvent.ErrorOccurred("Bluetooth permissions not granted"))
            return
        }

        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            emitLog(
                tag = "BLE-ERROR",
                message = "Bluetooth is disabled or unavailable on this device",
                level = LogLevel.ERROR
            )
            emitEvent(TransportEvent.ErrorOccurred("Bluetooth is disabled"))
            return
        }

        _isRunning.value = true
        advertiseFailures = 0
        scanFailures = 0
        lastDiscoveryRefreshMs = android.os.SystemClock.elapsedRealtime()
        if (!radioReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
                addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
            }
            runCatching {
                ContextCompat.registerReceiver(context, radioStateReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
                radioReceiverRegistered = true
            }
        }
        try { startGattServer(); startScanning() } catch (e: Exception) {
            emitEvent(TransportEvent.ErrorOccurred("BLE startup failed: ${e.message}")); stop(); return
        }
        watchdog = transportScope.launch {
            while (_isRunning.value) {
                delay(5_000)
                if (!hasRequiredPermissions() || bluetoothAdapter?.isEnabled != true) {
                    emitEvent(TransportEvent.ErrorOccurred("Bluetooth disabled or permission revoked; restart networking after enabling"))
                    stop(); break
                }
                val nowElapsed = android.os.SystemClock.elapsedRealtime()
                if (!isScanning) runCatching { startScanning() }
                if (!isAdvertising) runCatching { localNode?.let { startAdvertising(it) } }
                if (peerSessions.isEmpty() && nowElapsed - lastDiscoveryRefreshMs >= 20_000) {
                    refreshRadioDiscovery()
                }
                connectionPolicy.stale().filter { !peerSessions.containsKey(it) }.forEach { emitEvent(TransportEvent.NodeLost(it)) }
                peerSessions.values.forEach { session ->
                    if (session.reassembler.expire() > 0) {
                        emitLog("BLE-HEALTH", "category=fragment_expired session=${session.created}; TLS stream reset required", LogLevel.WARNING)
                        disconnectNode(session.nodeId ?: session.address)
                        return@forEach
                    }
                    val unhealthy = BleSessionHealth.failure(session.state == BleConnectionState.READY,
                        session.worker?.isActive == true, session.writeStarted, android.os.SystemClock.elapsedRealtime(), session.lastAuthenticatedRx)
                    if (unhealthy != null) {
                        emitLog("BLE-HEALTH", "category=$unhealthy peer=${session.nodeId} session=${session.created} depth=${session.queueBudget.depth()}", LogLevel.WARNING)
                        emitEvent(TransportEvent.ErrorOccurred("Recovering Bluetooth link: $unhealthy"))
                        disconnectNode(session.nodeId ?: session.address)
                        return@forEach
                    }
                    if (BleConnectionPolicy.sessionExpired(android.os.SystemClock.elapsedRealtime() - session.created, session.state == BleConnectionState.READY)) {
                        disconnectNode(session.nodeId ?: session.address)
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun stop() {
        _isRunning.value = false
        watchdog?.cancel()
        watchdog = null
        radioRecoveryJob?.cancel()
        radioRecoveryJob = null
        if (radioReceiverRegistered) {
            runCatching { context.unregisterReceiver(radioStateReceiver) }
            radioReceiverRegistered = false
        }
        connectionPolicy.reset()
        recentDevices.clear()

        try {
            stopScanning()
            stopAdvertising()

            for ((_, session) in peerSessions) {
                session.close("local:mesh_stop")
                try {
                    session.gatt?.disconnect()
                    session.gatt?.close()
                } catch (e: Exception) {
                    Log.w(TAG, "Error closing client GATT: ${e.message}")
                }
            }
            peerSessions.clear()

            try {
                gattServer?.close()
                gattServer = null
            } catch (e: Exception) {
                Log.w(TAG, "Error closing GATT server: ${e.message}")
            }

            endpointToNodeMap.clear()
            nodeToEndpointMap.clear()

            emitLog(
                tag = "BLE-STOP",
                message = "BLE GATT transport stopped. All peer sessions closed.",
                level = LogLevel.INFO
            )
        } catch (e: Exception) {
            emitLog(
                tag = "BLE-ERROR",
                message = "Error during transport shutdown: ${e.message}",
                level = LogLevel.WARNING
            )
        }
    }

    // =========================================================================
    // GATT SERVER (PERIPHERAL MODE)
    // =========================================================================
    @SuppressLint("MissingPermission")
    private fun startGattServer() {
        val manager = bluetoothManager ?: return

        gattServer = (manager.openGattServer(context, gattServerCallback) ?: error("GATT server unavailable")).apply {
            val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)

            // RX Characteristic (Server -> Client notification / read)
            val rxChar = BluetoothGattCharacteristic(
                RX_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_INDICATE or BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ
            )
            val cccd = BluetoothGattDescriptor(
                CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
            )
            rxChar.addDescriptor(cccd)
            service.addCharacteristic(rxChar)

            // TX Characteristic (Client -> Server write)
            val txChar = BluetoothGattCharacteristic(
                TX_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )
            service.addCharacteristic(txChar)

            check(addService(service)) { "GATT service registration rejected" }
            emitLog(tag = "BLE-PERIPHERAL", message = "GATT Service published [$SERVICE_UUID]", level = LogLevel.SUCCESS)
        }
    }

    private val gattServerCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (status == BluetoothGatt.GATT_SUCCESS && _isRunning.value) try { localNode?.let { startAdvertising(it) } } catch (e: Exception) { emitEvent(TransportEvent.ErrorOccurred("Advertising failed: ${e.message}")); stop() }
            else { emitEvent(TransportEvent.ErrorOccurred("GATT service publication failed: $status")); stop() }
        }
        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            peerSessions[device.address]?.completion?.complete(status)
        }
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int): Unit = synchronized(this@AndroidBleGattTransport) {
            val address = device.address
            if (!_isRunning.value) return
            if (peerSessions[address]?.outgoing == true) return
            if (newState == BluetoothProfile.STATE_CONNECTED) recentDevices[address] = device
            if (newState == BluetoothProfile.STATE_CONNECTED && (connectionPolicy.paused(address) || (!peerSessions.containsKey(address) && peerSessions.size >= maxConnections))) {
                gattServer?.cancelConnection(device); return
            }
            val session = peerSessions[address] ?: if (newState == BluetoothProfile.STATE_CONNECTED) {
                BlePeerSession(device = device, address = address).also { peerSessions[address] = it }
            } else return

            if (newState == BluetoothProfile.STATE_CONNECTED) {
                session.state = BleConnectionState.GATT_CONNECTED
                emitLog(
                    tag = "BLE-STATE",
                    message = "Central peer connected to GATT Server: ${device.name ?: "Unknown"} [$address]. State: GATT_CONNECTED",
                    level = LogLevel.INFO
                )
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                session.completion?.complete(BluetoothGatt.GATT_FAILURE)
                session.gatt?.close()
                session.state = BleConnectionState.DISCONNECTED
                peerSessions.remove(address)?.close("remote:gatt_disconnect status=$status")
                val node = endpointToNodeMap.remove(address)
                val nodeId = node?.nodeId ?: session.nodeId ?: address
                nodeToEndpointMap.remove(nodeId, address)

                emitLog(
                    tag = "BLE-DISCONNECT",
                    message = "Central peer disconnected from GATT Server: ${node?.nodeName ?: address} [$nodeId]",
                    level = LogLevel.WARNING,
                    nodeId = nodeId
                )
                if (node != null && _isRunning.value) connectionPolicy.discovered(address)
                emitEvent(TransportEvent.NodeDisconnected(nodeId, address))
            }
            Unit
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            val session = peerSessions[device.address]?.takeUnless { it.outgoing }
            if (session != null) {
                if (mtu >= 23) session.negotiatedMtu = mtu
                emitLog(
                    tag = "BLE-MTU",
                    message = "Server negotiated MTU $mtu with [${device.address}] (Usable chunk payload: ${session.usableChunkSize} bytes)",
                    level = LogLevel.INFO
                )
            }
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            val valid = descriptor.uuid == CCCD_UUID && !preparedWrite && offset == 0 &&
                (value?.contentEquals(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE) == true || value?.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE) == true)
            synchronized(this@AndroidBleGattTransport) {
                val subscribing = valid && value.contentEquals(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE)
                val session = if (subscribing) beginSubscription(device) else null
                if (valid && !subscribing) peerSessions[device.address]?.takeUnless { it.outgoing }?.isSubscribed = false
                if (responseNeeded) gattServer?.sendResponse(device, requestId,
                    if (valid) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, offset, null)
                session?.let(::sendHandshakeToPeer)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            val valid = !preparedWrite && offset == 0 && characteristic.uuid == TX_CHAR_UUID && value != null
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, if (valid) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, offset, null)
            }
            if (!valid) return
            if (characteristic.uuid == TX_CHAR_UUID && value != null) {
                val session = peerSessions[device.address]?.takeUnless { it.outgoing } ?: return
                handleIncomingRawChunk(value, session)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            val responseData = localNode?.let { "${it.nodeName}|${it.nodeId}".toByteArray(StandardCharsets.UTF_8) } ?: byteArrayOf()
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, responseData)
        }
    }

    // =========================================================================
    // BLE ADVERTISING (PERIPHERAL MODE)
    // =========================================================================
    @SuppressLint("MissingPermission")
    private fun startAdvertising(node: Node) {
        val adapter = bluetoothAdapter ?: return
        leAdvertiser = adapter.bluetoothLeAdvertiser

        if (leAdvertiser == null) {
            emitLog(
                tag = "BLE-ADVERTISE",
                message = "BLE Advertising not supported on this device hardware",
                level = LogLevel.WARNING
            )
            return
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()

        val identityToken = token(node.nodeId)
        val advertiseData = AdvertiseData.Builder()
            .setIncludeDeviceName(false) // Keep within 31-byte advertising packet limit
            .addServiceData(ParcelUuid(SERVICE_UUID), identityToken)
            .build()

        val scanResponseData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()

        leAdvertiser?.startAdvertising(settings, advertiseData, scanResponseData, advertiseCallback)
    }

    @SuppressLint("MissingPermission")
    private fun stopAdvertising() {
        if (isAdvertising) {
            try {
                leAdvertiser?.stopAdvertising(advertiseCallback)
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping advertising: ${e.message}")
            }
            isAdvertising = false
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            isAdvertising = true
            advertiseFailures = 0
            emitLog(
                tag = "BLE-ADVERTISE",
                message = "BLE advertising started successfully for Service [$SERVICE_UUID]",
                level = LogLevel.SUCCESS
            )
        }

        override fun onStartFailure(errorCode: Int) {
            isAdvertising = false
            emitLog(
                tag = "BLE-ADVERTISE",
                message = "BLE advertising failed with error code $errorCode",
                level = LogLevel.ERROR
            )
            if (_isRunning.value && bluetoothAdapter?.isEnabled == true && ++advertiseFailures <= 3) {
                transportScope.launch {
                    delay(2_000L * advertiseFailures)
                    if (_isRunning.value && !isAdvertising && bluetoothAdapter?.isEnabled == true) {
                        runCatching { localNode?.let { startAdvertising(it) } }
                    }
                }
            } else {
                emitEvent(TransportEvent.ErrorOccurred("BLE advertising failed: $errorCode"))
                stop()
            }
        }
    }

    // =========================================================================
    // BLE SCANNING (CENTRAL MODE)
    // =========================================================================
    @SuppressLint("MissingPermission")
    private fun startScanning() {
        val adapter = bluetoothAdapter ?: return
        leScanner = adapter.bluetoothLeScanner

        if (leScanner == null) {
            emitLog(tag = "BLE-SCAN", message = "Bluetooth LE Scanner unavailable", level = LogLevel.ERROR)
            return
        }

        val uuid = ParcelUuid(SERVICE_UUID)
        val filters = listOf(
            ScanFilter.Builder().setServiceData(uuid, byteArrayOf()).build(),
            ScanFilter.Builder().setServiceUuid(uuid).build()
        )

        val scanSettings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
            .build()

        isScanning = true
        emitLog(tag = "BLE-SCAN", message = "BLE scanning started for Service [$SERVICE_UUID]", level = LogLevel.SUCCESS)
        leScanner?.startScan(filters, scanSettings, scanCallback)
    }

    @SuppressLint("MissingPermission")
    private fun stopScanning() {
        if (isScanning) {
            try {
                leScanner?.stopScan(scanCallback)
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping scanner: ${e.message}")
            }
            isScanning = false
        }
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            val address = device.address

            if (!_isRunning.value) return
            val record = result.scanRecord ?: return
            val uuid = ParcelUuid(SERVICE_UUID)
            val remoteToken = record.getServiceData(uuid)?.takeIf { it.size == 8 }
            if (remoteToken == null && record.serviceUuids?.contains(uuid) != true) return
            if (demoTopology.enabled && (remoteToken == null || !demoTopology.permitsAdvertisement(remoteToken))) return
            recentDevices[address] = device
            remoteToken?.let { connectionPolicy.advertised(hex(it), address) }
            if (endpointToNodeMap.containsKey(address)) return

            // Publish sightings even when pairing failed, the connection slots are full, or a retry is cooling down.
            val localToken = token(localNode?.nodeId ?: return)
            val conflictingId = remoteToken?.contentEquals(localToken) == true
            val advertisedId = remoteToken?.let(::hex)
            val node = Node(nodeId = "discovered-" + (advertisedId ?: address),
                nodeName = if (conflictingId) "MeshLink peer · duplicate local ID" else "MeshLink peer",
                endpointId = address, status = NodeStatus.DISCOVERED)
            if (connectionPolicy.discovered(address, advertisedId)) emitEvent(TransportEvent.NodeDiscovered(node))
            if (advertisedId != null && !connectionPolicy.paused(address, advertisedId) && !conflictingId && hex(localToken) < advertisedId &&
                !peerSessions.containsKey(address) && connectionPolicy.mayConnect(address,peerSessions.size)) connectToNode(node)

        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            emitLog(tag = "BLE-SCAN", message = "Scan failed with error code $errorCode", level = LogLevel.ERROR)
            if (_isRunning.value && bluetoothAdapter?.isEnabled == true && ++scanFailures <= 3) {
                transportScope.launch {
                    delay(2_000L * scanFailures)
                    if (_isRunning.value && !isScanning && bluetoothAdapter?.isEnabled == true) {
                        runCatching { startScanning() }
                    }
                }
            } else {
                emitEvent(TransportEvent.ErrorOccurred("BLE scanning failed: $errorCode"))
                stop()
            }
        }
    }

    // =========================================================================
    // GATT CLIENT CONNECTION (CENTRAL MODE)
    // =========================================================================
    override fun connectToNode(targetNode: Node) { startConnection(targetNode, manual = false) }

    fun connectManually(targetNode: Node): String = startConnection(targetNode, manual = true)

    fun connectForMessage(id: String, name: String, fallbackAddress: String?, groupMessage: Boolean = false) {
        if ((if (groupMessage) identity.linkCard(id) else identity.participant(id)) == null || nodeToEndpointMap[id]?.let { isReadyPeer(id, it) } == true) return
        val address = connectionPolicy.advertisedAddress(hex(token(id))) ?: fallbackAddress ?: return
        startConnection(Node(id, name, status = NodeStatus.DISCONNECTED, endpointId = address), manual = true)
    }

    /**
     * Proactively breaks asymmetric reconnect deadlocks when an outgoing message is waiting in AODV:
     * clears transient backoff, dials the destination if known, and refreshes BLE discovery if isolated.
     */
    fun nudgeReconnectForPending(id: String, name: String, fallbackAddress: String?, groupMessage: Boolean = false) {
        if (!_isRunning.value || bluetoothAdapter?.isEnabled != true) return
        if (nodeToEndpointMap[id]?.let { isReadyPeer(id, it) } == true) return
        connectionPolicy.clearRetries()
        val address = connectionPolicy.advertisedAddress(hex(token(id))) ?: fallbackAddress
        if (address != null) {
            connectForMessage(id, name, address, groupMessage)
        } else if (peerSessions.isEmpty()) {
            refreshRadioDiscovery()
        }
    }

    @Synchronized fun disconnectManually(nodeId: String) {
        nodeToEndpointMap[nodeId]?.let { connectionPolicy.pause(it, hex(token(nodeId))) }
        disconnectNode(nodeId)
    }

    @SuppressLint("MissingPermission")
    @Synchronized private fun startConnection(targetNode: Node, manual: Boolean): String {
        val advertisedToken = if (targetNode.status == NodeStatus.DISCONNECTED) hex(token(targetNode.nodeId))
            else targetNode.nodeId.removePrefix("discovered-")
        val address = (if (manual) connectionPolicy.advertisedAddress(advertisedToken) else null)
            ?: targetNode.endpointId ?: return "Waiting for a nearby Bluetooth address."
        if (!_isRunning.value) return "Start the mesh to connect."
        if (!permittedCandidate(targetNode.nodeId)) return "This link is disabled by the physical BLE test configuration."
        if (manual) connectionPolicy.requestConnection(address, advertisedToken)
        val existing = peerSessions[address]
        if (existing != null) {
            if (existing.state == BleConnectionState.READY) return "Already connected."
            if (!manual || existing.outgoing || existing.isSubscribed || existing.worker != null) {
                if (manual) emitEvent(TransportEvent.ConnectionInitiated(address, targetNode.nodeName))
                return "Connecting to ${targetNode.nodeName}…"
            }
            // A server-side ACL callback alone does not establish a usable GATT session.
            peerSessions.remove(address, existing)
            existing.close("local:replace_unsubscribed_acl")
        }
        if (peerSessions.size >= maxConnections) return "All direct connection slots are in use."
        if (!connectionPolicy.mayConnect(address, peerSessions.size)) return "Waiting to retry the Bluetooth connection."
        connectionPolicy.attempted(address)
        val device = recentDevices[address] ?: bluetoothAdapter?.getRemoteDevice(address)
            ?: return "Bluetooth device unavailable."
        val session = BlePeerSession(device, address, nodeId = targetNode.nodeId, displayName = targetNode.nodeName,
            outgoing = true, expectedPeerId = targetNode.nodeId.takeIf { targetNode.status == NodeStatus.DISCONNECTED })
        peerSessions[address] = session

        session.state = BleConnectionState.CONNECTING
        emitEvent(TransportEvent.ConnectionInitiated(address, targetNode.nodeName))
        emitLog(
            tag = "BLE-STATE",
            message = "Initiating BLE GATT connection to '${targetNode.nodeName}' [${targetNode.nodeId}] ($address). State: CONNECTING",
            level = LogLevel.INFO,
            nodeId = targetNode.nodeId
        )

        try {
            session.gatt = requireNotNull(session.device.connectGatt(context, false, gattClientCallback, BluetoothDevice.TRANSPORT_LE))
        } catch (e: Exception) {
            disconnectNode(address)
            emitEvent(TransportEvent.ErrorOccurred("Bluetooth connection could not start"))
            return "Bluetooth connection could not start. Try Connect again."
        }
        return "Connecting to ${targetNode.nodeName}…"
    }

    @SuppressLint("MissingPermission")
    @Synchronized override fun disconnectNode(nodeId: String) {
        val address = nodeToEndpointMap[nodeId] ?: peerSessions.values.find { it.nodeId == nodeId }?.address ?: nodeId
        val session = peerSessions.remove(address)?.also {
            val origin=Throwable().stackTrace.drop(1).take(4).joinToString(" <- ")
            it.close("local:disconnect origin=$origin")
            emitLog("BLE-WORKER", "event=close generation=${it.created} reason=${it.closedBy}")
        }
        if (session != null) {
            session.state = BleConnectionState.DISCONNECTING
            try {
                session.completion?.complete(BluetoothGatt.GATT_FAILURE)
                gattServer?.cancelConnection(session.device)
                session.gatt?.disconnect()
                session.gatt?.close()
            } catch (e: Exception) {
                Log.w(TAG, "Error disconnecting GATT client: ${e.message}")
            }
        }
        if (endpointToNodeMap.remove(address) != null && _isRunning.value) connectionPolicy.discovered(address)
        nodeToEndpointMap.entries.removeAll { it.value == address }

        emitLog(
            tag = "BLE-DISCONNECT",
            message = "Disconnected from BLE peer [$nodeId]. State: DISCONNECTED",
            level = LogLevel.INFO,
            nodeId = nodeId
        )
        emitEvent(TransportEvent.NodeDisconnected(session?.nodeId ?: nodeId, address))
    }

    /** Android can keep an ACL link alive across client close/reopen without another server connection callback.
     * MeshLink clients enable indications once per GATT session, before sending their fresh TLS ClientHello. */
    @SuppressLint("MissingPermission")
    @Synchronized private fun beginSubscription(device: BluetoothDevice): BlePeerSession? {
        val address = device.address
        if (!_isRunning.value || connectionPolicy.paused(address)) return null
        val old = peerSessions[address]
        if (old == null && peerSessions.size >= maxConnections) return null
        if (old?.outgoing == true && old.state != BleConnectionState.READY) {
            val peer = old.nodeId ?: return null
            val peerToken = if (peer.startsWith("discovered-")) peer.removePrefix("discovered-") else hex(token(peer))
            // Both phones dialed. Keep exactly the connection selected by discovery's role ordering.
            if (hex(token(localNode?.nodeId ?: return null)) < peerToken) return null
        }
        val session = BlePeerSession(device, address, isSubscribed = true,
            negotiatedMtu = old?.negotiatedMtu ?: 23, state = BleConnectionState.CHARACTERISTICS_READY)
        peerSessions[address] = session
        if (old != null) {
            old.close("local:cccd_subscription_replacement")
            emitLog("BLE-WORKER","event=replace old=${old.created} new=${session.created} original=${old.closedBy}")
            old.gatt?.close()
            endpointToNodeMap.remove(address)?.let { previous ->
                nodeToEndpointMap.remove(previous.nodeId, address)
                emitEvent(TransportEvent.NodeDisconnected(previous.nodeId, address))
            }
        }
        return session
    }

    private val gattClientCallback = object : BluetoothGattCallback() {
        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            peerSessions[gatt.device.address]?.takeIf { it.gatt === gatt }?.completion?.complete(status)
        }
        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            val session = peerSessions[gatt.device.address] ?: return
            if (session.gatt !== gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) sendHandshakeToPeer(session)
            else disconnectNode(session.nodeId ?: session.address)
        }
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int): Unit = synchronized(this@AndroidBleGattTransport) {
            val address = gatt.device.address
            val session = peerSessions[address] ?: run { gatt.close(); return }
            if (session.gatt !== gatt) { gatt.close(); return }

            if (newState == BluetoothProfile.STATE_CONNECTED) {
                session.state = BleConnectionState.GATT_CONNECTED
                emitLog(
                    tag = "BLE-STATE",
                    message = "GATT connected to peer [$address]. State: GATT_CONNECTED. Requesting MTU 512...",
                    level = LogLevel.SUCCESS
                )
                if (!gatt.requestMtu(512)) gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                session.completion?.complete(BluetoothGatt.GATT_FAILURE)
                session.gatt?.close()
                session.state = BleConnectionState.DISCONNECTED
                peerSessions.remove(address)?.close("remote:gatt_disconnect status=$status")
                val node = endpointToNodeMap.remove(address)
                val nodeId = node?.nodeId ?: session.nodeId ?: address
                nodeToEndpointMap.remove(nodeId, address)

                emitLog(
                    tag = "BLE-DISCONNECT",
                    message = "Disconnected from peer '${node?.nodeName ?: address}' [$nodeId]. State: DISCONNECTED",
                    level = LogLevel.WARNING,
                    nodeId = nodeId
                )
                if (node != null && _isRunning.value) connectionPolicy.discovered(address)
                emitEvent(TransportEvent.NodeDisconnected(nodeId, address))
            }
            Unit
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            val session = peerSessions[gatt.device.address]?.takeIf { it.gatt === gatt } ?: return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                if (mtu >= 23) session.negotiatedMtu = mtu
                emitLog(
                    tag = "BLE-MTU",
                    message = "Client negotiated MTU $mtu on [${gatt.device.address}] (Usable chunk payload: ${session.usableChunkSize} bytes)",
                    level = LogLevel.INFO
                )
            }
            session.state = BleConnectionState.SERVICE_DISCOVERY
            emitLog(tag = "BLE-STATE", message = "Discovering GATT services on [${gatt.device.address}]...", level = LogLevel.INFO)
            gatt.discoverServices()
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val address = gatt.device.address
            val session = peerSessions[address]?.takeIf { it.gatt === gatt } ?: return

            if (status != BluetoothGatt.GATT_SUCCESS) {
                disconnectNode(address)
                emitLog(tag = "BLE-ERROR", message = "Service discovery failed on peer [$address]", level = LogLevel.ERROR)
                return
            }

            val service = gatt.getService(SERVICE_UUID)
            if (service == null) {
                disconnectNode(address)
                emitLog(tag = "BLE-ERROR", message = "MeshLink service [$SERVICE_UUID] not found on peer [$address]", level = LogLevel.WARNING)
                return
            }

            session.state = BleConnectionState.CHARACTERISTICS_READY
            emitLog(tag = "BLE-STATE", message = "Discovered MeshLink Service on [$address]. State: CHARACTERISTICS_READY", level = LogLevel.SUCCESS)

            val tx = service.getCharacteristic(TX_CHAR_UUID)
            val rxChar = service.getCharacteristic(RX_CHAR_UUID)
            if (tx == null || tx.properties and BluetoothGattCharacteristic.PROPERTY_WRITE == 0 || rxChar == null || rxChar.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE == 0 || rxChar.getDescriptor(CCCD_UUID) == null) {
                emitEvent(TransportEvent.ErrorOccurred("Peer does not support MeshLink write/indication protocol"))
                disconnectNode(session.address); return
            }
            run {
                session.state = BleConnectionState.NOTIFICATIONS_ENABLING
                if (!gatt.setCharacteristicNotification(rxChar, true)) { disconnectNode(session.address); return }
                val descriptor = rxChar.getDescriptor(CCCD_UUID)
                if (descriptor != null) {
                    val accepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_INDICATION_VALUE) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        descriptor.value = BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                        @Suppress("DEPRECATION")
                        gatt.writeDescriptor(descriptor)
                    }
                    if (!accepted) { disconnectNode(address); return }
                    emitLog(tag = "BLE-NOTIFY", message = "Subscribed to RX notifications on peer [$address]. State: NOTIFICATIONS_ENABLING", level = LogLevel.SUCCESS)
                }
            }

            // HELLO starts only after successful CCCD write callback.
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: return
            val session = peerSessions[gatt.device.address]?.takeIf { it.gatt === gatt } ?: return
            handleIncomingRawChunk(value, session)
        }

        // For Android 13+ (API 33)
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            val session = peerSessions[gatt.device.address]?.takeIf { it.gatt === gatt } ?: return
            handleIncomingRawChunk(value, session)
        }
    }

    // =========================================================================
    // APPLICATION-LEVEL HELLO HANDSHAKE
    // =========================================================================
    @Synchronized private fun sendHandshakeToPeer(session: BlePeerSession) {
        if (session.worker != null || peerSessions[session.address] !== session) return
        val node = localNode ?: return
        session.state = BleConnectionState.HANDSHAKE_SENT
        session.worker = transportScope.launch {
            try {
                val engine = identity.engine(session.gatt != null, discoverParticipants = true)
                var peer: PeerCard? = null
                var helloPending = false
                val pipe = TlsPipe(engine, wire = { bytes ->
                    var offset = 0
                    while (offset < bytes.size) {
                        // Keep each reassembly within a few dozen ATT operations even at the minimum MTU.
                        val segmentSize = minOf(MeshLinkFrame.MAX_PAYLOAD_SIZE, (session.usableChunkSize - BleFragments.HEADER) * 24 - 6)
                        val end = minOf(bytes.size, offset + segmentSize)
                        val frame = MeshLinkFrame.encode(MeshLinkFrame.FRAME_TYPE_TLS, bytes.copyOfRange(offset, end))
                        check(sendFramedBytesToSession(session, frame))
                        offset = end
                    }
                }, authenticated = {
                    helloPending = true
                }, received = { bytes ->
                    if (session.state != BleConnectionState.READY) {
                        val hello = requireNotNull(BleHandshake.fromJson(bytes.toString(Charsets.UTF_8)))
                        val cert = engine.session.peerCertificates.first() as java.security.cert.X509Certificate
                        require(!connectionPolicy.paused(session.address, hex(token(hello.nodeId))))
                        require(demoTopology.permits(hello.nodeId))
                        val pin = identity.authenticateHello(hello, cert, identity.profile(localNode ?: node).profile.card, session.expectedPeerId)
                        peer = pin
                        synchronized(this@AndroidBleGattTransport) {
                            require(peerSessions[session.address] === session)
                            nodeToEndpointMap[pin.id]?.takeIf { it != session.address }?.let { stale ->
                                // The same pinned identity completed a new handshake on a rotated address.
                                disconnectNode(stale)
                            }
                            session.nodeId = pin.id
                            session.displayName = pin.name
                            val neighbor = Node(pin.id, session.displayName!!, status = NodeStatus.CONNECTED, endpointId = session.address)
                            endpointToNodeMap[session.address] = neighbor
                            nodeToEndpointMap[pin.id] = session.address
                            session.lastAuthenticatedRx = android.os.SystemClock.elapsedRealtime()
                            session.state = BleConnectionState.READY
                            rejectedEndpoints.value = rejectedEndpoints.value - session.address
                            connectionPolicy.ready(session.address)
                            emitEvent(TransportEvent.NodeConnected(neighbor))
                        }
                    } else {
                        val pin = requireNotNull(peer)
                        require(identity.linkCard(pin.id)?.sameKeys(pin) == true && demoTopology.permits(pin.id))
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - session.rateStart >= 1000) { session.rateStart = now; session.receivedCount = 0 }
                        require(++session.receivedCount <= 64) { "Peer packet rate exceeded" }
                        val packet = requireNotNull(JsonSerializer.bytesToPacket(bytes))
                        require(packet.sourceId.length in 1..80 && packet.messageId.length in 1..200 &&
                            packet.destinationId.length <= 80 && packet.routeHistory.size <= 32 && packet.returnPath.size <= 32)
                        if (packet.control != null) require(packet.sourceId == pin.id && packet.control.unreachable.size <= 64)
                        session.lastAuthenticatedRx = android.os.SystemClock.elapsedRealtime()
                        emitLog("CRC-PASS", "CRC and TLS verified from " + pin.id)
                        emitEvent(TransportEvent.PacketReceived(packet, session.address))
                    }
                })
                pipe.begin()
                while (true) {
                    val event = session.tlsEvents.receive()
                    require(!BleConnectionPolicy.sessionExpired(android.os.SystemClock.elapsedRealtime() - session.created,
                        session.state == BleConnectionState.READY)) { "Session expired" }
                    when (event) {
                        is TlsEvent.Incoming -> pipe.receive(event.bytes)
                        is TlsEvent.Outgoing -> {
                            session.queueBudget.release(event.packet.control != null || event.packet.ackFor != null)
                            emitLog("BLE-QUEUE", "event=dequeue packet=${event.packet.messageId} depth=${session.queueBudget.depth()} writeOutstanding=${session.completion != null}")
                            require(peer?.let { identity.linkCard(it.id)?.sameKeys(it) == true } == true)
                            pipe.send(JsonSerializer.packetToBytes(event.packet))
                            emitEvent(TransportEvent.PacketSent(event.packet, session.address))
                        }
                    }
                    if (helloPending) {
                        helloPending = false
                        val current = localNode ?: node
                        pipe.send(BleHandshake.toJson(BleHandshake(protocolVersion = 2,
                            nodeId = current.nodeId, displayName = current.nodeName, profile = identity.profile(current).export())).toByteArray())
                    }
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                emitLog("BLE-WORKER", "event=exit generation=${session.created} category=${if (cancel is kotlinx.coroutines.TimeoutCancellationException) "timeout" else "canceled"} original=${session.closedBy ?: "worker_or_parent_cancellation"} depth=${session.queueBudget.depth()}", LogLevel.WARNING)
                throw cancel
            }
            catch (e: Exception) {
                reject(session.address)
                emitLog("SECURITY", "session=${session.created} peer=${session.nodeId} exception=${e.javaClass.simpleName} at ${e.stackTrace.take(8).joinToString(" <- ")}", LogLevel.WARNING)
                if (peerSessions[session.address] === session) disconnectNode(session.address)
            } finally {
                // A dead TLS worker must never leave a READY session accepting new packets.
                if (peerSessions[session.address] === session) disconnectNode(session.address)
            }
        }
    }

    override fun sendPacket(packet: MessagePacket, targetEndpointId: String): Boolean {
        val endpoint = nodeToEndpointMap[targetEndpointId] ?: targetEndpointId
        val session = peerSessions[endpoint] ?: return false
        if (session.state != BleConnectionState.READY || !demoTopology.permits(session.nodeId.orEmpty())) return false
        if (session.worker?.isActive != true) {
            emitLog("BLE-QUEUE", "event=reject packet=${packet.messageId} category=worker_inactive", LogLevel.WARNING)
            disconnectNode(session.address)
            return false
        }
        val priority = packet.control != null || packet.ackFor != null
        if (!session.queueBudget.acquire(priority)) {
            emitLog("BLE-QUEUE", "event=reject packet=${packet.messageId} category=backpressure priority=$priority depth=${session.queueBudget.depth()}")
            return false
        }
        val accepted = session.tlsEvents.offer(TlsEvent.Outgoing(packet))
        if (!accepted) session.queueBudget.release(priority)
        emitLog("BLE-QUEUE", "event=admit packet=${packet.messageId} accepted=$accepted priority=$priority depth=${session.queueBudget.depth()} writeOutstanding=${session.completion != null}")
        return accepted
    }

    override fun broadcastPacket(packet: MessagePacket, excludeEndpointIds: Set<String>): Int {
        return peerSessions.values.count { it.state == BleConnectionState.READY && it.address !in excludeEndpointIds && sendPacket(packet, it.address) }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private suspend fun sendFramedBytesToSession(session: BlePeerSession, data: ByteArray): Boolean {
        return try {
            session.txMutex.withLock {
                check(_isRunning.value && peerSessions[session.address] === session) { "Stale connection session" }
                val fragments = BleFragments.split(data, session.usableChunkSize, transferId.incrementAndGet())
                for (chunk in fragments) {
                    suspend fun operation() {
                        val completion = CompletableDeferred<Int>()
                        session.completion = completion
                        session.writeStarted = android.os.SystemClock.elapsedRealtime()
                        emitLog("BLE-WRITE", "event=start bytes=${chunk.size} depth=${session.queueBudget.depth()}")
                        try {
                            val gatt = session.gatt
                            val accepted = if (gatt != null) {
                                val characteristic = gatt.getService(SERVICE_UUID)?.getCharacteristic(TX_CHAR_UUID) ?: error("Missing TX characteristic")
                                if (Build.VERSION.SDK_INT >= 33) gatt.writeCharacteristic(characteristic, chunk, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
                                else {
                                    characteristic.value = chunk
                                    characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                                    gatt.writeCharacteristic(characteristic)
                                }
                            } else {
                                check(session.isSubscribed) { "Peer has not subscribed" }
                                val server = gattServer ?: error("GATT server closed")
                                val characteristic = server.getService(SERVICE_UUID)?.getCharacteristic(RX_CHAR_UUID) ?: error("Missing RX characteristic")
                                if (Build.VERSION.SDK_INT >= 33) server.notifyCharacteristicChanged(session.device, characteristic, true, chunk) == BluetoothStatusCodes.SUCCESS
                                else { characteristic.value = chunk; server.notifyCharacteristicChanged(session.device, characteristic, true) }
                            }
                            check(accepted) { "GATT operation rejected" }
                            check(awaitGattWrite(completion) == BluetoothGatt.GATT_SUCCESS) { "GATT operation failed" }
                        } finally { session.completion = null; session.writeStarted = null; emitLog("BLE-WRITE", "event=release completed=${completion.isCompleted} depth=${session.queueBudget.depth()}") }
                    }
                    if (session.gatt == null) serverTxMutex.withLock { operation() } else operation()
                }
                emitLog("BLE-TX", "Completed ${fragments.size} fragments; next-hop ATT receipt, not final delivery")
            }
            true
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) throw e
            emitEvent(TransportEvent.ErrorOccurred("BLE transfer failed: ${e.message}"))
            if (peerSessions[session.address] === session) disconnectNode(session.address)
            false
        }
    }

    // =========================================================================
    // INBOUND REASSEMBLY & CRC VERIFICATION PIPELINE
    // =========================================================================
    @Synchronized private fun handleIncomingRawChunk(chunk: ByteArray, session: BlePeerSession) {
        if (peerSessions[session.address] !== session || session.closedBy != null) return
        val bytes = try { session.reassembler.accept(chunk) } catch (e: IllegalArgumentException) {
            emitLog("FRAGMENT", "category=invalid_fragment session=${session.created}; closing TLS stream", LogLevel.WARNING); disconnectNode(session.address); return
        } catch (e: IllegalStateException) {
            emitLog("FRAGMENT", "category=lost_frame session=${session.created}; closing TLS stream", LogLevel.WARNING); disconnectNode(session.address); return
        } ?: return
        val result = MeshLinkFrame.decode(bytes)
        if (result !is MeshLinkFrame.FrameResult.Success || result.frameType != MeshLinkFrame.FRAME_TYPE_TLS) {
            if (result !is MeshLinkFrame.FrameResult.CrcError) reject(session.address)
            emitLog("BLE-REJECT", if (result is MeshLinkFrame.FrameResult.CrcError) "CRC FAIL: discarded before TLS and routing"
                else "Incompatible frame: MeshLink secure protocol 2 required", LogLevel.WARNING)
            disconnectNode(session.address)
            return
        }
        sendHandshakeToPeer(session)
        if (!session.tlsEvents.offer(TlsEvent.Incoming(result.payload))) disconnectNode(session.address)
    }

    // =========================================================================
    // LOGGING
    // =========================================================================
    private fun emitLog(
        tag: String,
        message: String,
        level: LogLevel = LogLevel.INFO,
        packetSummary: String? = null,
        nodeId: String? = null
    ) {
        val entry = NetworkLogEntry(
            tag = tag,
            message = message,
            level = level,
            packetSummary = packetSummary,
            relatedNodeId = nodeId
        )
        // Logcat is intentionally separate from the lossless routing-event pipeline.
        Log.i(TAG, "${entry.tag}: $message")
        _diagnostics.tryEmit(entry)
    }

    private fun emitEvent(event: TransportEvent) {
        if (!criticalEvents.trySend(event).isSuccess) {
            Log.e(TAG, "event=critical_overflow category=${event.javaClass.simpleName}; stopping Mesh to avoid stale routing state")
            // Bounded fail-closed behavior, never silently lose an ACK/disconnect while claiming READY.
            if (_isRunning.value) stop()
        }
    }
}
