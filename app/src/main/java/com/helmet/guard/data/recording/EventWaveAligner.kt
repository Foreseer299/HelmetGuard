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
 * Automatically calibrates a user's manual road-condition button tap (e.g., "过坎", "减速带", "急刹车")
 * onto the actual IMU shock/rotation wave envelope:
 * - If a significant disturbance occurred within the preceding lookback window (default 25s),
 *   locks onto the strongest recent disturbance peak and expands across its contiguous wave envelope.
 * - If the road was calm before the tap (user pressed the tag right BEFORE hitting an obstacle),
 *   arms a 12-second forward capture window to lock onto the upcoming wave automatically.
 */
object EventWaveAligner {
    const val LOOKBACK_WINDOW_MS = 25_000L
    const val FORWARD_WINDOW_MS = 12_000L
    private const val SIGNIFICANT_ENERGY_THRESHOLD = 0.32f
    private const val CONTEXT_PAD_MS = 350L
    private const val MAX_HALF_SPAN_MS = 3_000L

    fun alignOnTap(recentPoints: List<WavePoint>, tapTimeMs: Long): WaveAlignmentResult {
        val windowStart = tapTimeMs - LOOKBACK_WINDOW_MS
        val candidates = recentPoints.filter { it.timestampMs in windowStart..tapTimeMs }
        if (candidates.isEmpty()) {
            return WaveAlignmentResult.AwaitForwardWave(tapTimeMs, tapTimeMs + FORWARD_WINDOW_MS)
        }
        // Prefer strong recent spikes; slight recency weighting breaks ties toward the latest bump.
        val peakIndex = candidates.indices.maxByOrNull { idx ->
            val p = candidates[idx]
            val ageSec = ((tapTimeMs - p.timestampMs).coerceAtLeast(0L)) / 1_000f
            val recencyFactor = 1f - (ageSec / 60f).coerceIn(0f, 0.25f)
            p.energy * recencyFactor
        } ?: return WaveAlignmentResult.AwaitForwardWave(tapTimeMs, tapTimeMs + FORWARD_WINDOW_MS)

        val peak = candidates[peakIndex]
        if (peak.energy < SIGNIFICANT_ENERGY_THRESHOLD) {
            return WaveAlignmentResult.AwaitForwardWave(tapTimeMs, tapTimeMs + FORWARD_WINDOW_MS)
        }
        return expandEnvelope(candidates, peakIndex)
    }

    fun alignForwardWindow(forwardPoints: List<WavePoint>, tapTimeMs: Long): WaveAlignmentResult.Aligned {
        if (forwardPoints.isEmpty()) {
            return WaveAlignmentResult.Aligned(tapTimeMs - 800L, tapTimeMs + 1_200L, tapTimeMs, 1.0f)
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
