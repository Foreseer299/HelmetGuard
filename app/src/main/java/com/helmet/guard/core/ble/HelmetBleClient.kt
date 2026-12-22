package com.helmet.guard.core.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.helmet.guard.core.audio.AudioCapabilities
import com.helmet.guard.core.audio.AudioTransport
import com.helmet.guard.core.audio.AudioStatus
import com.helmet.guard.core.audio.HelmetAudioProtocol
import com.helmet.guard.domain.ConnectionPhase
import com.helmet.guard.domain.ConnectionState
import com.helmet.guard.domain.HelmetDevice
import com.helmet.guard.domain.TelemetrySample
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger

class HelmetBleClient(private val context: Context) : AudioTransport {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? get() = manager?.adapter
    private val telemetryDecoder = FrameStreamDecoder()
    private val eventDecoder = FrameStreamDecoder()

    private val _state = MutableStateFlow(ConnectionState())
    val state: StateFlow<ConnectionState> = _state.asStateFlow()
    private val _devices = MutableStateFlow<List<HelmetDevice>>(emptyList())
    val devices: StateFlow<List<HelmetDevice>> = _devices.asStateFlow()
    private val _telemetry = MutableSharedFlow<TelemetrySample>(extraBufferCapacity = 128)
    val telemetry: SharedFlow<TelemetrySample> = _telemetry.asSharedFlow()
    private val _hardwareIncidents = MutableSharedFlow<HardwareIncident>(extraBufferCapacity = 8)
    val hardwareIncidents: SharedFlow<HardwareIncident> = _hardwareIncidents.asSharedFlow()
    private val _buttonEvents = MutableSharedFlow<HelmetButton>(extraBufferCapacity = 8)
    val buttonEvents: SharedFlow<HelmetButton> = _buttonEvents.asSharedFlow()
    private val _packetLoss = MutableStateFlow(0L)
    val packetLoss: StateFlow<Long> = _packetLoss.asStateFlow()
    private val _audioCapabilities = MutableStateFlow<AudioCapabilities?>(null)
    val audioCapabilities: StateFlow<AudioCapabilities?> = _audioCapabilities.asStateFlow()
    private val _audioStatuses = MutableSharedFlow<AudioStatus>(extraBufferCapacity = 64)
    override val audioStatuses: SharedFlow<AudioStatus> = _audioStatuses.asSharedFlow()

    @Volatile private var gatt: BluetoothGatt? = null
    private var connectionTimeout: Job? = null
    @Volatile private var connectedElapsedMs = 0L
    private var targetAddress: String? = null
    private var explicitDisconnect = false
    private var reconnectAttempt = 0
    private var reconnectJob: Job? = null
    private var scanStopJob: Job? = null
    @Volatile private var scannerRunning = false
    private val sequenceTracker = PacketSequenceTracker()
    private val commandSequence = AtomicInteger(0)
    private val progress = GattProgress()

    private enum class OperationKind { URGENT_SAFETY, CONTROL, AUDIO }
    private data class QueuedOperation(val kind: OperationKind, val target: GattTarget, val action: () -> Boolean)
    private val operations = ArrayDeque<QueuedOperation>()
    private val operationGeneration = OperationGeneration()
    private var operationTimeout: Job? = null
    @Volatile private var latestPowerHeartbeat: PowerHeartbeatSnapshot? = null

    private val incompatibleAddresses = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val failedAutoAttachAddresses = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    @Volatile private var currentAttemptAutoAttached = false
    val isExplicitlyDisconnected: Boolean get() = explicitDisconnect

    init {
        scope.launch {
            while (isActive) {
                delay(1_500)
                if (!isBluetoothEnabled()) {
                    if (gatt != null) disconnect()
                    if (_devices.value.isNotEmpty()) _devices.value = emptyList()
                    if (_state.value.phase != ConnectionPhase.BLUETOOTH_OFF) {
                        _state.value = _state.value.copy(phase = ConnectionPhase.BLUETOOTH_OFF, message = "手机蓝牙未开启")
                    }
                    continue
                }
                if (_state.value.phase == ConnectionPhase.BLUETOOTH_OFF) {
                    _state.value = _state.value.copy(
                        phase = if (targetAddress == null) ConnectionPhase.UNBOUND else ConnectionPhase.DISCONNECTED,
                        message = if (targetAddress == null) "未绑定头盔" else "已断开"
                    )
                }
                if (gatt != null && !hasConnectPermission()) {
                    disconnect()
                    _state.value = _state.value.copy(phase = ConnectionPhase.PERMISSION_REQUIRED, message = "蓝牙权限已被关闭，请重新授权后连接")
                    continue
                }
                val current = _state.value
                if (current.phase == ConnectionPhase.READY && connectedElapsedMs > 0 &&
                    SystemClock.elapsedRealtime() - maxOf(current.lastPacketElapsedMs, connectedElapsedMs) > 3_000
                ) {
                    _state.value = current.copy(phase = ConnectionPhase.STALE, message = "连接存在，但传感器数据已中断")
                } else if (gatt == null && !scannerRunning && !explicitDisconnect &&
                    current.phase in setOf(ConnectionPhase.UNBOUND, ConnectionPhase.DISCONNECTED)
                ) {
                    findSystemConnectedHelmet(targetAddress)?.let { helmet ->
                        connect(helmet.address, helmet.name, autoAttachedFromSystem = true)
                    }
                }
            }
        }
    }

