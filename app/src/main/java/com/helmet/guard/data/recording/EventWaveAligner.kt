package com.helmet.guard.data.recording

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class WavePoint(
    val timestampMs: Long,
    val accelerationG: Float,
    val angularSpeedDps: Float
) {
    val energy: Float get() = abs(accelerationG - 1.0f) + (angularSpeedDps / 180f)
}

sealed interface WaveAlignmentResult {
    data class Aligned(
        val fromMs: Long,
        val toMs: Long,
        val peakMs: Long,
        val peakAccG: Float
    ) : WaveAlignmentResult

    data class AwaitForwardWave(
        val tappedAtMs: Long,
        val deadlineMs: Long
    ) : WaveAlignmentResult
}

/**
 * Calibrates a road-condition button tap onto the nearest IMU shock/rotation wave envelope.
 * Supports toggling retrospective lookback ON/OFF and customizing both lookback & forward windows.
 */
object EventWaveAligner {
    const val DEFAULT_LOOKBACK_WINDOW_MS = 25_000L
    const val DEFAULT_FORWARD_WINDOW_MS = 8_000L
    private const val SIGNIFICANT_ENERGY_THRESHOLD = 0.32f
    private const val CONTEXT_PAD_MS = 350L
    private const val MAX_HALF_SPAN_MS = 3_000L

    fun alignOnTap(
        recentPoints: List<WavePoint>,
        tapTimeMs: Long,
        lookbackEnabled: Boolean = true,
        lookbackWindowMs: Long = DEFAULT_LOOKBACK_WINDOW_MS,
        forwardWindowMs: Long = DEFAULT_FORWARD_WINDOW_MS
    ): WaveAlignmentResult {
        if (!lookbackEnabled || lookbackWindowMs <= 0L) {
            return WaveAlignmentResult.AwaitForwardWave(tapTimeMs, tapTimeMs + forwardWindowMs)
        }
        val windowStart = tapTimeMs - lookbackWindowMs
        val candidates = recentPoints.filter { it.timestampMs in windowStart..tapTimeMs }
        if (candidates.isEmpty()) {
            return WaveAlignmentResult.AwaitForwardWave(tapTimeMs, tapTimeMs + forwardWindowMs)
        }
        val peakIndex = candidates.indices.maxByOrNull { idx ->
            val p = candidates[idx]
            val ageSec = ((tapTimeMs - p.timestampMs).coerceAtLeast(0L)) / 1_000f
            val recencyFactor = 1f - (ageSec / 60f).coerceIn(0f, 0.25f)
            p.energy * recencyFactor
        } ?: return WaveAlignmentResult.AwaitForwardWave(tapTimeMs, tapTimeMs + forwardWindowMs)

        val peak = candidates[peakIndex]
        if (peak.energy < SIGNIFICANT_ENERGY_THRESHOLD) {
            return WaveAlignmentResult.AwaitForwardWave(tapTimeMs, tapTimeMs + forwardWindowMs)
        }
        return expandEnvelope(candidates, peakIndex)
    }

    fun alignForwardWindow(forwardPoints: List<WavePoint>, tapTimeMs: Long): WaveAlignmentResult.Aligned {
        if (forwardPoints.isEmpty()) {
            return WaveAlignmentResult.Aligned(tapTimeMs - 500L, tapTimeMs + 1_500L, tapTimeMs, 1.0f)
        }
        val peakIndex = forwardPoints.indices.maxByOrNull { forwardPoints[it].energy } ?: 0
        val peak = forwardPoints[peakIndex]
        if (peak.energy < SIGNIFICANT_ENERGY_THRESHOLD * 0.7f) {
            val from = min(tapTimeMs, forwardPoints.first().timestampMs)
            val to = max(tapTimeMs + 1_500L, min(tapTimeMs + 3_000L, forwardPoints.last().timestampMs))
            return WaveAlignmentResult.Aligned(from, to, peak.timestampMs, peak.accelerationG)
        }
        return expandEnvelope(forwardPoints, peakIndex)
    }

    private fun expandEnvelope(points: List<WavePoint>, peakIndex: Int): WaveAlignmentResult.Aligned {
        val peak = points[peakIndex]
        val envelopeFloor = max(0.16f, peak.energy * 0.25f)
        var left = peakIndex
        while (left > 0 &&
            peak.timestampMs - points[left - 1].timestampMs <= MAX_HALF_SPAN_MS &&
            points[left - 1].energy >= envelopeFloor
        ) {
            left--
        }
        var right = peakIndex
        while (right < points.lastIndex &&
            points[right + 1].timestampMs - peak.timestampMs <= MAX_HALF_SPAN_MS &&
            points[right + 1].energy >= envelopeFloor
        ) {
            right++
        }
        val fromMs = max(points.first().timestampMs, points[left].timestampMs - CONTEXT_PAD_MS)
        val toMs = min(points.last().timestampMs, points[right].timestampMs + CONTEXT_PAD_MS)
        val windowPeakG = points.subList(left, right + 1).maxOf { it.accelerationG }
        return WaveAlignmentResult.Aligned(fromMs, toMs, peak.timestampMs, windowPeakG)
    }
}
