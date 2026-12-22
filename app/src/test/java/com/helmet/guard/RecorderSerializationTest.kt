package com.helmet.guard

import com.helmet.guard.data.db.*
import com.helmet.guard.data.recording.TelemetryRecorder
import com.helmet.guard.domain.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RecorderSerializationTest {
    private class MemoryDao : TelemetryDao {
        var next = 0L
        var sessionRow: TelemetrySessionEntity? = null
        var onCount: suspend () -> Unit = {}
        var onPage: suspend () -> Unit = {}
        var onSummary: suspend () -> Unit = {}
        var onRecover: suspend () -> Unit = {}
        var pages = 0
        val events = mutableListOf<String>()
        val rows = mutableListOf<TelemetrySampleEntity>()
        var beforeInsert: suspend () -> Unit = {}
        override suspend fun closeAbandonedSessions(endedAtMs: Long) { events += "recover"; onRecover() }
        override fun observeSessions() = flowOf(emptyList<TelemetrySessionEntity>())
        override suspend fun insertSession(entity: TelemetrySessionEntity): Long {
            events += "start ${++next}"
            sessionRow = entity.copy(id = next)
            return next
        }
        override suspend fun insertSamples(entities: List<TelemetrySampleEntity>) {
            beforeInsert()
            entities.forEach { rows += it.copy(id = rows.size + 1L) }
            events += "insert ${entities.first().sessionId} ${entities.size}"
        }
        override suspend fun samples(sessionId: Long): List<TelemetrySampleEntity> {
            events += "read $sessionId"
            return rows.filter { it.sessionId == sessionId }
        }
        override suspend fun updateCount(id: Long, sampleCount: Int) {
            onCount()
            sessionRow = sessionRow!!.copy(sampleCount = sampleCount)
            events += "count $id $sampleCount"
        }
        override suspend fun finishSession(id: Long, endedAtMs: Long, sampleCount: Int) { events += "finish $id $sampleCount" }
        override suspend fun deleteSession(id: Long) {
            events += "delete $id"
            if (sessionRow?.id == id) sessionRow = null
            rows.removeAll { it.sessionId == id }
        }
        override suspend fun session(sessionId: Long): TelemetrySessionEntity? = sessionRow?.takeIf { it.id == sessionId }
        override suspend fun lastSampleId(sessionId: Long) = rows.lastOrNull { it.sessionId == sessionId }?.id ?: 0L
        override suspend fun exportPage(sessionId: Long, afterId: Long, throughId: Long): List<TelemetrySampleEntity> {
            onPage()
            pages++
            return rows.filter { it.sessionId == sessionId && it.id > afterId && it.id <= throughId }.take(500)
        }

        suspend fun transaction(block: suspend () -> Unit) {
            val oldRows = rows.toList()
            val oldSession = sessionRow
            try { block() } catch (e: Throwable) {
                rows.clear()
                rows.addAll(oldRows)
                sessionRow = oldSession
                throw e
            }
        }
        override suspend fun updateEventSummary(id: Long, summary: String) {
            onSummary()
            sessionRow = sessionRow!!.copy(eventSummary = summary)
        }
        override suspend fun samplesInWindow(sessionId: Long, fromMs: Long, toMs: Long): List<TelemetrySampleEntity> = error("unexpected window")
        override suspend fun applyEventTag(sessionId: Long, fromMs: Long, toMs: Long, tag: String, markerId: Int): Int = error("unexpected tag")
        override suspend fun clearEventMarker(sessionId: Long, markerId: Int): Unit = error("unexpected marker")
        override suspend fun markLatestSampleAlarm(sessionId: Long, alarmCode: String): Unit = error("unexpected alarm")
    }

    private val dao = MemoryDao()
    private val warnings = mutableListOf<String>()
    private fun TestScope.recorder() = TelemetryRecorder(dao, backgroundScope, dao::transaction, { warnings += it }) { error("Android access") }
    private suspend fun TelemetryRecorder.begin(simulation: Boolean = false) =
        start(RecordingLabel.NORMAL_RIDE, "", RecordingChannels(), "test", simulation)

    @Test fun detailFlushesOnlyTheRequestedActiveSessionAndNeverDuplicatesRows() = runTest {
        val recorder = recorder()
        val id = recorder.begin()
        recorder.record(TelemetrySample.STATIC, DetectorSnapshot())
        assertTrue(recorder.loadSamples(99).isEmpty())
        assertTrue(dao.rows.isEmpty())
        repeat(2) { assertEquals(id, recorder.loadSamples(id).single().sessionId) }
        assertEquals(listOf("recover", "start 1", "read 99", "insert 1 1", "count 1 1", "read 1", "read 1"), dao.events)
    }

    @Test fun suspendedFlushSerializesDetailDeletionAndSwitchToSimulation() = runTest {
        val recorder = recorder()
        val first = recorder.begin()
        recorder.record(TelemetrySample.STATIC, DetectorSnapshot())
        val release = CompletableDeferred<Unit>()
        dao.beforeInsert = { release.await() }
        val detail = async { recorder.loadSamples(first) }
        runCurrent()
        val deletion = async { recorder.delete(first) }
        val restart = async { recorder.begin(simulation = true) }
        val late = async { recorder.record(TelemetrySample.STATIC.copy(sequence = 9), DetectorSnapshot()) }
        runCurrent()
        assertFalse(detail.isCompleted)
        assertFalse(deletion.isCompleted)
        assertFalse(restart.isCompleted)
        assertFalse(late.isCompleted)
        release.complete(Unit)
        assertEquals(first, detail.await().single().sessionId)
        deletion.await()
        val second = restart.await()
        late.await()
        assertEquals(listOf("recover", "start 1", "insert 1 1", "count 1 1", "read 1",
            "finish 1 1", "delete 1", "start 2"), dao.events)
        recorder.record(TelemetrySample.STATIC.copy(sequence = 10), DetectorSnapshot(), true)
        assertEquals(10, recorder.loadSamples(second).single().sequence)
        assertTrue(recorder.loadSamples(first).isEmpty())
    }

    @Test fun failedInsertLeavesBufferAvailableForRetry() = runTest {
        val recorder = recorder()
        val id = recorder.begin()
        recorder.record(TelemetrySample.STATIC, DetectorSnapshot())
        dao.beforeInsert = { error("disk full") }
        assertEquals("disk full", runCatching { recorder.loadSamples(id) }.exceptionOrNull()?.message)
        assertTrue(dao.rows.isEmpty())
        dao.beforeInsert = {}
        recorder.stop()
        assertEquals(1, recorder.loadSamples(id).size)
        assertFalse(recorder.state.value.isRecording)
    }

    @Test fun hundredthSampleAndOneSecondTimerFlushSeparateBatches() = runTest {
        val recorder = recorder()
        recorder.begin()
        repeat(99) { recorder.record(TelemetrySample.STATIC.copy(sequence = it), DetectorSnapshot()) }
        assertTrue(dao.rows.isEmpty())
        recorder.record(TelemetrySample.STATIC.copy(sequence = 99), DetectorSnapshot())
        assertEquals(100, dao.rows.size)
        recorder.record(TelemetrySample.STATIC.copy(sequence = 100), DetectorSnapshot())
        advanceTimeBy(999)
        assertEquals(100, dao.rows.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals((0..100).toList(), dao.rows.map { it.sequence })
    }

    @Test fun countFailureRollsBackAndFlushRetriesExactlyOnce() = runTest {
        val recorder = recorder()
        val id = recorder.begin()
        recorder.record(TelemetrySample.STATIC, DetectorSnapshot())
        dao.onCount = { error("locked") }
        assertTrue(runCatching { recorder.loadSamples(id) }.isFailure)
        assertTrue(dao.rows.isEmpty())
        assertEquals(0, dao.sessionRow!!.sampleCount)
        dao.onCount = {}
        recorder.stop()
        assertEquals(1, dao.rows.size)
        assertEquals(1, dao.sessionRow!!.sampleCount)
    }

    @Test fun failedPeriodicFlushRetriesWithBackoffAndLoopSurvives() = runTest {
        val recorder = recorder()
        recorder.begin()
        recorder.record(TelemetrySample.STATIC, DetectorSnapshot())
        var tries = 0
        dao.beforeInsert = { if (++tries < 3) error("busy") }
        advanceTimeBy(6999)
        assertEquals(2, tries)
        advanceTimeBy(2)
        assertEquals(1, dao.rows.size)
        recorder.record(TelemetrySample.STATIC, DetectorSnapshot())
        advanceTimeBy(1000)
        assertEquals(2, dao.rows.size)
        assertEquals(1, warnings.size)
    }

    @Test fun fullBufferIsBoundedAndNewSamplesNotFalselyCounted() = runTest {
        val recorder = recorder()
        recorder.begin()
        var attempts = 0
        dao.beforeInsert = { attempts++; error("full") }
        repeat(6500) { index ->
            runCatching { recorder.record(TelemetrySample.STATIC.copy(sequence = index), DetectorSnapshot()) }
        }
        assertEquals(1, attempts)
        assertEquals(6000, recorder.state.value.sampleCount)
        assertEquals(2, warnings.size)
        dao.beforeInsert = {}
        recorder.stop()
        assertEquals((0..5999).toList(), dao.rows.map { it.sequence })
        assertTrue(dao.sessionRow!!.eventSummary.contains("500"))
        recorder.begin()
        recorder.stop()
        assertEquals("", dao.sessionRow!!.eventSummary)
    }

    @Test fun failedAlarmSummaryDoesNotLeavePhantomAlarmInMemoryOrStorage() = runTest {
        val recorder = recorder()
        val id = recorder.begin()
        recorder.record(TelemetrySample.STATIC, DetectorSnapshot())
        dao.onSummary = { error("locked") }
        assertTrue(runCatching { recorder.recordSuppressedHardwareAlert() }.isFailure)
        assertEquals(0, recorder.state.value.suppressedAlerts)
        assertTrue(dao.rows.isEmpty())
        dao.onSummary = {}
        assertNull(recorder.loadSamples(id).single().alarmTriggered)
    }

    @Test fun callerCancellationDuringCommitCannotDuplicateTheBatch() = runTest {
        val recorder = recorder()
        val id = recorder.begin()
        recorder.record(TelemetrySample.STATIC, DetectorSnapshot())
        val release = CompletableDeferred<Unit>()
        dao.onCount = { release.await() }
        val reader = async { recorder.loadSamples(id) }
        runCurrent()
        reader.cancel()
        release.complete(Unit)
        reader.join()
        assertEquals(1, recorder.loadSamples(id).size)
        assertEquals(1, dao.sessionRow!!.sampleCount)
    }

    @Test fun csvWaitsForActiveBufferAndSerializesDeletionAcrossPages() = runTest {
        val recorder = recorder()
        val id = recorder.begin()
        repeat(1003) { recorder.record(TelemetrySample.STATIC.copy(sequence = it), DetectorSnapshot()) }
        val release = CompletableDeferred<Unit>()
        dao.onPage = { release.await() }
        val text = StringBuilder()
        val export = async { recorder.writeCsv(id, text) }
        runCurrent()
        val deletion = async { recorder.delete(id) }
        runCurrent()
        assertFalse(deletion.isCompleted)
        release.complete(Unit)
        assertTrue(export.await())
        deletion.await()
        assertEquals(1004, text.lines().count { it.isNotBlank() })
        assertEquals(3, dao.pages)
        assertFalse(recorder.writeCsv(id, StringBuilder()))
    }

    @Test fun csvDoesNotBlockCaptureOrIncludeLaterAppends() = runTest {
        val recorder = recorder()
        val id = recorder.begin()
        recorder.record(TelemetrySample.STATIC, DetectorSnapshot())
        val release = CompletableDeferred<Unit>()
        dao.onPage = { release.await() }
        val text = StringBuilder()
        val export = async { recorder.writeCsv(id, text) }
        runCurrent()
        repeat(100) { recorder.record(TelemetrySample.STATIC, DetectorSnapshot()) }
        release.complete(Unit)
        assertTrue(export.await())
        assertEquals(2, text.lines().count { it.isNotBlank() })
        assertEquals(101, dao.rows.size)
    }

    @Test fun shortCsvReadCannotPublishHeaderOnly() = runTest {
        val recorder = recorder()
        val id = recorder.begin()
        recorder.record(TelemetrySample.STATIC, DetectorSnapshot())
        dao.onPage = { dao.rows.clear() }
        assertTrue(runCatching { recorder.writeCsv(id, StringBuilder()) }.isFailure)
    }

    @Test fun failedRecoveryIsRetriedBeforeNewSessionAndNeverAfterIt() = runTest {
        var attempts = 0
        dao.onRecover = { if (++attempts == 1) error("locked") }
        val recorder = recorder()
        recorder.begin()
        recorder.begin()
        assertEquals(listOf("recover", "recover", "start 1", "finish 1 0", "start 2"), dao.events)
    }

    @Test fun stopDuringDiskFailureFreezesSessionAndRetriesUntilClosed() = runTest {
        val recorder = recorder()
        recorder.begin()
        recorder.record(TelemetrySample.STATIC, DetectorSnapshot())
        dao.onSummary = { error("locked") }
        recorder.stop()
        recorder.record(TelemetrySample.STATIC.copy(sequence = 3), DetectorSnapshot())
        assertEquals(1, recorder.state.value.sampleCount)
        assertEquals(1, dao.rows.size)
        assertTrue(warnings.isNotEmpty())
        dao.onSummary = {}
        advanceTimeBy(3000)
        assertFalse(recorder.state.value.isRecording)
        assertEquals(1, dao.rows.size)
        assertEquals(1, dao.events.count { it.startsWith("finish") })
    }

    @Test fun cannotSwitchSessionsOverFailedPendingSave() = runTest {
        val recorder = recorder()
        val id = recorder.begin()
        recorder.record(TelemetrySample.STATIC, DetectorSnapshot())
        dao.beforeInsert = { error("busy") }
        assertEquals(0L, recorder.begin(true))
        assertEquals(id, recorder.state.value.activeSessionId)
        assertFalse(recorder.isSimulationRecording)
        dao.beforeInsert = {}
        assertEquals(2L, recorder.begin(true))
        assertEquals(id, dao.rows.single().sessionId)
    }

    @Test fun tagAndUndoFailuresSurfaceWarningsWithoutMutation() = runTest {
        val recorder = recorder()
        recorder.begin()
        assertEquals("标签未保存", recorder.markRoadEvent("tag"))
        recorder.undoMarker(1)
        assertEquals(2, warnings.size)
        assertTrue(recorder.state.value.markers.isEmpty())
    }

    @Test fun largeDetailsUseAllRowsForStatisticsAndBoundChartAndAlarmLists() = runTest {
        val recorder = recorder()
        val id = recorder.begin()
        repeat(2000) { index ->
            recorder.record(TelemetrySample.STATIC.copy(az = if (index == 1999) 11f else 1f, gx = index.toFloat()),
                DetectorSnapshot(), alarmTriggered = if (index % 100 == 0) "test" else null)
        }
        for (i in 499..501) dao.rows[i] = dao.rows[i].copy(eventMarkerId = 4, eventTag = "tag")
        val details = recorder.loadDetails(id)
        assertEquals(4, dao.pages)
        assertFalse(dao.events.contains("read 1"))
        assertEquals(180, details.acceleration.size)
        assertEquals(180, details.gyro.size)
        assertEquals(11f, details.peakAcceleration)
        assertEquals(1999f, details.peakGyro)
        assertEquals(1.005, details.averageAcceleration!!, 1e-8)
        assertEquals(20, details.alarmCount)
        assertEquals(8, details.alarms.size)
        assertEquals(3, details.tags.single().frames)
    }

    @Test fun disabledChannelsProvideNoInventedStatistics() = runTest {
        val recorder = recorder()
        val id = recorder.start(RecordingLabel.OTHER, "", RecordingChannels(acceleration = false, gyroscope = false), "test", false)
        recorder.record(TelemetrySample.STATIC, DetectorSnapshot())
        val details = recorder.loadDetails(id)
        assertEquals(1, details.frames)
        assertNull(details.averageAcceleration)
        assertNull(details.peakAcceleration)
        assertTrue(details.gyro.isEmpty())
    }

    @Test fun csvExportsIna219PowerColumnsWhenReported() = runTest {
        val recorder = recorder()
        val id = recorder.begin()
        recorder.record(
            TelemetrySample.STATIC.copy(
                powerReported = true,
                powerValid = true,
                voltageMv = 3894,
                currentMa = 55.2f,
                powerMw = 215.0f
            ),
            DetectorSnapshot()
        )
        val csv = StringBuilder()
        assertTrue(recorder.writeCsv(id, csv))
        val lines = csv.lines().filter { it.isNotBlank() }
        assertEquals(2, lines.size)
        val headers = lines[0].split(",")
        val values = lines[1].split(",")
        val map = headers.zip(values).toMap()
        assertEquals("true", map["powerValid"])
        assertEquals("3894", map["voltageMv"])
        assertEquals("55.2", map["currentMa"])
        assertEquals("215.0", map["powerMw"])
    }
}