    fun isBluetoothEnabled(): Boolean = runCatching { adapter?.isEnabled == true }.getOrDefault(false)

    fun hasConnectPermission(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    } else true

    fun hasPermissions(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
            hasConnectPermission()
    } else {
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    /** Only returns a Hel* / bound helmet that Android reports as actively connected RIGHT NOW (never offline pairing history). */
    @SuppressLint("MissingPermission")
    fun findSystemConnectedHelmet(preferredAddress: String? = targetAddress): HelmetDevice? {
        if (!hasConnectPermission() || !isBluetoothEnabled()) return null
        val btAdapter = adapter ?: return null
        val gattDevices = runCatching { manager?.getConnectedDevices(BluetoothProfile.GATT).orEmpty() }.getOrDefault(emptyList())
        val bondedConnected = runCatching {
            btAdapter.bondedDevices.orEmpty().filter { it.isSystemConnectedOrNull() == true }
        }.getOrDefault(emptyList())
        val activeAddresses = (gattDevices + bondedConnected).map { it.address }.toSet()
        // If a previously failed device actually disconnects in OS, allow re-detecting when it reconnects later.
        failedAutoAttachAddresses.retainAll(activeAddresses)
        val activeCandidates = (gattDevices + bondedConnected)
            .distinctBy { it.address }
            .filter { runCatching { it.type }.getOrDefault(BluetoothDevice.DEVICE_TYPE_UNKNOWN) != BluetoothDevice.DEVICE_TYPE_CLASSIC }
            .filterNot { it.address in incompatibleAddresses || it.address in failedAutoAttachAddresses }
        val matched = activeCandidates.firstOrNull {
            !preferredAddress.isNullOrBlank() && it.address.equals(preferredAddress, ignoreCase = true)
        } ?: activeCandidates.firstOrNull {
            HelmetProtocol.matchesHelmetName(runCatching { it.name }.getOrNull())
        } ?: return null
        val name = runCatching { matched.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: HelmetProtocol.DEVICE_PREFIX
        return HelmetDevice(
            name = name,
            address = matched.address,
            lastSeenMs = System.currentTimeMillis(),
            isCompatible = true,
            isConnectable = true
        )
    }

    /** Returns only actively system-connected Hel* devices when Bluetooth is ON (never offline paired history). */
    @SuppressLint("MissingPermission")
    fun activeSystemConnectedHelmets(): List<HelmetDevice> {
        if (!hasConnectPermission() || !isBluetoothEnabled()) return emptyList()
        val btAdapter = adapter ?: return emptyList()
        val gattDevices = runCatching { manager?.getConnectedDevices(BluetoothProfile.GATT).orEmpty() }.getOrDefault(emptyList())
        val bondedConnected = runCatching {
            btAdapter.bondedDevices.orEmpty().filter { it.isSystemConnectedOrNull() == true }
        }.getOrDefault(emptyList())
        return (gattDevices + bondedConnected)
            .distinctBy { it.address }
            .filter { runCatching { it.type }.getOrDefault(BluetoothDevice.DEVICE_TYPE_UNKNOWN) != BluetoothDevice.DEVICE_TYPE_CLASSIC }
            .mapNotNull { dev ->
                val rawName = runCatching { dev.name }.getOrNull()
                val isTarget = !targetAddress.isNullOrBlank() && dev.address.equals(targetAddress, ignoreCase = true)
                if (!HelmetProtocol.matchesHelmetName(rawName) && !isTarget) return@mapNotNull null
                HelmetDevice(
                    name = rawName?.takeIf { it.isNotBlank() } ?: HelmetProtocol.DEVICE_PREFIX,
                    address = dev.address,
                    rssi = -45,
                    lastSeenMs = System.currentTimeMillis(),
                    isCompatible = dev.address !in incompatibleAddresses,
                    isConnectable = true
                )
            }
    }

    private fun BluetoothDevice.isSystemConnectedOrNull(): Boolean? = runCatching {
        javaClass.getMethod("isConnected").invoke(this) as? Boolean
    }.getOrNull()

    @SuppressLint("MissingPermission")
    fun startScan() {
        if (gatt != null) {
            _state.value = _state.value.copy(message = "请先断开当前头盔，再扫描其他设备")
            return
        }
        reconnectJob?.cancel()
        if (!hasPermissions()) {
            _state.value = _state.value.copy(phase = ConnectionPhase.PERMISSION_REQUIRED, message = "需要附近设备权限")
            return
        }
        val bluetoothAdapter = adapter
        if (bluetoothAdapter == null || !runCatching { bluetoothAdapter.isEnabled }.getOrDefault(false)) {
            _state.value = _state.value.copy(phase = ConnectionPhase.BLUETOOTH_OFF, message = "请开启蓝牙")
            return
        }
        val scanner = runCatching { bluetoothAdapter.bluetoothLeScanner }.getOrNull() ?: run {
            _state.value = _state.value.copy(phase = ConnectionPhase.ERROR, message = "系统蓝牙扫描器不可用，请关闭再开启蓝牙")
            return
        }
        // A second startScan with the same callback returns ALREADY_STARTED on several ROMs.
        if (scannerRunning) runCatching { scanner.stopScan(scanCallback) }
        scannerRunning = false
        failedAutoAttachAddresses.clear()
        val seeded = activeSystemConnectedHelmets()
        _devices.value = seeded
        findSystemConnectedHelmet(targetAddress)?.let { connectedHelmet ->
            connect(connectedHelmet.address, connectedHelmet.name, autoAttachedFromSystem = true)
            return
        }
        _state.value = _state.value.copy(phase = ConnectionPhase.SCANNING, message = "正在搜索附近 BLE 设备（12 秒）")
        runCatching {
            scannerRunning = true
            scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCallback)
        }.onFailure {
            scannerRunning = false
            _state.value = _state.value.copy(phase = ConnectionPhase.ERROR, message = "无法开始扫描：${it.message ?: "系统拒绝"}")
            return
        }
        scanStopJob?.cancel()
        scanStopJob = scope.launch { delay(12_000); stopScan() }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        if (scannerRunning) runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
        scannerRunning = false
        scanStopJob?.cancel()
        scanStopJob = null
        if (_state.value.phase == ConnectionPhase.SCANNING) {
            val count = _devices.value.size
            _state.value = _state.value.copy(
                phase = if (targetAddress == null) ConnectionPhase.UNBOUND else ConnectionPhase.DISCONNECTED,
                message = if (count == 0) "未发现设备：请靠近头盔并确认固件正在广播" else "扫描结束，共发现 $count 台 BLE 设备"
            )
        }
    }

    @SuppressLint("MissingPermission")
    fun connect(address: String, fallbackName: String? = null, autoAttachedFromSystem: Boolean = false) {
        synchronized(operations) {
        if (!hasConnectPermission()) {
            _state.value = _state.value.copy(phase = ConnectionPhase.PERMISSION_REQUIRED, message = "缺少蓝牙权限")
            return
        }
        val bluetoothAdapter = adapter
        if (bluetoothAdapter == null || !runCatching { bluetoothAdapter.isEnabled }.getOrDefault(false)) {
            _state.value = _state.value.copy(phase = ConnectionPhase.BLUETOOTH_OFF, message = "蓝牙未开启")
            return
        }
        val device = runCatching { bluetoothAdapter.getRemoteDevice(address) }.getOrNull() ?: run {
            _state.value = _state.value.copy(phase = ConnectionPhase.ERROR, message = "设备地址无效")
            return
        }
        if (!autoAttachedFromSystem) {
            incompatibleAddresses.remove(address)
            failedAutoAttachAddresses.remove(address)
        }
        currentAttemptAutoAttached = autoAttachedFromSystem
        stopScan()
        explicitDisconnect = false
        targetAddress = address
        reconnectJob?.cancel()
        clearOperations()
        closeCurrentGatt()
        telemetryDecoder.reset()
        eventDecoder.reset()
        latestPowerHeartbeat = null
        _audioCapabilities.value = null
        sequenceTracker.resetConnection()
        val resolvedName = runCatching { device.name }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: fallbackName?.takeIf { it.isNotBlank() }
            ?: "HelmetGuard"
        val connectingMessage = if (autoAttachedFromSystem) "已识别系统蓝牙 $resolvedName，正在同步头盔数据" else "正在连接 $resolvedName"
        _state.value = ConnectionState(ConnectionPhase.CONNECTING, HelmetDevice(resolvedName, address), message = connectingMessage)
        gatt = runCatching { device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE) }.getOrNull()
        val active = gatt
        if (active == null) {
            _state.value = _state.value.copy(phase = if (hasConnectPermission()) ConnectionPhase.ERROR else ConnectionPhase.PERMISSION_REQUIRED,
                message = "系统未能建立蓝牙连接，请检查权限和蓝牙开关后重试")
            return
        }
        // Some OEM stacks never call back on failed connection/MTU/service discovery.
        connectionTimeout = scope.watchConnection(active, operations, { gatt }, { _state.value.phase }, autoAttachedFromSystem) {
            if (currentAttemptAutoAttached) {
                failedAutoAttachAddresses.add(address)
                stopAutoAttachCleanly("未检测到头盔在线，请开启头盔后扫描连接")
            } else {
                failAndReconnect("连接准备超时，正在重新连接头盔")
            }
        }
    }
    }

