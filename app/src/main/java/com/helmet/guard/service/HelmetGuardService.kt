package com.helmet.guard.service

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.helmet.guard.appGraph
import com.helmet.guard.core.ble.HelmetButton
import com.helmet.guard.core.detector.AdvancedAccidentDetector
import com.helmet.guard.core.detector.GuardedDetector
import com.helmet.guard.domain.HardwareIncidentIdentity
import com.helmet.guard.domain.EmergencyStage
import com.helmet.guard.core.detector.MockScenario
import com.helmet.guard.core.detector.MockTelemetryEngine
import com.helmet.guard.domain.ConnectionPhase
import com.helmet.guard.domain.DetectionFeatures
import com.helmet.guard.domain.IncidentCandidate
import com.helmet.guard.domain.IncidentSource
import com.helmet.guard.domain.TelemetrySample
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class HelmetGuardService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, _ ->
        graph.runtime.postMessage("后台操作未完成，请检查设备连接和存储空间")
    })
    private val graph by lazy { appGraph }
    private val commands = GuardCommands(scope)
    private var lastDiagnosticElapsed = 0L
    private var lastDetectorLabel = ""
    private var foregroundReady = false
    private var simulationJob: Job? = null
    private val guardedDetector by lazy { GuardedDetector(graph.detector) }
    private val simulationDetector = AdvancedAccidentDetector()

    override fun onCreate() {
        super.onCreate()
        foregroundReady = enterForeground(includeLocation = false)
        if (!foregroundReady) return
        scope.launch {
            graph.ble.telemetry.collectGuardEvents({
                graph.detector.reset()
                graph.runtime.postMessage("本帧检测中断，已清空复核数据")
            }) {
                simulationJob?.cancel()
                processSample(it, false)
            }
        }
        scope.launch {
            graph.ble.hardwareIncidents.collectGuardEvents({
                graph.runtime.postMessage("头盔报警处理失败，请检查守护状态或手动求助")
            }) { event ->
                val modeAtReceipt = graph.preferences.guardMode.first()
                if (modeAtReceipt.testing) {
                    val address = event.deviceAddress ?: graph.ble.state.value.device?.address.orEmpty()
                    if (graph.ble.state.value.device?.address == address) {
                        graph.ble.acknowledge(event.eventId)
                        graph.ble.cancelAlarm(event.eventId)
                    }
                    recordHardwareAlert()
                    recordFeedback(event.peakAccelerationG)
                    graph.diagnostics.log("guard", "guard", "hardware_incident", "SUPPRESSED_TEST_MODE",
                        metrics = mapOf("peakG" to event.peakAccelerationG, "peakGyro" to event.peakAngularSpeedDps))
                    graph.runtime.postMessage("测试采集模式：已记录一次头盔报警触发（%.2fg），未进入倒计时".format(event.peakAccelerationG))
                    return@collectGuardEvents
                }
                if (!modeAtReceipt.monitoring) {
                    recordHardwareAlert()
                    graph.diagnostics.log("guard", "guard", "hardware_incident", "IGNORED_MONITORING_OFF")
                    return@collectGuardEvents
                }
                val now = System.currentTimeMillis()
                simulationJob?.cancel()
                val address = event.deviceAddress ?: graph.ble.state.value.device?.address.orEmpty()
                graph.incidents.trigger(
                    IncidentCandidate(
                        now, now, IncidentSource.HELMET_HARDWARE, 0.94f,
                        DetectionFeatures(
                            peakAccelerationG = event.peakAccelerationG,
                            peakAngularSpeedDps = event.peakAngularSpeedDps,
                            postImpactGyroRms = 0f
                        ),
                        hardware = HardwareIncidentIdentity(event.deviceId, event.eventId, address)
                    ),
                    event.requestedCountdownSeconds.takeIf { it in 5..30 },
                    modeAtReceipt.revision
                )
                recordHardwareAlert()
            }
        }
        scope.launch {
            graph.ble.buttonEvents.collect { button ->
                when (button) {
                    HelmetButton.LONG -> graph.incidents.cancel()
                    HelmetButton.DOUBLE -> graph.incidents.sendNow()
                    else -> Unit
                }
            }
        }
        scope.launch {
            val distinctConnection = graph.ble.state
                .map { it.phase to it.message }
                .distinctUntilChanged()
            val distinctRecording = graph.recorder.state
                // Bucket sampleCount by 25 frames (~1s) so NotificationManager isn't spammed at 25Hz
                .map { it.isRecording to (it.sampleCount / 25) }
                .distinctUntilChanged()
            combine(
                distinctConnection,
                distinctRecording,
                graph.preferences.monitoringEnabled.distinctUntilChanged(),
                graph.preferences.testModeEnabled.distinctUntilChanged()
            ) { _, (isRec, _), enabled, testMode ->
                GuardNotifications.monitoring(
                    this@HelmetGuardService,
                    graph.ble.state.value,
                    isRec,
                    enabled,
                    testMode,
                    graph.recorder.state.value.sampleCount
                )
            }.collect { notification ->
                val manager = getSystemService(android.app.NotificationManager::class.java)
                runCatching {
                    manager?.notify(GuardNotifications.MONITORING_ID, notification)
                }
            }
        }
        scope.launch {
            graph.ble.state
                .map { state -> state.device?.takeIf { state.phase == ConnectionPhase.READY }?.let { it.address to it.name } }
                .distinctUntilChanged()
                .collect { readyDevice ->
                    readyDevice?.let { (address, name) ->
                        commands.enqueue {
                            val live = graph.ble.state.value
                            if (!live.isReady || live.device?.address != address) return@enqueue
                            graph.preferences.bindDevice(address, name)
                            if (graph.preferences.autoStartOnConnect.first()) {
                                graph.preferences.setMonitoringEnabled(true)
                                graph.diagnostics.log("guard", "guard", "monitoring", "AUTO_STARTED")
                            }
                        }
                    }
                }
        }
        scope.launch {
            graph.incidents.state.map { it.stage }.distinctUntilChanged().collect { stage ->
                if (stage !in setOf(EmergencyStage.COUNTDOWN, EmergencyStage.LOCATING, EmergencyStage.SENDING)) {
                    graph.detector.reset()
                    simulationDetector.reset()
                }
            }
        }
        scope.launch {
            while (isActive) {
                graph.preferences.heartbeat()
                delay(60_000)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foregroundReady) return START_NOT_STICKY
        when (intent?.action ?: ACTION_RESTORE) {
            ACTION_START -> commands.enqueue {
                graph.diagnostics.log("guard", "guard", "monitoring", "MANUAL_STARTED")
                graph.preferences.setMonitoringEnabled(true)
                graph.preferences.boundAddress.first()?.let { graph.ble.reconnect(it) }
            }
            ACTION_CONNECT_ONLY, ACTION_RESTORE, ACTION_SYNC_TEST_MODE -> commands.enqueue {
                val mode = graph.preferences.guardMode.first()
                graph.diagnostics.log("guard", "guard", "service", when {
                    mode.testing -> "TEST_MODE"
                    mode.monitoring -> "MONITORING"
                    else -> "CONNECTION_ONLY"
                })
                if (intent == null || intent.action == ACTION_RESTORE) {
                    if (mode.restoreConnection()) graph.preferences.boundAddress.first()?.let { graph.ble.reconnect(it) }
                    else if (stopSelfResult(startId)) stopForeground(STOP_FOREGROUND_REMOVE)
                }
            }
            ACTION_DISABLE_TEST_MODE -> commands.enqueue {
                graph.preferences.setTestModeEnabled(false)
                graph.runtime.postMessage("已手动关闭测试采集模式")
                val monitoring = graph.preferences.monitoringEnabled.first()
                val connected = graph.ble.state.value.isReady
                val recording = graph.recorder.state.value.isRecording
                if (!monitoring && !connected && !recording) {
                    if (stopSelfResult(startId)) stopForeground(STOP_FOREGROUND_REMOVE)
                }
            }
            ACTION_STOP -> commands.enqueue {
                val testMode = graph.preferences.testModeEnabled.first()
                graph.detector.reset()
                graph.runtime.updateDetector(com.helmet.guard.domain.DetectorSnapshot(label = if (testMode) "测试采集模式" else "守护未开启"))
                graph.diagnostics.log("guard", "guard", "monitoring", "STOPPED")
                graph.preferences.setMonitoringEnabled(false)
                simulationJob?.cancel()
                if (!testMode) {
                    optionalGuardOperation({ graph.runtime.postMessage("停止录制时写入失败，请检查存储后重试") }) {
                        graph.recorder.stop()
                    }
                    graph.ble.disconnect()
                    if (stopSelfResult(startId)) stopForeground(STOP_FOREGROUND_REMOVE)
                }
            }
            ACTION_SAFE -> graph.incidents.cancel(intent?.getLongExtra(EXTRA_EVENT_ID, -1))
            ACTION_SEND_NOW -> graph.incidents.sendNow(intent?.getLongExtra(EXTRA_EVENT_ID, -1))
            ACTION_MANUAL_SOS -> graph.incidents.triggerManual(intent?.getBooleanExtra(EXTRA_SIMULATION, false) ?: false)
            ACTION_LOCATION_MODE -> enterForeground(includeLocation = true)
            ACTION_RUN_SIMULATION -> runSimulation(intent?.getStringExtra(EXTRA_SCENARIO))
        }
        return START_STICKY
    }

    override fun onDestroy() {
        simulationJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // Optional recording must not prevent dispatch or terminate the BLE event collector.
    private suspend fun recordHardwareAlert() = optionalGuardOperation(
        { graph.runtime.postMessage("头盔报警记录失败，请检查存储空间") }
    ) { graph.recorder.recordSuppressedHardwareAlert() }

    private suspend fun recordFeedback(peak: Float) = optionalGuardOperation(
        { graph.runtime.postMessage("反馈未保存，请检查存储空间") }
    ) {
        val count = graph.preferences.incrementFalseAlarmCount()
        graph.thresholdSync.reportFalseAlarm(graph.preferences.sensitivityMode.first(), count, peak)
    }

    private suspend fun processSample(sample: TelemetrySample, simulation: Boolean) {
        val engine = if (simulation) simulationDetector else graph.detector
        val modeAtReceipt = if (simulation) null else graph.preferences.guardMode.first()
        val testMode = modeAtReceipt?.testing == true
        val enabled = simulation || testMode || modeAtReceipt?.monitoring == true
        val result = if (modeAtReceipt == null) engine.process(sample, true)
            else guardedDetector.process(sample, modeAtReceipt)
        if (sample.receivedElapsedMs - lastDiagnosticElapsed >= 60_000 || result.snapshot.label != lastDetectorLabel) {
            lastDiagnosticElapsed = sample.receivedElapsedMs
            lastDetectorLabel = result.snapshot.label
            graph.diagnostics.log("guard", "detector", "sample", result.snapshot.stage.name, metrics = mapOf(
                "monitoring" to enabled, "testMode" to testMode, "simulation" to simulation, "imuHealthy" to sample.imuHealthy,
                "calibrated" to sample.calibrated, "accelerationG" to sample.accelerationG,
                "angularSpeedDps" to sample.angularSpeedDps, "confidence" to result.snapshot.confidence,
                "rejection" to result.snapshot.lastRejection?.name))
        }
        graph.runtime.update(sample, result.snapshot)
        if (!simulation && graph.ble.state.value.isReady) {
            val devName = graph.ble.state.value.device?.name ?: "智能头盔"
            if (graph.runtime.evaluateBattery(sample, devName)) {
                val manager = getSystemService(android.app.NotificationManager::class.java)
                runCatching {
                    manager?.notify(GuardNotifications.LOW_BATTERY_ID, GuardNotifications.lowBattery(this, sample.batteryPercent, devName))
                }
            }
        }
        var alarmCode: String? = null
        result.incident?.let { candidate ->
            if (testMode) {
                alarmCode = "PHONE_ALGORITHM"
                engine.reset()
                recordFeedback(candidate.features.peakAccelerationG)
                graph.runtime.postMessage("测试采集模式：已记录一次手机算法报警触发（%.2fg），未发短信".format(candidate.features.peakAccelerationG))
            } else {
                alarmCode = if (simulation) "SIMULATION" else "PHONE_ALGORITHM"
                engine.markCountdownActive()
                graph.incidents.trigger(candidate.copy(isSimulation = simulation), guardRevision = modeAtReceipt?.revision)
            }
        }
        try {
            graph.recorder.record(sample, result.snapshot, simulation, alarmCode)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            graph.runtime.postMessage("参数记录失败，请检查存储空间；事故检测继续运行")
        }
    }

    private fun runSimulation(rawScenario: String?) {
        if ((graph.recorder.state.value.isRecording && !graph.recorder.isSimulationRecording) || graph.ble.state.value.phase in setOf(ConnectionPhase.READY, ConnectionPhase.STALE) ||
            graph.incidents.state.value.stage in setOf(EmergencyStage.COUNTDOWN, EmergencyStage.LOCATING, EmergencyStage.SENDING)) {
            graph.runtime.postMessage("请先停止记录、断开头盔并完成当前事故处理，再运行模拟演练")
            return
        }
        val scenario = runCatching { MockScenario.valueOf(rawScenario.orEmpty()) }.getOrDefault(MockScenario.NORMAL_RIDE)
        simulationJob?.cancel()
        simulationJob = scope.launch {
            simulationDetector.reset()
            MockTelemetryEngine().play(scenario).collect { processSample(it, true) }
        }
    }

    private fun enterForeground(includeLocation: Boolean): Boolean {
        val notification = GuardNotifications.monitoring(
            this,
            graph.ble.state.value,
            graph.recorder.state.value.isRecording,
            includeLocation
        )
        val result = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                if (includeLocation && graph.location.hasForegroundPermission()) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                }
                startForeground(GuardNotifications.MONITORING_ID, notification, type)
            } else startForeground(GuardNotifications.MONITORING_ID, notification)
        }
        if (result.isFailure) {
            graph.runtime.postMessage("无法启动守护服务，请检查蓝牙和定位权限")
            if (!includeLocation) stopSelf()
        }
        return result.isSuccess
    }

    companion object {
        internal const val ACTION_RESTORE = "com.helmet.guard.action.RESTORE"
        const val ACTION_CONNECT_ONLY = "com.helmet.guard.action.CONNECT_ONLY"
        const val ACTION_START = "com.helmet.guard.action.START"
        const val ACTION_STOP = "com.helmet.guard.action.STOP"
        const val ACTION_SAFE = "com.helmet.guard.action.SAFE"
        const val ACTION_SEND_NOW = "com.helmet.guard.action.SEND_NOW"
        const val ACTION_MANUAL_SOS = "com.helmet.guard.action.MANUAL_SOS"
        const val ACTION_LOCATION_MODE = "com.helmet.guard.action.LOCATION_MODE"
        const val ACTION_RUN_SIMULATION = "com.helmet.guard.action.RUN_SIMULATION"
        const val ACTION_SYNC_TEST_MODE = "com.helmet.guard.action.SYNC_TEST_MODE"
        const val ACTION_DISABLE_TEST_MODE = "com.helmet.guard.action.DISABLE_TEST_MODE"
        const val EXTRA_EVENT_ID = "event_id"
        const val EXTRA_SIMULATION = "simulation"
        const val EXTRA_SCENARIO = "scenario"
    }
}
