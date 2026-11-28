package com.helmet.guard.data.recording

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.helmet.guard.appGraph
import com.helmet.guard.data.db.TelemetryDao
import com.helmet.guard.data.db.TelemetrySampleEntity
import com.helmet.guard.data.db.TelemetrySessionEntity
import com.helmet.guard.domain.DetectorSnapshot
import com.helmet.guard.domain.EventMarkerSummary
import com.helmet.guard.domain.RecordingChannels
import com.helmet.guard.domain.RecordingLabel
import com.helmet.guard.domain.RecordingSession
import com.helmet.guard.domain.RecordingState
import com.helmet.guard.domain.TelemetrySample
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

class TelemetryRecorder(
    private val context: Context,
    private val dao: TelemetryDao
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ ->
        context.appGraph.runtime.postMessage("参数记录未保存，请检查存储空间")
    })
    private val mutex = Mutex()
    @Volatile private var recordingSimulation = false
    val isSimulationRecording: Boolean get() = _state.value.isRecording && recordingSimulation
    private val pending = mutableListOf<TelemetrySampleEntity>()
    private var previousSample: TelemetrySample? = null
    private var nextMarkerId = 1
    private var forwardMarkerJob: Job? = null
    private val _state = MutableStateFlow(RecordingState())
    val state: StateFlow<RecordingState> = _state.asStateFlow()
    private val recoveryJob = scope.launch { dao.closeAbandonedSessions(System.currentTimeMillis()) }

    val sessions: StateFlow<List<RecordingSession>> = dao.observeSessions().map { rows ->
        rows.map { it.toDomain() }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    init {
        scope.launch {
            while (isActive) {
                delay(1_000)
                flush()
            }
        }
    }

    suspend fun start(
        label: RecordingLabel,
        notes: String,
        channels: RecordingChannels,
        deviceName: String,
        isSimulation: Boolean
    ): Long {
        recoveryJob.join()
        require(channels.hasAny) { "至少选择一项记录参数" }
        return mutex.withLock {
            stopLocked()
            val now = System.currentTimeMillis()
            val id = dao.insertSession(
                TelemetrySessionEntity(
                    startedAtMs = now,
                    endedAtMs = null,
                    label = label.name,
                    notes = notes.trim(),
                    recordAcceleration = channels.acceleration,
                    recordGyroscope = channels.gyroscope,
                    recordAttitude = channels.attitude,
                    recordDeviceState = channels.deviceState,
                    recordDetectorFeatures = channels.detectorFeatures,
                    sampleCount = 0,
                    deviceName = deviceName,
                    isSimulation = isSimulation,
                    eventSummary = ""
                )
            )
            recordingSimulation = isSimulation
            previousSample = null
            nextMarkerId = 1
            _state.value = RecordingState(id, now, 0, channels, label)
            id
        }
    }

    suspend fun stop() = mutex.withLock { stopLocked() }

    private suspend fun stopLocked() {
        forwardMarkerJob?.cancel()
        forwardMarkerJob = null
        val current = _state.value
        val id = current.activeSessionId ?: return
        flushLocked()
        val summary = buildEventSummary(current.markers, current.suppressedAlerts)
        dao.updateEventSummary(id, summary)
        dao.finishSession(id, System.currentTimeMillis(), _state.value.sampleCount)
        previousSample = null
        _state.value = RecordingState(channels = current.channels, label = current.label)
    }

    suspend fun record(
        sample: TelemetrySample,
        detector: DetectorSnapshot,
        isSimulation: Boolean = false,
        alarmTriggered: String? = null
    ) {
        if (recordingSimulation != isSimulation) return
        val current = _state.value
        val sessionId = current.activeSessionId ?: return
        val c = current.channels

        val prev = previousSample
        val dtSec = if (prev != null) ((sample.receivedElapsedMs - prev.receivedElapsedMs).coerceIn(10L, 1_000L)) / 1_000f else null
        val linearAcc = abs(sample.accelerationG - 1.0f)
        val jerk = if (prev != null && dtSec != null) abs(sample.accelerationG - prev.accelerationG) / dtSec else 0f

        val row = TelemetrySampleEntity(
            sessionId = sessionId,
            receivedAtMs = sample.receivedAtMs,
            deviceTimestampMs = sample.deviceTimestampMs,
            sequence = sample.sequence,
            ax = sample.ax.takeIf { c.acceleration },
            ay = sample.ay.takeIf { c.acceleration },
            az = sample.az.takeIf { c.acceleration },
            accelerationG = sample.accelerationG.takeIf { c.acceleration },
            gx = sample.gx.takeIf { c.gyroscope },
            gy = sample.gy.takeIf { c.gyroscope },
            gz = sample.gz.takeIf { c.gyroscope },
            angularSpeedDps = sample.angularSpeedDps.takeIf { c.gyroscope },
            roll = sample.roll.takeIf { c.attitude },
            pitch = sample.pitch.takeIf { c.attitude },
            yaw = sample.yaw.takeIf { c.attitude },
            batteryPercent = sample.batteryPercent.takeIf { c.deviceState && sample.batteryValid },
            batteryValid = sample.batteryValid.takeIf { c.deviceState },
            imuHealthy = sample.imuHealthy.takeIf { c.deviceState },
            calibrated = sample.calibrated.takeIf { c.deviceState },
            detectorStage = detector.stage.name.takeIf { c.detectorFeatures },
            detectorConfidence = detector.confidence.takeIf { c.detectorFeatures },
            impactPeakG = detector.features.peakAccelerationG.takeIf { c.detectorFeatures },
            orientationChangeDeg = detector.features.orientationChangeDeg.takeIf { c.detectorFeatures },
            rejection = detector.lastRejection?.name.takeIf { c.detectorFeatures },
            linearAccG = linearAcc.takeIf { c.acceleration },
            jerkGps = jerk.takeIf { c.acceleration },
            preImpactMotion = detector.features.preImpactMotionScore.takeIf { c.detectorFeatures },
            postImpactGyroRms = detector.features.postImpactGyroRms.takeIf { c.detectorFeatures },
            alarmTriggered = alarmTriggered
        )
        mutex.withLock {
            val latest = _state.value
            if (latest.activeSessionId != sessionId || recordingSimulation != isSimulation) return@withLock
            previousSample = sample
            pending += row
            val extraSuppressed = if (alarmTriggered != null) 1 else 0
            _state.value = latest.copy(
                sampleCount = latest.sampleCount + 1,
                suppressedAlerts = latest.suppressedAlerts + extraSuppressed
            )
            if (pending.size >= 100) flushLocked()
        }
    }

    suspend fun recordSuppressedHardwareAlert(code: String = "HELMET_HARDWARE") = mutex.withLock {
        val current = _state.value
        val sessionId = current.activeSessionId ?: return@withLock
        if (pending.isNotEmpty()) {
            val idx = pending.lastIndex
            val prevCode = pending[idx].alarmTriggered
            val merged = when {
                prevCode.isNullOrBlank() -> code
                prevCode == code -> code
                else -> "PHONE_AND_HARDWARE"
            }
            pending[idx] = pending[idx].copy(alarmTriggered = merged)
        } else {
            dao.markLatestSampleAlarm(sessionId, code)
        }
        val nextSuppressed = current.suppressedAlerts + 1
        dao.updateEventSummary(sessionId, buildEventSummary(current.markers, nextSuppressed))
        _state.value = current.copy(suppressedAlerts = nextSuppressed)
    }

    /**
     * Marks a road event (e.g. "过坎", "减速带", "急刹车") during continuous recording and
     * automatically aligns it onto the nearest large IMU wave peak (retrospective 25s or forward 10s).
     */
    suspend fun markRoadEvent(
        tag: String,
        lookbackEnabled: Boolean = true,
        lookbackSeconds: Int = 25,
        forwardSeconds: Int = 8,
        nowMs: Long = System.currentTimeMillis()
    ): String = mutex.withLock {
        val cleaned = tag.trim()
        val current = _state.value
        val sessionId = current.activeSessionId ?: return@withLock "请先开始记录后再打标签"
        flushLocked()
        val markerId = nextMarkerId++
        val lookbackMs = lookbackSeconds.coerceIn(3, 45) * 1_000L
        val forwardMs = forwardSeconds.coerceIn(3, 30) * 1_000L
        val recentRows = if (lookbackEnabled) {
            dao.samplesInWindow(sessionId, nowMs - lookbackMs, nowMs)
        } else emptyList()
        val wavePoints = recentRows.map {
            WavePoint(
                timestampMs = it.receivedAtMs,
                accelerationG = it.accelerationG ?: 1f,
                angularSpeedDps = it.angularSpeedDps ?: 0f
            )
        }
        return@withLock when (val aligned = EventWaveAligner.alignOnTap(wavePoints, nowMs, lookbackEnabled, lookbackMs, forwardMs)) {
            is WaveAlignmentResult.Aligned -> {
                val count = dao.applyEventTag(sessionId, aligned.fromMs, aligned.toMs, cleaned, markerId)
                val marker = EventMarkerSummary(
                    markerId = markerId,
                    tag = cleaned,
                    tappedAtMs = nowMs,
                    peakAtMs = aligned.peakMs,
                    peakAccG = aligned.peakAccG,
                    frameCount = count
                )
                val updatedMarkers = (listOf(marker) + current.markers).take(30)
                dao.updateEventSummary(sessionId, buildEventSummary(updatedMarkers, current.suppressedAlerts))
                _state.value = _state.value.copy(markers = updatedMarkers, pendingForwardTag = null)
                val agoSec = ((nowMs - aligned.peakMs).coerceAtLeast(0L)) / 1_000f
                "已贴标「$cleaned」：自动锁定 %.1f 秒前波动峰值（%.2fg，%d 帧）".format(agoSec, aligned.peakAccG, count)
            }
            is WaveAlignmentResult.AwaitForwardWave -> {
                val placeholder = EventMarkerSummary(
                    markerId = markerId,
                    tag = cleaned,
                    tappedAtMs = nowMs,
                    peakAtMs = nowMs,
                    peakAccG = 1f,
                    frameCount = 0,
                    pendingForward = true
                )
                _state.value = _state.value.copy(
                    markers = (listOf(placeholder) + current.markers).take(30),
                    pendingForwardTag = cleaned
                )
                forwardMarkerJob?.cancel()
                val captureSec = forwardSeconds.coerceIn(3, 30)
                forwardMarkerJob = scope.launch {
                    delay(forwardMs)
                    finalizeForwardEvent(sessionId, markerId, cleaned, nowMs)
                }
                "已预标「$cleaned」：正在捕获未来 ${captureSec} 秒内的过坎/颠簸波动并自动对齐…"
            }
        }
    }

    private suspend fun finalizeForwardEvent(sessionId: Long, markerId: Int, tag: String, tappedAtMs: Long) = mutex.withLock {
        val current = _state.value
        if (current.activeSessionId != sessionId) return@withLock
        if (current.markers.none { it.markerId == markerId }) return@withLock
        flushLocked()
        val endMs = System.currentTimeMillis()
        val rows = dao.samplesInWindow(sessionId, tappedAtMs - 1_000L, endMs)
        val points = rows.map {
            WavePoint(it.receivedAtMs, it.accelerationG ?: 1f, it.angularSpeedDps ?: 0f)
        }
        val aligned = EventWaveAligner.alignForwardWindow(points, tappedAtMs)
        val count = dao.applyEventTag(sessionId, aligned.fromMs, aligned.toMs, tag, markerId)
        val updated = current.markers.map { existing ->
            if (existing.markerId == markerId) {
                existing.copy(
                    peakAtMs = aligned.peakMs,
                    peakAccG = aligned.peakAccG,
                    frameCount = count,
                    pendingForward = false
                )
            } else existing
        }
        dao.updateEventSummary(sessionId, buildEventSummary(updated, current.suppressedAlerts))
        _state.value = _state.value.copy(
            markers = updated,
            pendingForwardTag = if (_state.value.pendingForwardTag == tag) null else _state.value.pendingForwardTag
        )
        context.appGraph.runtime.postMessage("「$tag」波动校准完成（峰值 %.2fg，%d 帧）".format(aligned.peakAccG, count))
    }

    suspend fun undoMarker(markerId: Int) = mutex.withLock {
        val current = _state.value
        val sessionId = current.activeSessionId ?: return@withLock
        flushLocked()
        dao.clearEventMarker(sessionId, markerId)
        val updated = current.markers.filterNot { it.markerId == markerId }
        dao.updateEventSummary(sessionId, buildEventSummary(updated, current.suppressedAlerts))
        _state.value = current.copy(markers = updated, pendingForwardTag = null)
    }

    suspend fun delete(sessionId: Long) = mutex.withLock {
        if (_state.value.activeSessionId == sessionId) stopLocked()
        dao.deleteSession(sessionId)
    }

    suspend fun loadSamples(sessionId: Long): List<TelemetrySampleEntity> = mutex.withLock {
        if (_state.value.activeSessionId == sessionId) flushLocked()
        dao.samples(sessionId)
    }

    suspend fun createCsvShareIntent(sessionId: Long): Intent? = withContext(Dispatchers.IO) {
        flush()
        val session = dao.session(sessionId) ?: return@withContext null
        val rows = dao.samples(sessionId)
        val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val file = File(exportDir, "helmetguard-${session.id}-${session.label}.csv")
        file.bufferedWriter().use { writer ->
            writer.appendLine("receivedAtMs,deviceTimestampMs,sequence,sessionLabel,eventTag,eventMarkerId,wouldTriggerAlarm,alarmTriggerSource,ax,ay,az,totalAccG,linearAccG,jerkGps,gx,gy,gz,totalGyroDps,roll,pitch,yaw,battery,batteryValid,imuHealthy,calibrated,detectorStage,confidence,impactPeakG,orientationChangeDeg,preImpactMotion,postImpactGyroRms,rejection")
            rows.forEach { r ->
                val wouldTrigger = !r.alarmTriggered.isNullOrBlank()
                writer.appendLine(listOf(
                    r.receivedAtMs, r.deviceTimestampMs, r.sequence,
                    session.label, r.eventTag, r.eventMarkerId,
                    wouldTrigger, r.alarmTriggered,
                    r.ax, r.ay, r.az, r.accelerationG, r.linearAccG, r.jerkGps,
                    r.gx, r.gy, r.gz, r.angularSpeedDps,
                    r.roll, r.pitch, r.yaw, r.batteryPercent, r.batteryValid,
                    r.imuHealthy, r.calibrated, r.detectorStage, r.detectorConfidence,
                    r.impactPeakG, r.orientationChangeDeg, r.preImpactMotion, r.postImpactGyroRms,
                    r.rejection
                ).joinToString(",") { csv(it) })
            }
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "HelmetGuard 实验参数 ${session.label}")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private suspend fun flush() = mutex.withLock { flushLocked() }

    private suspend fun flushLocked() {
        if (pending.isEmpty()) return
        val batch = pending.toList()
        dao.insertSamples(batch)
        pending.clear()
        _state.value.activeSessionId?.let { dao.updateCount(it, _state.value.sampleCount) }
    }

    private fun buildEventSummary(markers: List<EventMarkerSummary>, suppressedAlerts: Int = 0): String {
        val parts = mutableListOf<String>()
        if (suppressedAlerts > 0) parts += "触发报警×$suppressedAlerts"
        val completed = markers.filter { !it.pendingForward || it.frameCount > 0 }.ifEmpty { markers }
        if (completed.isNotEmpty()) {
            parts += completed.groupingBy { it.tag }.eachCount().entries.map { "${it.key}×${it.value}" }
        }
        return parts.joinToString(" · ")
    }

    private fun csv(value: Any?): String {
        if (value == null) return ""
        val text = value.toString()
        return if (text.any { it == ',' || it == '"' || it == '\n' }) "\"${text.replace("\"", "\"\"")}\"" else text
    }

    private fun TelemetrySessionEntity.toDomain() = RecordingSession(
        id, startedAtMs, endedAtMs,
        runCatching { RecordingLabel.valueOf(label) }.getOrDefault(RecordingLabel.OTHER),
        notes,
        RecordingChannels(recordAcceleration, recordGyroscope, recordAttitude, recordDeviceState, recordDetectorFeatures),
        sampleCount, deviceName, isSimulation, eventSummary
    )
}