    @SuppressLint("MissingPermission")
    fun disconnect(forgetTarget: Boolean = false) {
        synchronized(operations) {
        explicitDisconnect = true
        stopScan()
        reconnectJob?.cancel()
        clearOperations()
        runCatching { gatt?.disconnect() }
        closeCurrentGatt()
        _audioCapabilities.value = null
        if (forgetTarget) targetAddress = null
        _state.value = ConnectionState(
            phase = if (targetAddress == null) ConnectionPhase.UNBOUND else ConnectionPhase.DISCONNECTED,
            device = _state.value.device,
            message = if (forgetTarget) "未绑定头盔" else "已断开"
        )
    }
    }

    fun reconnect(address: String? = targetAddress) {
        if (!address.isNullOrBlank() && _state.value.phase !in setOf(ConnectionPhase.CONNECTING, ConnectionPhase.NEGOTIATING, ConnectionPhase.DISCOVERING, ConnectionPhase.SUBSCRIBING, ConnectionPhase.READY)) {
            connect(address)
        }
    }

    @SuppressLint("MissingPermission")
    fun sendCommand(command: Byte, eventId: Long = 0, argument: Int = 0): Boolean {
        if (!hasConnectPermission()) return false
        val active = gatt ?: return false
        val service = active.getService(HelmetProtocol.SERVICE_UUID) ?: return false
        val characteristic = service.getCharacteristic(HelmetProtocol.COMMAND_UUID) ?: return false
        val bytes = HelmetFrameCodec.command(command, eventId, argument, commandSequence.getAndIncrement())
        val kind = if (command == HelmetProtocol.CMD_ACK_INCIDENT || command == HelmetProtocol.CMD_CANCEL) {
            OperationKind.URGENT_SAFETY
        } else OperationKind.CONTROL
        return enqueueOperation(active, GattTarget(GattAction.WRITE, characteristic.uuid, characteristic.instanceId), kind) {
            if (active !== gatt) return@enqueueOperation false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                active.writeCharacteristic(characteristic, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                characteristic.value = bytes
                @Suppress("DEPRECATION")
                active.writeCharacteristic(characteristic)
            }
        }
    }

