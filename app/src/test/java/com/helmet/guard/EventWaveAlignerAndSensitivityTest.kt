package com.helmet.guard

import com.helmet.guard.core.detector.AdvancedAccidentDetector
import com.helmet.guard.core.detector.toDetectorConfig
import com.helmet.guard.data.recording.EventWaveAligner
import com.helmet.guard.data.recording.WaveAlignmentResult
import com.helmet.guard.data.recording.WavePoint
import com.helmet.guard.domain.DetectorStage
import com.helmet.guard.domain.SensitivityMode
import com.helmet.guard.domain.TelemetrySample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EventWaveAlignerAndSensitivityTest {
    @Test fun `retrospective tap locks onto recent bump wave envelope`() {
        val base = 100_000L
        val points = (0..200).map { i ->
            val t = base + i * 50L // 10 seconds stream
            // Bump occurs around i = 80..90 (t = 104_000..104_500), user taps at t = 110_000 (6s later)
            val acc = when (i) {
                in 82..88 -> 2.85f
                80, 81, 89, 90 -> 1.45f
                else -> 1.02f
            }
            val gyro = if (i in 80..90) 140f else 8f
            WavePoint(t, acc, gyro)
        }
        val result = EventWaveAligner.alignOnTap(points, tapTimeMs = base + 200 * 50L)
        assertTrue(result is WaveAlignmentResult.Aligned)
        val aligned = result as WaveAlignmentResult.Aligned
        assertEquals(2.85f, aligned.peakAccG, 0.01f)
        assertTrue(aligned.peakMs in (base + 82 * 50L)..(base + 88 * 50L))
        // Envelope covers the bump + context pad, not the entire 10s flat stream
        assertTrue(aligned.fromMs >= base + 70 * 50L)
        assertTrue(aligned.toMs <= base + 100 * 50L)
    }

    @Test fun `pre-bump tap on calm road arms forward wave capture and locks onto upcoming spike`() {
        val tap = 200_000L
        val calmBefore = (0..60).map { i -> WavePoint(tap - (60 - i) * 50L, 1.01f, 5f) }
        val onTap = EventWaveAligner.alignOnTap(calmBefore, tap)
        assertTrue(onTap is WaveAlignmentResult.AwaitForwardWave)

        val forward = (0..100).map { i ->
            val t = tap + i * 50L
            val acc = if (i in 40..46) 3.10f else 1.00f
            WavePoint(t, acc, if (i in 40..46) 160f else 6f)
        }
        val aligned = EventWaveAligner.alignForwardWindow(forward, tap)
        assertEquals(3.10f, aligned.peakAccG, 0.01f)
        assertTrue(aligned.peakMs in (tap + 40 * 50L)..(tap + 46 * 50L))
    }

    @Test fun `coalesced ble frames sharing identical elapsed millisecond do not reset detector`() {
        val detector = AdvancedAccidentDetector()
        val first = TelemetrySample(
            deviceTimestampMs = 1000, receivedElapsedMs = 5000, receivedAtMs = 10_000,
            ax = 0f, ay = 0f, az = 4.5f, gx = 320f, gy = 0f, gz = 0f,
            roll = 0f, pitch = 0f, yaw = 0f, batteryPercent = 100, imuHealthy = true, calibrated = true
        )
        val secondSameMs = first.copy(deviceTimestampMs = 1048, receivedElapsedMs = 5000, sequence = 1)
        detector.process(first)
        val afterSecond = detector.process(secondSameMs)
        assertEquals(DetectorStage.OBSERVING, afterSecond.snapshot.stage)
        assertNotEquals(com.helmet.guard.domain.RejectionReason.STALE_DATA, afterSecond.snapshot.lastRejection)
        assertTrue(afterSecond.snapshot.confidence > 0f)
    }

    @Test fun `sensitivity presets order thresholds from strict to relaxed`() {
        val strict = SensitivityMode.STRICT.toDetectorConfig()
        val balanced = SensitivityMode.BALANCED.toDetectorConfig()
        val relaxed = SensitivityMode.RELAXED.toDetectorConfig()
        assertTrue(strict.impactThresholdG < balanced.impactThresholdG)
        assertTrue(balanced.impactThresholdG < relaxed.impactThresholdG)
        assertTrue(strict.triggerScore < balanced.triggerScore)
        assertTrue(balanced.triggerScore < relaxed.triggerScore)
    }

    @Test fun `disabling lookback ignores past spikes and uses custom forward window`() {
        val tap = 300_000L
        val recentWithHugeBump = listOf(
            WavePoint(tap - 2_000L, 4.5f, 300f),
            WavePoint(tap - 1_000L, 1.0f, 5f)
        )
        val result = EventWaveAligner.alignOnTap(
            recentPoints = recentWithHugeBump,
            tapTimeMs = tap,
            lookbackEnabled = false,
            lookbackWindowMs = 25_000L,
            forwardWindowMs = 18_000L
        )
        assertTrue(result is WaveAlignmentResult.AwaitForwardWave)
        assertEquals(tap + 18_000L, (result as WaveAlignmentResult.AwaitForwardWave).deadlineMs)
    }

    @Test fun `low battery alert fires at 10 percent without spamming and resets on recharge`() {
        val store = RuntimeStore()
        val base = TelemetrySample.STATIC
        // 11% -> no alert
        assertEquals(false, store.evaluateBattery(base.copy(batteryPercent = 11), "HelmetGuard-S3"))
        org.junit.Assert.assertNull(store.lowBatteryAlert.value)
        // 10% -> fires once
        assertTrue(store.evaluateBattery(base.copy(batteryPercent = 10), "HelmetGuard-S3"))
        assertEquals(10, store.lowBatteryAlert.value?.percent)
        store.dismissLowBatteryAlert()
        // 9% -> does not spam again
        assertEquals(false, store.evaluateBattery(base.copy(batteryPercent = 9), "HelmetGuard-S3"))
        // 5% -> critical threshold fires one more reminder
        assertTrue(store.evaluateBattery(base.copy(batteryPercent = 5), "HelmetGuard-S3"))
        store.dismissLowBatteryAlert()
        // Recharged to 18% -> resets hysteresis so next drop to 9% warns again
        assertEquals(false, store.evaluateBattery(base.copy(batteryPercent = 18), "HelmetGuard-S3"))
        assertTrue(store.evaluateBattery(base.copy(batteryPercent = 9), "HelmetGuard-S3"))
    }

    @Test fun `remote version comparison handles semver and versionCode accurately`() {
        assertTrue(com.helmet.guard.core.update.AppUpdateManager.isRemoteNewer("2.6.1", 66, "2.6.0", 65))
        assertTrue(com.helmet.guard.core.update.AppUpdateManager.isRemoteNewer("v2.7.0", null, "2.6.0", 65))
        assertEquals(false, com.helmet.guard.core.update.AppUpdateManager.isRemoteNewer("2.6.0", 65, "2.6.0", 65))
        assertEquals(false, com.helmet.guard.core.update.AppUpdateManager.isRemoteNewer("2.5.0", null, "2.6.0", 65))
    }
}
