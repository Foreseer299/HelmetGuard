package com.helmet.guard.core.detector

import com.helmet.guard.core.diagnostics.DiagnosticLogger
import com.helmet.guard.domain.DetectorConfig
import com.helmet.guard.domain.SensitivityMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

fun SensitivityMode.toDetectorConfig(): DetectorConfig = when (this) {
    SensitivityMode.RELAXED -> DetectorConfig(
        impactThresholdG = 4.2f,
        hardImpactThresholdG = 6.8f,
        rotationThresholdDps = 280f,
        orientationChangeThresholdDeg = 48f,
        triggerScore = 0.75f,
        speedBumpRotationMaxDps = 140f,
        speedBumpOrientationMaxDeg = 22f
    )
    SensitivityMode.BALANCED -> DetectorConfig()
    SensitivityMode.STRICT -> DetectorConfig(
        impactThresholdG = 2.4f,
        hardImpactThresholdG = 4.6f,
        rotationThresholdDps = 170f,
        orientationChangeThresholdDeg = 28f,
        triggerScore = 0.56f,
        speedBumpRotationMaxDps = 95f,
        speedBumpOrientationMaxDeg = 12f
    )
}

data class ThresholdSyncPayload(
    val mode: SensitivityMode,
    val config: DetectorConfig,
    val recentFalseAlarmCount: Int,
    val updatedAtMs: Long = System.currentTimeMillis()
)

data class PowerDiagnosticPayload(
    val deviceName: String,
    val deviceAddress: String?,
    val deviceTimestampMs: Long,
    val capturedAtMs: Long = System.currentTimeMillis(),
    val ina219Healthy: Boolean,
    val batteryValid: Boolean,
    val batteryPercent: Int?,
    val voltageMv: Int?,
    val currentMa: Float?,
    val powerMw: Float?
)

enum class ThresholdSyncState(val label: String) {
    LOCAL_ACTIVE_RESERVED("本地已生效 · 云端与固件阈值同步接口已预留"),
    SYNCING("正在同步阈值配置…"),
    SYNCED("已同步至云端与设备"),
    OFFLINE_QUEUED("本地已生效 · 待后端接入后自动同步")
}

/**
 * Reserved extension point for syncing rider-specific sensitivity profiles and false-positive
 * telemetry summaries with a future cloud backend and ESP32 helmet firmware.
 */
interface ThresholdSyncGateway {
    val state: StateFlow<ThresholdSyncState>
    suspend fun syncProfile(payload: ThresholdSyncPayload): Boolean
    suspend fun reportFalseAlarm(mode: SensitivityMode, recentFalseAlarms: Int, peakG: Float): SensitivityMode?
    suspend fun fetchRecommendedMode(): SensitivityMode?
    suspend fun reportPowerHealth(payload: PowerDiagnosticPayload): Boolean = true
}

class ReservedThresholdSyncGateway(
    private val diagnostics: DiagnosticLogger
) : ThresholdSyncGateway {
    private val _state = MutableStateFlow(ThresholdSyncState.LOCAL_ACTIVE_RESERVED)
    override val state: StateFlow<ThresholdSyncState> = _state.asStateFlow()

    override suspend fun syncProfile(payload: ThresholdSyncPayload): Boolean {
        diagnostics.log(
            "threshold",
            "sensitivity",
            "profile_selected",
            payload.mode.name,
            metrics = mapOf(
                "impactG" to payload.config.impactThresholdG,
                "hardImpactG" to payload.config.hardImpactThresholdG,
                "triggerScore" to payload.config.triggerScore,
                "falseAlarms" to payload.recentFalseAlarmCount
            )
        )
        _state.value = ThresholdSyncState.LOCAL_ACTIVE_RESERVED
        return true
    }

    override suspend fun reportFalseAlarm(
        mode: SensitivityMode,
        recentFalseAlarms: Int,
        peakG: Float
    ): SensitivityMode? {
        diagnostics.log(
            "threshold",
            "sensitivity",
            "false_alarm_feedback",
            mode.name,
            metrics = mapOf("recentFalseAlarms" to recentFalseAlarms, "peakG" to peakG)
        )
        return when {
            recentFalseAlarms >= 3 && mode == SensitivityMode.STRICT -> SensitivityMode.BALANCED
            recentFalseAlarms >= 3 && mode == SensitivityMode.BALANCED -> SensitivityMode.RELAXED
            else -> null
        }
    }

    override suspend fun fetchRecommendedMode(): SensitivityMode? = null

    override suspend fun reportPowerHealth(payload: PowerDiagnosticPayload): Boolean {
        diagnostics.log(
            "power",
            "ina219",
            "power_health_report",
            if (payload.ina219Healthy) "OK" else "FAULT",
            metrics = buildMap {
                put("batteryValid", if (payload.batteryValid) 1 else 0)
                payload.batteryPercent?.let { put("batteryPct", it) }
                payload.voltageMv?.let { put("voltageMv", it) }
                payload.currentMa?.let { put("currentMa", it) }
                payload.powerMw?.let { put("powerMw", it) }
            }
        )
        return true
    }
}
