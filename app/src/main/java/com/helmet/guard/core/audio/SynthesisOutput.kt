package com.helmet.guard.core.audio

import java.io.Closeable
import kotlin.math.roundToInt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// Enough for over a minute of stereo PCM16 at 48 kHz. Never allocate from unchecked engine metadata.
internal const val MAX_WAVE_BYTES = 12 * 1024 * 1024
internal const val MAX_PCM_SAMPLES = 4 * 1024 * 1024

internal suspend fun readSynthesizedWave(
    size: Long, read: (ByteArray, Int, Int) -> Int
): ByteArray {
    require(size in 44L..MAX_WAVE_BYTES.toLong())
    val bytes = ByteArray(size.toInt())
    var offset = 0
    while (offset < bytes.size) {
        currentCoroutineContext().ensureActive()
        val n = read(bytes, offset, minOf(bytes.size - offset, 64 * 1024))
        check(n in 1..bytes.size - offset) { "Truncated TTS output" }
        offset += n
    }
    return bytes
}

internal fun sherpaPcm(samples: FloatArray, sourceRate: Int, targetRate: Int, checkActive: () -> Unit): ShortArray {
    checkActive()
    require(sourceRate in 8_000..192_000 && samples.size in 1..MAX_PCM_SAMPLES)
    val pcm = ShortArray(samples.size) { index ->
        if (index % 4096 == 0) checkActive()
        val value = samples[index]
        require(value.isFinite())
        (value.coerceIn(-1f, 1f) * Short.MAX_VALUE).roundToInt().toShort()
    }
    checkActive()
    return PcmResampler.monoToRate(pcm, sourceRate, targetRate)
}

internal suspend fun <T : Closeable, R> useSynthesisOutput(
    output: T, stop: () -> Unit, block: suspend (T) -> R
): R = output.use {
    var finished = false
    try {
        currentCoroutineContext().ensureActive()
        val result = block(it)
        currentCoroutineContext().ensureActive()
        finished = true
        result
    } finally {
        if (!finished) runCatching { stop() }
    }
}
