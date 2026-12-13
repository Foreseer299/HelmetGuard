package com.helmet.guard

import com.helmet.guard.core.detector.*
import com.helmet.guard.domain.*
import org.junit.Assert.*
import org.junit.Test

class DetectorContinuityTest {
    private val engine = AdvancedAccidentDetector()
    private fun frame(time: Long, acc: Float = 1f, roll: Float = 0f, spin: Float = 0f) =
        TelemetrySample.STATIC.copy(receivedElapsedMs = time, receivedAtMs = 10000 + time,
            az = acc, roll = roll, gx = spin)

    @Test fun nonFiniteAxesAndOverflowNeverCreateCandidates() {
        for (value in listOf(Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY)) {
            val sample = frame(1, 8f)
            for (invalid in listOf(sample.copy(ax = value), sample.copy(ay = value), sample.copy(az = value),
                sample.copy(gx = value), sample.copy(gy = value), sample.copy(gz = value),
                sample.copy(roll = value), sample.copy(pitch = value), sample.copy(yaw = value), sample.copy(ax = Float.MAX_VALUE))) {
                val result = engine.process(invalid)
                assertNull(result.incident)
                assertEquals(DetectorStage.IDLE, result.snapshot.stage)
                assertEquals(0f, result.snapshot.confidence)
            }
        }
    }

    @Test fun invalidFrameAbortsStillnessAndCannotResurrectImpact() {
        engine.process(frame(0, 8f, spin = 800f))
        repeat(24) { engine.process(frame(50L + it * 50L)) }
        assertEquals(DetectorStage.VERIFYING_STILLNESS, engine.currentSnapshot().stage)
        engine.process(frame(1250).copy(gy = Float.NaN))
        repeat(100) { assertNull(engine.process(frame(1300L + it * 50L)).incident) }
        assertEquals(DetectorStage.IDLE, engine.currentSnapshot().stage)
    }

    @Test fun oneHundredHzCannotSlidePastStillnessDeadline() {
        engine.process(frame(0, 8f, spin = 600f))
        for (i in 1..469) assertNull(engine.process(frame(i * 10L)).incident)
        val incident = engine.process(frame(4700)).incident
        assertNotNull(incident)
        assertEquals(471, incident!!.features.sampleCount)
    }

    @Test fun changingSampleRatesStillUseElapsedTime() {
        engine.process(frame(0, 8f, spin = 600f))
        for (i in 1..24) engine.process(frame(i * 50L))
        for (i in 1..699) assertNull(engine.process(frame(1200 + i * 5L)).incident)
        assertNotNull(engine.process(frame(4700)).incident)
    }

    @Test fun sustainedZeroGravityCannotConfirmRest() {
        engine.process(frame(0, 8f, spin = 600f))
        for (i in 1..100) assertNull(engine.process(frame(i * 50L, 0f)).incident)
        assertEquals(RejectionReason.STALE_DATA, engine.currentSnapshot().lastRejection)
    }

    @Test fun shortFreeFallSurvivesLongObservationAtFiftyHz() {
        repeat(45) { engine.process(frame(it * 20L)) }
        repeat(5) { engine.process(frame(900 + it * 20L, 0f)) }
        engine.process(frame(1000, 4.7f, 65f, 500f))
        for (i in 1..60) engine.process(frame(1000 + i * 20L, roll = 65f))
        assertEquals(80L, engine.currentSnapshot().features.freeFallDurationMs)
        for (i in 61..235) assertNull(engine.process(frame(1000 + i * 20L, roll = 65f)).incident)
        assertEquals(RejectionReason.HELMET_DROP_LIKELY, engine.currentSnapshot().lastRejection)
    }

    @Test fun oppositeSignsAtAngleSeamDoNotInventHalfTurn() {
        repeat(20) { engine.process(frame(it * 50L, roll = if (it % 2 == 0) 179f else -179f)) }
        engine.process(frame(1000, 4.5f, 179f))
        repeat(24) { engine.process(frame(1050 + it * 50L, roll = -179f)) }
        assertEquals(RejectionReason.SPEED_BUMP_LIKELY, engine.currentSnapshot().lastRejection)
    }

    @Test fun resetAndCalibrationDropOldBaselineAndMotion() {
        for (reset in listOf<() -> Unit>({ engine.reset() }, { engine.process(frame(950).copy(calibrated = false)) },
            { engine.process(frame(950).copy(imuHealthy = false)) }, { engine.updateConfig(DetectorConfig()) })) {
            engine.reset()
            repeat(18) { engine.process(frame(it * 50L, roll = 100f, spin = 200f)) }
            reset()
            engine.process(frame(1000, 4.5f))
            val features = engine.process(frame(1050)).snapshot.features
            assertEquals(0f, features.orientationChangeDeg)
            assertEquals(0f, features.preImpactMotionScore)
        }
    }

    @Test fun zeroTimestampCountsAndLargeGapStartsCleanWindow() {
        engine.process(frame(0, 8f))
        engine.process(frame(501))
        assertEquals(RejectionReason.STALE_DATA, engine.currentSnapshot().lastRejection)
        assertEquals(DetectorStage.IDLE, engine.currentSnapshot().stage)
    }

    @Test fun duplicateClockDoesNotGrowObservationOrInjectMoreImpacts() {
        engine.process(frame(1000, 4f))
        repeat(2000) { engine.process(frame(1000, 9f, 90f, 1000f)) }
        val features = engine.process(frame(1100)).snapshot.features
        assertEquals(2, features.sampleCount)
        assertEquals(4f, features.peakAccelerationG)
    }

    @Test fun regressedAndNegativeTimestampsAreRejectedEvenOnImpact() {
        engine.process(frame(1000, 8f))
        for (time in listOf(999L, -1L, Long.MIN_VALUE)) {
            val result = engine.process(frame(time, 8f))
            assertEquals(RejectionReason.STALE_DATA, result.snapshot.lastRejection)
            assertEquals(DetectorStage.IDLE, result.snapshot.stage)
        }
    }

    @Test fun activeCountdownOwnsCooldownUntilExplicitRelease() {
        engine.markCountdownActive()
        engine.process(frame(1000).copy(calibrated = false))
        assertEquals(DetectorStage.COOLDOWN, engine.process(frame(9000, 9f)).snapshot.stage)
        engine.reset()
        assertEquals(DetectorStage.OBSERVING, engine.process(frame(9010, 9f)).snapshot.stage)
    }

    @Test fun testModeCandidateCannotCompleteInLiveMode() {
        val guard = GuardedDetector(engine)
        val testing = GuardMode(true, true, 10)
        guard.process(frame(0, 8f), testing)
        assertFalse(testing.permitsAutomaticAlarm)
        val live = testing.changed(testing = false)
        assertTrue(live.permitsAutomaticAlarm)
        assertEquals(DetectorStage.IDLE, guard.process(frame(50), live).snapshot.stage)
    }

    @Test fun offOnBetweenFramesInvalidatesCandidateButIdempotentStartDoesNot() {
        val guard = GuardedDetector(engine)
        val live = GuardMode(true, false, 3)
        guard.process(frame(0, 8f), live)
        assertEquals(DetectorStage.OBSERVING, guard.process(frame(50), live.changed(monitoring = true)).snapshot.stage)
        val off = live.changed(monitoring = false)
        assertFalse(off.permitsAutomaticAlarm)
        assertEquals(DetectorStage.IDLE, guard.process(frame(100), off.changed(monitoring = true)).snapshot.stage)
        assertEquals("守护未开启", guard.process(frame(150, 8f), off).snapshot.label)
    }
}
