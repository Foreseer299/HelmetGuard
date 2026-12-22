package com.helmet.guard

import android.content.Context
import com.helmet.guard.core.ble.CompanionPairing
import com.helmet.guard.core.audio.AnnouncementAudioCoordinator
import com.helmet.guard.core.ble.HelmetBleClient
import com.helmet.guard.core.call.CallSessionCoordinator
import com.helmet.guard.core.compatibility.DeviceReliabilityCenter
import com.helmet.guard.core.detector.AdvancedAccidentDetector
import com.helmet.guard.core.detector.ReservedThresholdSyncGateway
import com.helmet.guard.core.detector.ThresholdSyncGateway
import com.helmet.guard.core.detector.toDetectorConfig
import com.helmet.guard.core.update.AppUpdateManager
import com.helmet.guard.core.diagnostics.DiagnosticExporter
import com.helmet.guard.core.diagnostics.DiagnosticLogger
import com.helmet.guard.core.location.NativeLocationProvider
import com.helmet.guard.core.notification.AnnouncementRepository
import com.helmet.guard.core.notification.AnnouncementSettingsState
import com.helmet.guard.core.sms.SmsPipeline
import com.helmet.guard.data.db.GuardDatabase
import com.helmet.guard.data.prefs.GuardPreferences
import com.helmet.guard.data.recording.TelemetryRecorder
import com.helmet.guard.domain.DetectorSnapshot
import com.helmet.guard.domain.TelemetrySample
import com.helmet.guard.service.IncidentCoordinator
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

data class LowBatteryAlert(val percent: Int, val deviceName: String)

class RuntimeStore {
    private val _telemetry = MutableStateFlow<TelemetrySample?>(null)
    val telemetry: StateFlow<TelemetrySample?> = _telemetry.asStateFlow()
    private val _detector = MutableStateFlow(DetectorSnapshot())
    val detector: StateFlow<DetectorSnapshot> = _detector.asStateFlow()
    private val _lowBatteryAlert = MutableStateFlow<LowBatteryAlert?>(null)
    val lowBatteryAlert: StateFlow<LowBatteryAlert?> = _lowBatteryAlert.asStateFlow()
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private var warnedUnder10 = false
    private var warnedCritical5 = false

    fun postMessage(message: String) { _messages.tryEmit(message) }

    fun update(sample: TelemetrySample, detector: DetectorSnapshot) {
        _telemetry.value = sample
        _detector.value = detector
    }

    fun evaluateBattery(sample: TelemetrySample, deviceName: String): Boolean {
        if (!sample.batteryValid) return false
        val pct = sample.batteryPercent
        if (pct >= 15) {
            warnedUnder10 = false
            warnedCritical5 = false
            _lowBatteryAlert.value = null
            return false
        }
        if (pct > 10) {
            _lowBatteryAlert.value = null
            return false
        }
        if (pct <= 5 && !warnedCritical5) {
            warnedCritical5 = true
            warnedUnder10 = true
            _lowBatteryAlert.value = LowBatteryAlert(pct, deviceName)
            return true
        }
        if (!warnedUnder10) {
            warnedUnder10 = true
            _lowBatteryAlert.value = LowBatteryAlert(pct, deviceName)
            return true
        }
        return false
    }

    fun resetBatteryWarningOnDisconnect() {
        warnedUnder10 = false
        warnedCritical5 = false
        _lowBatteryAlert.value = null
    }

    fun dismissLowBatteryAlert() {
        _lowBatteryAlert.value = null
    }

    fun updateDetector(detector: DetectorSnapshot) { _detector.value = detector }
}