    fun findHelmet(seconds: Int = 5) = sendCommand(HelmetProtocol.CMD_FIND, argument = seconds.coerceIn(1, 30))
    fun calibrate() = sendCommand(HelmetProtocol.CMD_CALIBRATE)
    fun syncTime() = sendCommand(HelmetProtocol.CMD_SYNC_TIME, System.currentTimeMillis() / 1_000)
    fun acknowledge(eventId: Long) = sendCommand(HelmetProtocol.CMD_ACK_INCIDENT, eventId)
    fun cancelAlarm(eventId: Long) = sendCommand(HelmetProtocol.CMD_CANCEL, eventId)

    @SuppressLint("MissingPermission")
    fun requestAudioCapabilities(): Boolean {
        val active = gatt ?: return false
        val characteristic = active.getService(HelmetAudioProtocol.SERVICE_UUID)
            ?.getCharacteristic(HelmetAudioProtocol.CAPABILITIES_UUID) ?: return false
        return enqueueOperation(active, GattTarget(GattAction.READ, characteristic.uuid, characteristic.instanceId), OperationKind.AUDIO) {
            active === gatt && active.readCharacteristic(characteristic)
        }
    }

    override fun openAudioSession(sessionId: Long): Boolean =
        sendAudioControl(HelmetAudioProtocol.OP_OPEN_SESSION, sessionId, 0, ByteArray(0), OperationKind.AUDIO)

    override fun queryAudioStatus(sessionId: Long, audioId: Long): Boolean =
        sendAudioControl(HelmetAudioProtocol.OP_QUERY_STATUS, sessionId, audioId, ByteArray(0), OperationKind.AUDIO)

    override fun startAudio(sessionId: Long, audioId: Long, payload: ByteArray): Boolean =
        sendAudioControl(HelmetAudioProtocol.OP_START_AUDIO, sessionId, audioId, payload, OperationKind.AUDIO)

    override fun abortAudio(sessionId: Long, audioId: Long): Boolean {
        removePendingAudioOperations()
        return sendAudioControl(HelmetAudioProtocol.OP_ABORT_AUDIO, sessionId, audioId, ByteArray(0), OperationKind.URGENT_SAFETY)
    }

    fun abortAudioForIncident(): Boolean = abortAudio(0, 0)

