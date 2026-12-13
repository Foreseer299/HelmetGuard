package com.helmet.guard.core.detector

import com.helmet.guard.domain.DetectorResult
import com.helmet.guard.domain.DetectorSnapshot
import com.helmet.guard.domain.TelemetrySample

/** Both switches and their revision come from a single DataStore read. */
internal data class GuardMode(val monitoring: Boolean, val testing: Boolean, val revision: Long) {
    val permitsAutomaticAlarm get() = monitoring && !testing

    fun changed(monitoring: Boolean = this.monitoring, testing: Boolean = this.testing): GuardMode =
        if (monitoring == this.monitoring && testing == this.testing) this
        else GuardMode(monitoring, testing, revision + 1)
}

internal class GuardedDetector(private val detector: AdvancedAccidentDetector) {
    private var lastMode: GuardMode? = null

    fun process(sample: TelemetrySample, mode: GuardMode): DetectorResult {
        if (mode != lastMode) {
            detector.reset()
            lastMode = mode
        }
        return if (mode.monitoring || mode.testing) detector.process(sample)
        else DetectorResult(DetectorSnapshot(label = "守护未开启"))
    }
}
