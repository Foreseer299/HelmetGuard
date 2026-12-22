package com.helmet.guard.data.recording

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import androidx.room.withTransaction
import com.helmet.guard.data.db.GuardDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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

class TelemetryRecorder internal constructor(
    private val dao: TelemetryDao,
    private val scope: CoroutineScope,
    private val transaction: suspend (suspend () -> Unit) -> Unit = { it() },
    private val warn: (String) -> Unit = {},
    private val getContext: () -> Context
) {
    constructor(context: Context, database: GuardDatabase) : this(
        database.telemetry(), CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ ->
            context.appGraph.runtime.postMessage("参数记录未保存，请检查存储空间")
        }), { block -> database.withTransaction { block() } },
        { message -> context.appGraph.runtime.postMessage(message) }, { context }
    )

    private val mutex = Mutex()
    private val exportMutex = Mutex()
    private var editRevision = 0L
    private var recoveryComplete = false
    @Volatile private var failures = 0
    private var dropped = 0L
    private var closingAtMs: Long? = null

    // The DB must commit before mutating the in-memory mirror, even if the caller leaves the screen.
    private suspend fun commit(block: suspend () -> Unit) {
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) { transaction(block) }
    }

    private suspend fun recover() {
        if (!recoveryComplete) {
            dao.closeAbandonedSessions(System.currentTimeMillis())
            recoveryComplete = true
        }
    }
    @Volatile private var recordingSimulation = false
    val isSimulationRecording: Boolean get() = _state.value.isRecording && recordingSimulation
    private val pending = mutableListOf<TelemetrySampleEntity>()
    private var previousSample: TelemetrySample? = null
    private var nextMarkerId = 1
    private var forwardMarkerJob: Job? = null
    private val _state = MutableStateFlow(RecordingState())
    val state: StateFlow<RecordingState> = _state.asStateFlow()
    private val recoveryJob = scope.launch {
        try {
            recover()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            warn("上次记录暂未恢复，下次录制前重试")
        }
    }

    val sessions: StateFlow<List<RecordingSession>> = dao.observeSessions().map { rows ->
        rows.map { it.toDomain() }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    init {
        scope.launch {
            while (isActive) {
                delay(1_000L shl failures.coerceIn(0, 5))
                try {
                    mutex.withLock { if (closingAtMs != null) stopLocked() else flushLocked() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // flushLocked retains the batch. Do not retry at the IMU frame rate.
                }
            }
        }
    }

    // User actions are launched directly by the screen. Surface storage errors without
    // crashing its scope, while retaining coroutine cancellation and the last good session.
    private suspend fun <T> userAction(fallback: T, message: String, action: suspend () -> T): T =
        try {
            mutex.withLock { action() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            warn(message)
            fallback
        }

    /** Returns a positive Room id, or zero if storage prevented the start. */
    suspend fun start(
        label: RecordingLabel,
        notes: String,
        channels: RecordingChannels,
        deviceName: String,
        isSimulation: Boolean
    ): Long {
        recoveryJob.join()
        require(channels.hasAny) { "至少选择一项记录参数" }
        return userAction(0L, "无法开始录制，请检查存储空间") {
            recover()
            stopLocked()
            val now = System.currentTimeMillis()
            val session = TelemetrySessionEntity(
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
            val id = withContext(NonCancellable) { dao.insertSession(session) }
            dropped = 0
            recordingSimulation = isSimulation
            previousSample = null
            nextMarkerId = 1
            _state.value = RecordingState(id, now, 0, channels, label)
            id
        }
    }

    suspend fun stop() = userAction(Unit, "正在等待存储恢复，停止保存将自动重试") { stopLocked() }

    private suspend fun stopLocked() {
        val current = _state.value
        val id = current.activeSessionId ?: return
        val ended = closingAtMs ?: System.currentTimeMillis().also { closingAtMs = it }
        flushLocked()
        val summary = buildEventSummary(current.markers, current.suppressedAlerts)
        try {
            commit {
                dao.updateEventSummary(id, summary)
                dao.finishSession(id, ended, current.sampleCount)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failures = (failures + 1).coerceAtMost(5)
            throw error
        }
        failures = 0
        closingAtMs = null
        forwardMarkerJob?.cancel()
        forwardMarkerJob = null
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
        mutex.withLock {
            val latest = _state.value
            if (closingAtMs != null || latest.activeSessionId != sessionId || recordingSimulation != isSimulation) return@withLock
            if (pending.size >= MAX_PENDING) {
                if (dropped++ == 0L) warn("存储持续不可写，录制缓冲已满，部分新样本未保存")
                return@withLock
            }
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
                alarmTriggered = alarmTriggered,
                powerValid = sample.powerValid.takeIf { c.deviceState && sample.powerReported },
                voltageMv = sample.voltageMv.takeIf { c.deviceState && sample.powerReported && sample.powerValid },
                currentMa = sample.currentMa.takeIf { c.deviceState && sample.powerReported && sample.powerValid },
                powerMw = sample.powerMw.takeIf { c.deviceState && sample.powerReported && sample.powerValid }
            )
            previousSample = sample
            pending += row
            val extraSuppressed = if (alarmTriggered != null) 1 else 0
            _state.value = latest.copy(
                sampleCount = latest.sampleCount + 1,
                suppressedAlerts = latest.suppressedAlerts + extraSuppressed
            )
            if (pending.size >= 100 && failures == 0) flushLocked()
        }
    }

    suspend fun recordSuppressedHardwareAlert(code: String = "HELMET_HARDWARE") = mutex.withLock {
        val current = _state.value
        val sessionId = current.activeSessionId ?: return@withLock
        if (closingAtMs != null) return@withLock
        val nextSuppressed = current.suppressedAlerts + 1
        val batch = pending.toMutableList()
        if (batch.isNotEmpty()) {
            val previous = batch.last()
            val merged = when (previous.alarmTriggered) {
                null, "", code -> code
                else -> "PHONE_AND_HARDWARE"
            }
            batch[batch.lastIndex] = previous.copy(alarmTriggered = merged)
        }
        commit {
            if (batch.isEmpty()) dao.markLatestSampleAlarm(sessionId, code)
            else {
                dao.insertSamples(batch)
                dao.updateCount(sessionId, current.sampleCount)
            }
            dao.updateEventSummary(sessionId, buildEventSummary(current.markers, nextSuppressed))
        }
        editRevision++
        pending.clear()
        failures = 0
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
    ): String = userAction("标签未保存", "标签未保存，请检查存储空间") {
        if (closingAtMs != null) return@userAction "记录正在停止"
        val cleaned = tag.trim()
        val current = _state.value
        val sessionId = current.activeSessionId ?: return@userAction "请先开始记录后再打标签"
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
        return@userAction when (val aligned = EventWaveAligner.alignOnTap(wavePoints, nowMs, lookbackEnabled, lookbackMs, forwardMs)) {
            is WaveAlignmentResult.Aligned -> {
                var count = 0
                var updatedMarkers = current.markers
                commit {
                    count = dao.applyEventTag(sessionId, aligned.fromMs, aligned.toMs, cleaned, markerId)
                    val marker = EventMarkerSummary(
                        markerId = markerId,
                        tag = cleaned,
                        tappedAtMs = nowMs,
                        peakAtMs = aligned.peakMs,
                        peakAccG = aligned.peakAccG,
                        frameCount = count
                    )
                    updatedMarkers = (listOf(marker) + current.markers).take(30)
                    dao.updateEventSummary(sessionId, buildEventSummary(updatedMarkers, current.suppressedAlerts))
                }
                editRevision++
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
        if (closingAtMs != null || current.activeSessionId != sessionId) return@withLock
        if (current.markers.none { it.markerId == markerId }) return@withLock
        flushLocked()
        val endMs = System.currentTimeMillis()
        val rows = dao.samplesInWindow(sessionId, tappedAtMs - 1_000L, endMs)
        val points = rows.map {
            WavePoint(it.receivedAtMs, it.accelerationG ?: 1f, it.angularSpeedDps ?: 0f)
        }
        val aligned = EventWaveAligner.alignForwardWindow(points, tappedAtMs)
        var updated = current.markers
        var count = 0
        commit {
            count = dao.applyEventTag(sessionId, aligned.fromMs, aligned.toMs, tag, markerId)
            updated = current.markers.map { existing ->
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
        }
        editRevision++
        _state.value = _state.value.copy(
            markers = updated,
            pendingForwardTag = if (_state.value.pendingForwardTag == tag) null else _state.value.pendingForwardTag
        )
        getContext().appGraph.runtime.postMessage("「$tag」波动校准完成（峰值 %.2fg，%d 帧）".format(aligned.peakAccG, count))
    }

    suspend fun undoMarker(markerId: Int) = userAction(Unit, "撤销未保存，请检查存储空间") {
        if (closingAtMs != null) return@userAction
        val current = _state.value
        val sessionId = current.activeSessionId ?: return@userAction
        flushLocked()
        val updated = current.markers.filterNot { it.markerId == markerId }
        commit {
            dao.clearEventMarker(sessionId, markerId)
            dao.updateEventSummary(sessionId, buildEventSummary(updated, current.suppressedAlerts))
        }
        editRevision++
        _state.value = current.copy(markers = updated, pendingForwardTag = null)
    }

    suspend fun delete(sessionId: Long) = exportMutex.withLock {
        mutex.withLock {
            if (_state.value.activeSessionId == sessionId) stopLocked()
            dao.deleteSession(sessionId)
        }
    }

    suspend fun loadSamples(sessionId: Long): List<TelemetrySampleEntity> = mutex.withLock {
        if (_state.value.activeSessionId == sessionId) flushLocked()
        dao.samples(sessionId)
    }

    // Pin a high water mark and serialize deletion. Appending new samples may continue during I/O.
    private suspend fun readSnapshot(
        sessionId: Long, begin: (TelemetrySessionEntity) -> Unit, consume: (TelemetrySampleEntity) -> Unit
    ): Boolean = exportMutex.withLock export@{
        val (session, throughId, revision) = mutex.withLock {
            if (_state.value.activeSessionId == sessionId) flushLocked()
            val row = dao.session(sessionId) ?: return@export false
            Triple(row, dao.lastSampleId(sessionId), editRevision)
        }
        var last = 0L
        var written = 0
        begin(session)
        while (last < throughId) {
            currentCoroutineContext().ensureActive()
            val rows = dao.exportPage(sessionId, last, throughId)
            check(rows.isNotEmpty())
            rows.forEach { r ->
                check(r.id > last && r.id <= throughId && r.sessionId == sessionId)
                last = r.id
                written++
                consume(r)
            }
        }
        check(written == session.sampleCount && mutex.withLock { editRevision == revision }) {
            "Recording changed during export"
        }
        true
    }

    internal suspend fun loadDetails(sessionId: Long): RecordingDetails {
        var summary = RecordingDetails()
        readSnapshot(sessionId, { summary = RecordingDetails(it.sampleCount) }) { summary.add(it) }
        return summary
    }

    internal suspend fun writeCsv(sessionId: Long, writer: Appendable): Boolean {
        var label = ""
        return readSnapshot(sessionId, { session ->
            label = session.label
            writer.appendLine("receivedAtMs,deviceTimestampMs,sequence,sessionLabel,eventTag,eventMarkerId,wouldTriggerAlarm,alarmTriggerSource,ax,ay,az,totalAccG,linearAccG,jerkGps,gx,gy,gz,totalGyroDps,roll,pitch,yaw,battery,batteryValid,powerValid,voltageMv,currentMa,powerMw,imuHealthy,calibrated,detectorStage,confidence,impactPeakG,orientationChangeDeg,preImpactMotion,postImpactGyroRms,rejection")
        }) { r ->
            val wouldTrigger = !r.alarmTriggered.isNullOrBlank()
            writer.appendLine(listOf(
                r.receivedAtMs, r.deviceTimestampMs, r.sequence,
                label, r.eventTag, r.eventMarkerId,
                wouldTrigger, r.alarmTriggered,
                r.ax, r.ay, r.az, r.accelerationG, r.linearAccG, r.jerkGps,
                r.gx, r.gy, r.gz, r.angularSpeedDps,
                r.roll, r.pitch, r.yaw, r.batteryPercent, r.batteryValid,
                r.powerValid, r.voltageMv, r.currentMa, r.powerMw,
                r.imuHealthy, r.calibrated, r.detectorStage, r.detectorConfidence,
                r.impactPeakG, r.orientationChangeDeg, r.preImpactMotion, r.postImpactGyroRms,
                r.rejection
            ).joinToString(",") { csv(it) })
        }
    }

    suspend fun createCsvShareIntent(sessionId: Long): Intent? = withContext(Dispatchers.IO) {
        val context = getContext()
        val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val file = File.createTempFile("helmetguard-$sessionId-", ".csv", exportDir)
        var completed = false
        try {
            completed = file.bufferedWriter().use { writeCsv(sessionId, it) }
            if (!completed) return@withContext null
        } finally {
            if (!completed) file.delete()
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "HelmetGuard 实验参数 $sessionId")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private suspend fun flushLocked() {
        if (pending.isEmpty()) return
        val id = checkNotNull(_state.value.activeSessionId)
        val batch = pending.toList()
        try {
            commit {
                dao.insertSamples(batch)
                dao.updateCount(id, _state.value.sampleCount)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (failures == 0) warn("参数记录写入失败，保留缓冲并自动重试")
            failures = (failures + 1).coerceAtMost(5)
            throw error
        }
        pending.clear()
        failures = 0
    }

    private companion object { const val MAX_PENDING = 6000 }

    private fun buildEventSummary(markers: List<EventMarkerSummary>, suppressedAlerts: Int = 0): String {
        val parts = mutableListOf<String>()
        if (dropped > 0) parts += "未保存样本×$dropped"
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
        return if (text.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"${text.replace("\"", "\"\"")}\"" else text
    }

    private fun TelemetrySessionEntity.toDomain() = RecordingSession(
        id, startedAtMs, endedAtMs,
        runCatching { RecordingLabel.valueOf(label) }.getOrDefault(RecordingLabel.OTHER),
        notes,
        RecordingChannels(recordAcceleration, recordGyroscope, recordAttitude, recordDeviceState, recordDetectorFeatures),
        sampleCount, deviceName, isSimulation, eventSummary
    )
}
