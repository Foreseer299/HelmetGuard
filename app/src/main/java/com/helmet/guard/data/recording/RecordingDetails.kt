package com.helmet.guard.data.recording

import com.helmet.guard.data.db.TelemetrySampleEntity

/** Reduce a paged snapshot for the existing detail dialog without retaining every frame. */
internal class RecordingDetails(private val size: Int = 0) {
    data class Tag(val name: String, val peak: Float, val frames: Int)

    private val groups = linkedMapOf<Pair<Int?, String>, Tag>()
    val tags get() = groups.values
    val acceleration = ArrayList<Float>(180)
    val gyro = ArrayList<Float>(180)
    val alarms = ArrayList<TelemetrySampleEntity>(8)
    var alarmCount = 0
        private set
    var peakAcceleration: Float? = null
        private set
    var peakGyro: Float? = null
        private set
    private var sum = 0.0
    private var measured = 0
    val averageAcceleration get() = if (measured > 0) sum / measured else null
    var frames = 0
        private set
    private var points = 0

    fun add(row: TelemetrySampleEntity) {
        val chart = size <= 180 || (points < 180 && frames.toLong() == points * size.toLong() / 180)
        if (chart) points++
        frames++
        row.accelerationG?.let {
            sum += it
            measured++
            peakAcceleration = maxOf(peakAcceleration ?: it, it)
            if (chart) acceleration += it
        }
        row.angularSpeedDps?.let {
            peakGyro = maxOf(peakGyro ?: it, it)
            if (chart) gyro += it
        }
        if (!row.alarmTriggered.isNullOrBlank()) {
            alarmCount++
            if (alarms.size < 8) alarms += row
        }
        row.eventTag?.takeIf { it.isNotBlank() }?.let { name ->
            val key = row.eventMarkerId to name
            val previous = groups[key]
            val peak = row.accelerationG ?: 1f
            groups[key] = Tag(name, maxOf(previous?.peak ?: peak, peak), (previous?.frames ?: 0) + 1)
        }
    }
}