    @SuppressLint("MissingPermission")
    override fun writeAudioPacket(packet: ByteArray): Boolean {
        val active = gatt ?: return false
        val characteristic = active.getService(HelmetAudioProtocol.SERVICE_UUID)
            ?.getCharacteristic(HelmetAudioProtocol.DATA_UUID) ?: return false
        val mtu = _state.value.mtu ?: 23
        if (packet.size > mtu - 3) return false
        return enqueueOperation(active, GattTarget(GattAction.WRITE, characteristic.uuid, characteristic.instanceId), OperationKind.AUDIO) {
            if (active !== gatt) return@enqueueOperation false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                active.writeCharacteristic(characteristic, packet, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION") characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                @Suppress("DEPRECATION") characteristic.value = packet
                @Suppress("DEPRECATION") active.writeCharacteristic(characteristic)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun sendAudioControl(
        opcode: Int,
        sessionId: Long,
        audioId: Long,
        payload: ByteArray,
        kind: OperationKind
    ): Boolean {
        val active = gatt ?: return false
        val characteristic = active.getService(HelmetAudioProtocol.SERVICE_UUID)
            ?.getCharacteristic(HelmetAudioProtocol.CONTROL_UUID) ?: return false
        val bytes = HelmetAudioProtocol.encodeControl(opcode, sessionId, audioId, payload)
        return enqueueOperation(active, GattTarget(GattAction.WRITE, characteristic.uuid, characteristic.instanceId), kind) {
            if (active !== gatt) return@enqueueOperation false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                active.writeCharacteristic(characteristic, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION") characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION") characteristic.value = bytes
                @Suppress("DEPRECATION") active.writeCharacteristic(characteristic)
            }
        }
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!scannerRunning || !hasPermissions()) return
            val record = result.scanRecord
            val advertisedName = runCatching { result.device.name }.getOrNull() ?: record?.deviceName
            val advertisesService = record?.serviceUuids?.contains(ParcelUuid(HelmetProtocol.SERVICE_UUID)) == true
            val matchesName = HelmetProtocol.matchesHelmetName(advertisedName)
            val compatible = advertisesService || matchesName
            val name = advertisedName?.takeIf { it.isNotBlank() }
                ?: if (compatible) "HelmetGuard（未命名）" else "未命名 BLE 设备"
            val item = HelmetDevice(
                name = name,
                address = result.device.address,
                rssi = result.rssi,
                lastSeenMs = System.currentTimeMillis(),
                isCompatible = compatible,
                isConnectable = result.isConnectable
            )
            // Show compatible helmets first, but retain other nearby BLE devices so users can
            // diagnose firmware names/advertisements instead of seeing an unexplained empty list.
            _devices.value = (_devices.value.filterNot { it.address == item.address } + item)
                .sortedWith(compareByDescending<HelmetDevice> { it.isCompatible }.thenByDescending { it.rssi ?: -127 })
                .take(60)
        }

        override fun onScanFailed(errorCode: Int) {
            if (!scannerRunning || gatt != null) return
            scannerRunning = false
            val reason = when (errorCode) {
                ScanCallback.SCAN_FAILED_ALREADY_STARTED -> "扫描已经在运行"
                ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> "系统无法注册扫描器，请重启蓝牙"
                ScanCallback.SCAN_FAILED_INTERNAL_ERROR -> "蓝牙系统内部错误，请关闭再开启蓝牙"
                ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED -> "该手机不支持当前 BLE 扫描模式"
                else -> "错误码 $errorCode"
            }
            _state.value = _state.value.copy(phase = ConnectionPhase.ERROR, message = "蓝牙扫描失败：$reason")
        }
    }

