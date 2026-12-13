package com.helmet.guard

import com.helmet.guard.core.audio.*
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class SynthesisOutputTest {
    private fun wav(samples: ShortArray, channels: Int = 1, rate: Int = 22050): ByteArray {
        val bytes = samples.size * 2
        return ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(bytes + 36); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(channels.toShort()); putInt(rate)
            putInt(rate * channels * 2); putShort((channels * 2).toShort()); putShort(16)
            put("data".toByteArray()); putInt(bytes)
            samples.forEach { putShort(it) }
        }.array()
    }

    @Test fun shortReadsReassembleSeekableOutputBeforeDecode() = runTest {
        val data = wav(shortArrayOf(1, -2, 3, 4))
        val bytes = readSynthesizedWave(data.size.toLong()) { target, offset, count ->
            val n = minOf(5, count)
            data.copyInto(target, offset, offset, offset + n)
            n
        }
        assertArrayEquals(shortArrayOf(1, -2, 3, 4), WavPcmReader.read(bytes).samples)
    }

    @Test fun descriptorLengthIsValidatedBeforeReadingOrAllocating() = runTest {
        for (size in listOf(-1L, 0L, 43L, MAX_WAVE_BYTES + 1L, Long.MAX_VALUE)) {
            val error = runCatching { readSynthesizedWave(size) { _, _, _ -> fail(); 0 } }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException)
        }
        assertTrue(runCatching { readSynthesizedWave(44) { _, _, _ -> 0 } }.isFailure)
    }

    @Test fun stereoFramesAreMixedWithoutOverflowOrDroppingPartialFrame() {
        val input = shortArrayOf(32767, 32767, -32768, -32768, 500, -500)
        val pcm = WavPcmReader.read(wav(input, 2, 16000))
        assertArrayEquals(shortArrayOf(32767, -32768, 0), PcmResampler.toMonoAt(pcm))
        assertThrows(IllegalArgumentException::class.java) { WavPcmReader.read(wav(shortArrayOf(1, 2, 3), 2)) }
        assertThrows(IllegalArgumentException::class.java) { PcmResampler.toMonoAt(Pcm16Audio(16000, 2, shortArrayOf(1))) }
    }

    @Test fun corruptRateChunkLengthAndAlignmentAreRejected() {
        for (offset in listOf(4, 16, 24, 28, 32, 34, 40)) {
            val data = wav(shortArrayOf(1, 2))
            data[offset] = (data[offset].toInt() xor 1).toByte()
            assertThrows(IllegalArgumentException::class.java) { WavPcmReader.read(data) }
        }
        assertThrows(IllegalArgumentException::class.java) { WavPcmReader.read(wav(shortArrayOf(), 1)) }
        assertThrows(IllegalArgumentException::class.java) { WavPcmReader.read(wav(shortArrayOf(1), 1, 1)) }
    }

    @Test fun resamplingUsesLongArithmeticAndCapsAllocation() {
        assertThrows(IllegalArgumentException::class.java) { PcmResampler.monoToRate(shortArrayOf(2, 3), 1, Int.MAX_VALUE) }
        assertThrows(IllegalArgumentException::class.java) { PcmResampler.monoToRate(ShortArray(5000), 1, 16000) }
        assertArrayEquals(shortArrayOf(1, 1), PcmResampler.monoToRate(shortArrayOf(1), 8000, 16000))
        assertTrue(PcmResampler.monoToRate(shortArrayOf(), 22050, 16000).isEmpty())
    }

    @Test fun piperClipRatesClampingAndNonfiniteSamples() {
        val pcm = sherpaPcm(FloatArray(22050) { 0.5f }, 22050, 16000) {}
        assertEquals(16000, pcm.size)
        assertTrue(pcm.all { it == 16384.toShort() })
        assertArrayEquals(shortArrayOf(-32767, 32767), sherpaPcm(floatArrayOf(-2f, 2f), 16000, 16000) {})
        for (value in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            assertThrows(IllegalArgumentException::class.java) { sherpaPcm(floatArrayOf(value), 22050, 16000) {} }
        }
    }

    @Test fun cancellationAfterNativeReturnStopsConversion() {
        var checks = 0
        assertThrows(CancellationException::class.java) {
            sherpaPcm(FloatArray(10000), 22050, 16000) {
                if (++checks == 3) throw CancellationException()
            }
        }
        assertEquals(3, checks)
    }

    @Test fun cancellingSystemSynthesisStopsAndClosesExactlyOnce() = runTest {
        val actions = mutableListOf<String>()
        val entered = CompletableDeferred<Unit>()
        val job = launch {
            useSynthesisOutput(Closeable { actions += "close" }, { actions += "stop" }) {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        entered.await()
        job.cancelAndJoin()
        assertEquals(listOf("stop", "close"), actions)
    }

    @Test fun failingStopDoesNotMaskSynthesisFailureOrPreventClose() = runTest {
        var releases = 0
        val error = runCatching {
            useSynthesisOutput(Closeable { releases++ }, { error("stop") }) { error("wave") }
        }.exceptionOrNull()
        assertEquals("wave", error?.message)
        assertEquals(1, releases)
    }

    @Test fun successfulOutputClosesWithoutStoppingNextUtterance() = runTest {
        var releases = 0
        val value = useSynthesisOutput(Closeable { releases++ }, { fail("unexpected stop") }) { 7 }
        assertEquals(7, value)
        assertEquals(1, releases)
    }
}