class AppGraph(context: Context) {
    private val appContext = context.applicationContext
    val database = GuardDatabase.create(appContext)
    val diagnostics = DiagnosticLogger(database.logs())
    val preferences = GuardPreferences(appContext)
    val announcements = AnnouncementRepository {
        androidx.core.content.ContextCompat.checkSelfPermission(appContext, android.Manifest.permission.READ_CONTACTS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }
    val announcementSettings = AnnouncementSettingsState(preferences, announcements)
    val ble = HelmetBleClient(appContext)
    val diagnosticExporter = DiagnosticExporter(appContext, database.logs(), diagnostics) {
        val connection = ble.state.value
        val cap = ble.audioCapabilities.value
        org.json.JSONObject().apply {
            put("monitoringEnabled", preferences.monitoringEnabled.first())
            put("autoStartOnConnect", preferences.autoStartOnConnect.first())
            put("packetLoss", ble.packetLoss.value)
            put("lastPacketAgeMs", if (connection.lastPacketElapsedMs > 0) android.os.SystemClock.elapsedRealtime() - connection.lastPacketElapsedMs else org.json.JSONObject.NULL)
            put("detectorStage", runtime.detector.value.stage.name)
            put("detectorConfidence", runtime.detector.value.confidence)
            put("detectorLabel", runtime.detector.value.label)
            put("detectorRejection", runtime.detector.value.lastRejection?.name)
            runtime.telemetry.value?.let { sample ->
                put("sampleAgeMs", android.os.SystemClock.elapsedRealtime() - sample.receivedElapsedMs)
                put("imuHealthy", sample.imuHealthy); put("calibrated", sample.calibrated)
                put("accelerationG", sample.accelerationG); put("angularSpeedDps", sample.angularSpeedDps)
                put("powerReported", sample.powerReported); put("powerValid", sample.powerValid)
                put("voltageMv", sample.voltageMv ?: org.json.JSONObject.NULL)
                put("currentMa", sample.currentMa ?: org.json.JSONObject.NULL)
                put("powerMw", sample.powerMw ?: org.json.JSONObject.NULL)
            }
            put("phase", connection.phase.name); put("mtu", connection.mtu)
            put("decoderSupported", cap?.decoderSupported); put("outputReady", cap?.outputReady)
            put("codec", cap?.codec); put("sampleRateHz", cap?.sampleRateHz)
            put("mode", announcementSettings.state.value.mode)
            put("phoneTestPlayback", announcementSettings.state.value.phoneTestPlayback)
            put("ttsProviderSelection", if (announcementSettings.state.value.voiceName.isBlank() || announcementSettings.state.value.voiceName == com.helmet.guard.core.audio.LocalTtsSynthesizer.EMBEDDED_VOICE) "BUILTIN_XIAOYA" else "SYSTEM_OFFLINE")
            put("ttsSpeechRate", announcementSettings.state.value.speechRate)
            put("smsSpeechMode", announcementSettings.state.value.smsSpeechMode.name)
            put("callSpeechMode", announcementSettings.state.value.callSpeechMode.name)
            put("reminderServiceRunning", com.helmet.guard.service.AnnouncementService.running.value)
            put("notificationAccessGranted", com.helmet.guard.core.notification.NotificationListenerRecovery.hasAccess(appContext))
            put("listenerRecoveryResult", com.helmet.guard.core.notification.NotificationListenerRecovery.state.value.result)
            put("listenerRebindRequestedElapsedMs", com.helmet.guard.core.notification.NotificationListenerRecovery.state.value.requestedElapsedMs)
            put("announcementsEnabled", announcementSettings.state.value.enabled)
            put("smsEnabled", announcementSettings.state.value.sms)
            put("callsEnabled", announcementSettings.state.value.calls)
            put("verificationReminderEnabled", announcementSettings.state.value.hideVerificationCodes)
            put("defaultSmsPackage", android.provider.Telephony.Sms.getDefaultSmsPackage(appContext))
            put("defaultDialerPackage", appContext.getSystemService(android.telecom.TelecomManager::class.java)?.defaultDialerPackage)
            put("notificationListenerConnected", com.helmet.guard.core.notification.HelmetNotificationListener.connected.value)
            put("contactsPermission", androidx.core.content.ContextCompat.checkSelfPermission(appContext, android.Manifest.permission.READ_CONTACTS) == android.content.pm.PackageManager.PERMISSION_GRANTED)
            put("phoneStatePermission", androidx.core.content.ContextCompat.checkSelfPermission(appContext, android.Manifest.permission.READ_PHONE_STATE) == android.content.pm.PackageManager.PERMISSION_GRANTED)
            put("safetyBlocked", announcements.safetyBlocked)
        }.toString()
    }
    val announcementAudio = AnnouncementAudioCoordinator(appContext, announcements, announcementSettings, ble, diagnostics)
    val companionPairing = CompanionPairing(appContext)
    val detector = AdvancedAccidentDetector()
    val thresholdSync: ThresholdSyncGateway = ReservedThresholdSyncGateway(diagnostics)
    val callSessions = CallSessionCoordinator(announcements) { announcementSettings.state.value.profile() }
    val location = NativeLocationProvider(appContext)
    val sms = SmsPipeline(appContext, database)
    val recorder = TelemetryRecorder(appContext, database)
    val reliability = DeviceReliabilityCenter(appContext)
    val updater = AppUpdateManager(appContext)
    val runtime = RuntimeStore()
    val incidents = IncidentCoordinator(appContext, database, preferences, location, sms)
    private val diagnosticScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    init {
        diagnosticScope.launch {
            ble.state.map { it.phase }.distinctUntilChanged().collect { phase ->
                if (phase != com.helmet.guard.domain.ConnectionPhase.READY) {
                    runtime.resetBatteryWarningOnDisconnect()
                }
                diagnostics.log("app", "ble", "connection", phase.name)
            }
        }
        diagnosticScope.launch {
            preferences.monitoringEnabled.distinctUntilChanged().collect { enabled ->
                diagnostics.log("app", "guard", "monitoring", if (enabled) "ENABLED" else "DISABLED")
            }
        }
        diagnosticScope.launch {
            preferences.autoStartOnConnect.distinctUntilChanged().collect { enabled ->
                diagnostics.log("app", "guard", "auto_start_preference", if (enabled) "ENABLED" else "DISABLED")
            }
        }
        diagnosticScope.launch {
            preferences.sensitivityMode.distinctUntilChanged().collect { mode ->
                detector.updateConfig(mode.toDetectorConfig())
                diagnostics.log("app", "detector", "sensitivity_mode", mode.name)
            }
        }
        diagnosticScope.launch {
            preferences.testModeEnabled.distinctUntilChanged().collect { testMode ->
                diagnostics.log("app", "guard", "test_collection_mode", if (testMode) "ENABLED" else "DISABLED")
            }
        }
    }
}