    // Validate ownership and consume callback state under the same lock as disconnect/timeout.
    private val callback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(callbackGatt: BluetoothGatt, status: Int, newState: Int): Unit = synchronized(operations) {
            if (callbackGatt !== gatt) {
                runCatching { callbackGatt.close() }
                return
            }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                handleDisconnect(callbackGatt, "GATT 错误：$status")
                return
            }
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    if (_state.value.phase != ConnectionPhase.CONNECTING) return
                    _state.value = _state.value.copy(phase = ConnectionPhase.NEGOTIATING, message = "正在协商通信参数")
                    if (!runCatching { callbackGatt.requestMtu(HelmetProtocol.DESIRED_MTU) }.getOrDefault(false)) {
                        _state.value = _state.value.copy(mtu = 23)
                        discover(callbackGatt)
                    } else {
                        // When attaching to a BLE link already established in Android System Settings,
                        // some OEM stacks suppress duplicate MTU callbacks; fall back to service discovery.
                        scope.launch {
                            delay(1_500)
                            synchronized(operations) {
                                if (callbackGatt === gatt && _state.value.phase == ConnectionPhase.NEGOTIATING) {
                                    discover(callbackGatt)
                                }
                            }
                        }
                    }
                }
                BluetoothProfile.STATE_DISCONNECTED -> handleDisconnect(callbackGatt, "头盔连接已断开")
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(callbackGatt: BluetoothGatt, mtu: Int, status: Int): Unit = synchronized(operations) {
            if (callbackGatt !== gatt) return
            val negotiating = _state.value.phase == ConnectionPhase.NEGOTIATING
            _state.value = _state.value.copy(mtu = if (status == BluetoothGatt.GATT_SUCCESS) mtu else 23)
            if (negotiating) discover(callbackGatt)
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(callbackGatt: BluetoothGatt, status: Int): Unit = synchronized(operations) {
            if (callbackGatt !== gatt || _state.value.phase != ConnectionPhase.DISCOVERING) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failAndReconnect("服务发现失败：$status")
                return
            }
            val service = callbackGatt.getService(HelmetProtocol.SERVICE_UUID)
            val telemetry = service?.getCharacteristic(HelmetProtocol.TELEMETRY_UUID)
            val events = service?.getCharacteristic(HelmetProtocol.EVENT_UUID)
            if (service == null || telemetry == null || events == null || service.getCharacteristic(HelmetProtocol.COMMAND_UUID) == null) {
                callbackGatt.device?.address?.let { incompatibleAddresses.add(it) }
                failWithoutReconnect("该蓝牙设备未包含头盔传感器服务（FFF0–FFF3）")
                return
            }
            val audioService = callbackGatt.getService(HelmetAudioProtocol.SERVICE_UUID)
            val audioStatus = audioService?.getCharacteristic(HelmetAudioProtocol.STATUS_UUID)
            val audioComplete = audioService?.getCharacteristic(HelmetAudioProtocol.CAPABILITIES_UUID) != null &&
                audioService.getCharacteristic(HelmetAudioProtocol.CONTROL_UUID) != null &&
                audioService.getCharacteristic(HelmetAudioProtocol.DATA_UUID) != null && audioStatus != null
            progress.requireSubscriptions(buildSet {
                add(telemetry.uuid)
                add(events.uuid)
                if (audioComplete) add(HelmetAudioProtocol.STATUS_UUID)
            })
            _state.value = _state.value.copy(phase = ConnectionPhase.SUBSCRIBING, subscribedCharacteristics = 0, message = "正在订阅安全数据")
            enableNotification(callbackGatt, telemetry)
            enableNotification(callbackGatt, events)
            if (audioComplete) enableNotification(callbackGatt, audioStatus!!)
        }

        override fun onDescriptorWrite(callbackGatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int): Unit = synchronized(operations) {
            if (callbackGatt !== gatt || _state.value.phase != ConnectionPhase.SUBSCRIBING) return
            val owner = descriptor.characteristic ?: return
            val target = GattTarget(GattAction.SUBSCRIBE, owner.uuid, owner.instanceId, descriptor.uuid)
            completeOperation(target, status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicWrite(callbackGatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int): Unit = synchronized(operations) {
            if (callbackGatt !== gatt) return
            completeOperation(GattTarget(GattAction.WRITE, characteristic.uuid, characteristic.instanceId), status == BluetoothGatt.GATT_SUCCESS)
        }

        @Deprecated("Deprecated by Android")
        override fun onCharacteristicRead(callbackGatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int): Unit = synchronized(operations) {
            if (callbackGatt !== gatt) return
            @Suppress("DEPRECATION") handleCharacteristicRead(characteristic, characteristic.value, status)
        }

        override fun onCharacteristicRead(
            callbackGatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ): Unit = synchronized(operations) {
            if (callbackGatt !== gatt) return
            handleCharacteristicRead(characteristic, value, status)
        }

        @Deprecated("Deprecated by Android")
        override fun onCharacteristicChanged(callbackGatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic): Unit = synchronized(operations) {
            if (callbackGatt === gatt) @Suppress("DEPRECATION") handleBytes(characteristic, characteristic.value)
        }

        override fun onCharacteristicChanged(callbackGatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray): Unit = synchronized(operations) {
            if (callbackGatt === gatt) handleBytes(characteristic, value)
        }
    }

    @SuppressLint("MissingPermission")
    private fun discover(active: BluetoothGatt) {
        if (active !== gatt) return
        _state.value = _state.value.copy(phase = ConnectionPhase.DISCOVERING, message = "正在发现头盔服务")
        if (!runCatching { active.discoverServices() }.getOrDefault(false)) failAndReconnect("无法启动服务发现，请检查蓝牙权限")
    }

    @SuppressLint("MissingPermission")
    private fun enableNotification(active: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        enqueueOperation(active, GattTarget(GattAction.SUBSCRIBE, characteristic.uuid, characteristic.instanceId, HelmetProtocol.CCCD_UUID)) {
            if (active !== gatt || !active.setCharacteristicNotification(characteristic, true)) return@enqueueOperation false
            val descriptor = characteristic.getDescriptor(HelmetProtocol.CCCD_UUID) ?: return@enqueueOperation false
            val value = if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) {
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            } else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) active.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
            else {
                @Suppress("DEPRECATION") descriptor.value = value
                @Suppress("DEPRECATION") active.writeDescriptor(descriptor)
            }
        }
    }

    private fun handleCharacteristicRead(characteristic: BluetoothGattCharacteristic, bytes: ByteArray?, status: Int) {
        val target = GattTarget(GattAction.READ, characteristic.uuid, characteristic.instanceId)
        if (!completeOperation(target, status == BluetoothGatt.GATT_SUCCESS) || bytes == null) return
        if (status == BluetoothGatt.GATT_SUCCESS && characteristic.uuid == HelmetAudioProtocol.CAPABILITIES_UUID) {
            _audioCapabilities.value = HelmetAudioProtocol.decodeCapabilities(bytes)
        }
    }

    private fun handleBytes(characteristic: BluetoothGattCharacteristic, bytes: ByteArray) {
        if (characteristic.uuid == HelmetAudioProtocol.STATUS_UUID) {
            HelmetAudioProtocol.decodeStatus(bytes)?.let { _audioStatuses.tryEmit(it) }
            return
        }
        val decoder = when (characteristic.uuid) {
            HelmetProtocol.TELEMETRY_UUID -> telemetryDecoder
            HelmetProtocol.EVENT_UUID -> eventDecoder
            else -> return
        }
        var monotonicElapsed = SystemClock.elapsedRealtime()
        val baseWallMs = System.currentTimeMillis()
        decoder.append(bytes).forEachIndexed { index, frame ->
            if (frame.version != HelmetProtocol.VERSION) return@forEachIndexed
            _packetLoss.value = sequenceTracker.accept(frame.sequence)
            when (frame.type) {
                HelmetProtocol.TYPE_HEARTBEAT -> {
                    HelmetFrameCodec.powerHeartbeat(frame, monotonicElapsed + index)?.let { hb ->
                        latestPowerHeartbeat = hb
                    }
                }
                HelmetProtocol.TYPE_TELEMETRY -> HelmetFrameCodec.telemetry(frame, monotonicElapsed + index, baseWallMs + index)?.let { rawSample ->
                    val cachedPower = latestPowerHeartbeat?.takeIf { hb ->
                        rawSample.receivedElapsedMs - hb.receivedElapsedMs in 0..5_000
                    }
                    val it = if (!rawSample.powerReported && cachedPower != null) {
                        HelmetFrameCodec.overlayPowerHeartbeat(rawSample, cachedPower)
                    } else rawSample
                    val prev = _state.value
                    val nextPhase = if (progress.ready) ConnectionPhase.READY else prev.phase
                    val nextBattery = if (it.batteryValid) it.batteryPercent else null
                    val stateChanged = prev.phase != nextPhase ||
                        prev.device?.batteryPercent != nextBattery ||
                        prev.message != "安全监测运行中" ||
                        prev.lastPacketElapsedMs == 0L ||
                        it.receivedElapsedMs - prev.lastPacketElapsedMs >= 250L
                    if (stateChanged) {
                        _state.value = prev.copy(
                            phase = nextPhase,
                            device = prev.device?.copy(batteryPercent = nextBattery, lastSeenMs = it.receivedAtMs),
                            lastPacketElapsedMs = it.receivedElapsedMs,
                            message = "安全监测运行中"
                        )
                    }
                    _telemetry.tryEmit(it)
                }
                HelmetProtocol.TYPE_INCIDENT -> HelmetFrameCodec.incident(frame)?.let { _hardwareIncidents.tryEmit(it.copy(deviceAddress = _state.value.device?.address ?: targetAddress)) }
                HelmetProtocol.TYPE_BUTTON -> HelmetFrameCodec.button(frame)?.let { _buttonEvents.tryEmit(it) }
            }
        }
    }

    private fun enqueueOperation(
        owner: BluetoothGatt, target: GattTarget, kind: OperationKind = OperationKind.CONTROL,
        operation: () -> Boolean
    ): Boolean {
        synchronized(operations) {
            if (owner !== gatt) return false
            if (kind == OperationKind.AUDIO && operations.size >= 128) return false
            val queued = QueuedOperation(kind, target, operation)
            if (kind == OperationKind.URGENT_SAFETY) operations.addFirst(queued) else operations.addLast(queued)
        }
        processNextOperation()
        return true
    }

    private fun removePendingAudioOperations() {
        synchronized(operations) {
            val retained = operations.filterNot { it.kind == OperationKind.AUDIO }
            operations.clear()
            retained.forEach(operations::addLast)
        }
    }

    private fun processNextOperation() {
        val (operation, generation, timeout) = synchronized(operations) {
            if (progress.busy || operations.isEmpty()) return
            progress.begin(operations.first.target)
            val generation = operationGeneration.begin()
            val timeout = scope.operationTimeout(operations, operationGeneration, generation) {
                failAndReconnect("蓝牙操作超时，连接已重置")
            }
            operationTimeout = timeout
            Triple(operations.removeFirst(), generation, timeout)
        }
        // Arm before calling Android: an immediate callback must cancel this timer, not its
        // successor's. A timed-out GATT is closed before another queued write can start.
        timeout.start()
        if (!synchronized(operations) { operationGeneration.isCurrent(generation) }) return
        val started = runCatching { operation.action() }.getOrDefault(false)
        if (!started) synchronized(operations) {
            if (operationGeneration.isCurrent(generation)) completeOperation(operation.target, false)
        }
    }

    // The callback and the start-failure path both hold the queue lock.
    private fun completeOperation(target: GattTarget, success: Boolean): Boolean {
        if (!progress.complete(target, success)) return false
        operationGeneration.clear()
        operationTimeout?.cancel()
        operationTimeout = null
        if (target.action == GattAction.SUBSCRIBE) {
            if (!success) {
                failAndReconnect("GATT 通知订阅超时或失败")
                return true
            }
            if (progress.ready) {
                connectionTimeout?.cancel()
                reconnectAttempt = 0
                currentAttemptAutoAttached = false
                connectedElapsedMs = SystemClock.elapsedRealtime()
                _state.value = _state.value.copy(
                    phase = ConnectionPhase.READY,
                    subscribedCharacteristics = progress.count,
                    message = "头盔已连接，等待实时数据"
                )
                requestAudioCapabilities()
            } else {
                _state.value = _state.value.copy(subscribedCharacteristics = progress.count)
            }
        }
        processNextOperation()
        return true
    }

    private fun clearOperations() {
        synchronized(operations) {
            operations.clear()
            progress.reset()
            operationGeneration.clear()
            operationTimeout?.cancel()
            operationTimeout = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleDisconnect(callbackGatt: BluetoothGatt, message: String) {
        synchronized(operations) {
        if (callbackGatt !== gatt) return
        connectionTimeout?.cancel()
        connectedElapsedMs = 0L
        clearOperations()
        runCatching { callbackGatt.close() }
        gatt = null
        telemetryDecoder.reset()
        eventDecoder.reset()
        latestPowerHeartbeat = null
        _audioCapabilities.value = null
        _state.value = _state.value.copy(phase = ConnectionPhase.DISCONNECTED, message = message)
        if (currentAttemptAutoAttached) {
            currentAttemptAutoAttached = false
            callbackGatt.device?.address?.let { failedAutoAttachAddresses.add(it) }
            return
        }
        if (!explicitDisconnect) scheduleReconnect()
    }
    }

    @SuppressLint("MissingPermission")
    private fun stopAutoAttachCleanly(message: String) {
        currentAttemptAutoAttached = false
        reconnectJob?.cancel()
        connectionTimeout?.cancel()
        connectedElapsedMs = 0L
        clearOperations()
        val active = gatt
        gatt = null
        runCatching { active?.disconnect() }
        runCatching { active?.close() }
        telemetryDecoder.reset()
        eventDecoder.reset()
        latestPowerHeartbeat = null
        _audioCapabilities.value = null
        _state.value = _state.value.copy(
            phase = if (targetAddress == null) ConnectionPhase.UNBOUND else ConnectionPhase.DISCONNECTED,
            message = message
        )
    }

    private fun failAndReconnect(message: String) {
        _state.value = _state.value.copy(phase = ConnectionPhase.ERROR, message = message)
        val active = gatt
        if (active != null) handleDisconnect(active, message) else scheduleReconnect()
    }

    @SuppressLint("MissingPermission")
    private fun failWithoutReconnect(message: String) {
        synchronized(operations) {
        explicitDisconnect = true
        reconnectJob?.cancel()
        connectionTimeout?.cancel()
        connectedElapsedMs = 0L
        clearOperations()
        val active = gatt
        gatt = null
        runCatching { active?.disconnect() }
        runCatching { active?.close() }
        targetAddress = null
        telemetryDecoder.reset()
        eventDecoder.reset()
        latestPowerHeartbeat = null
        _audioCapabilities.value = null
        _state.value = _state.value.copy(phase = ConnectionPhase.ERROR, message = message)
    }
    }

    private fun scheduleReconnect() {
        val address = targetAddress ?: return
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            reconnectAttempt++
            val wait = (2_000L shl (reconnectAttempt - 1).coerceAtMost(4)).coerceAtMost(30_000L)
            delay(wait)
            if (!explicitDisconnect) connect(address)
        }
    }

    @SuppressLint("MissingPermission")
    private fun closeCurrentGatt() {
        connectionTimeout?.cancel()
        connectedElapsedMs = 0L
        latestPowerHeartbeat = null
        val old = gatt
        gatt = null
        runCatching { old?.close() }
    }
}
