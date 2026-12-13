package com.helmet.guard

import com.helmet.guard.core.audio.*
import com.helmet.guard.core.audio.HelmetAudioProtocol as Protocol
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class AudioCodecBoundaryTest {
    @Test fun independentAdpcmBlocksPreserveLengthsAndPredictorsAcrossAllNibbleBoundaries() {
        for (count in 1..256) {
            val pcm = ShortArray(count) { if (it % 2 == 0) Short.MIN_VALUE else Short.MAX_VALUE }
            val encoded = ImaAdpcmCodec.encodeBlock(pcm).toByteArray()
            assertEquals(8 + count / 2, encoded.size)
            val decoded = ImaAdpcmCodec.decode(ImaAdpcmBlock.fromByteArray(encoded))
            assertEquals(count, decoded.size)
            assertEquals(pcm[0], decoded[0])
        }
    }

    @Test fun tinyTailAndEmptyClipProduceNoPaddingBlock() {
        assertTrue(ImaAdpcmCodec.encode(shortArrayOf()).isEmpty())
        val blocks = ImaAdpcmCodec.encode(ShortArray(513))
        assertEquals(listOf(256, 256, 1), blocks.map { it.validSamples })
        assertEquals(8, blocks.last().toByteArray().size)
    }

    @Test fun malformedHeaderAndInvalidBlockObjectFailBeforeOutput() {
        val valid = ImaAdpcmCodec.encodeBlock(shortArrayOf(1, 2, 3)).toByteArray()
        for (index in listOf(2, 3, 4, 5, 6, 7)) {
            val bad = valid.clone().apply { this[index] = -1 }
            assertThrows(IllegalArgumentException::class.java) { ImaAdpcmBlock.fromByteArray(bad) }
        }
        assertThrows(IllegalArgumentException::class.java) { ImaAdpcmBlock(0, 89, 1, byteArrayOf()) }
        assertThrows(IllegalArgumentException::class.java) { ImaAdpcmBlock(0, 1, 256, byteArrayOf()) }
        assertThrows(IllegalArgumentException::class.java) { ImaAdpcmCodec.encodeBlock(shortArrayOf(1), Int.MAX_VALUE, 2) }
        assertThrows(IllegalArgumentException::class.java) { Crc16Ccitt.compute(byteArrayOf(1), Int.MAX_VALUE, 1) }
    }

    @Test fun eightHundredMsMinimumAppliesToWireAndCapabilityChecks() {
        val payload = Protocol.startPayload(256, 1, 136, 0, startBufferMs = 100)
        assertEquals(800, ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN).getShort(16).toInt())
        val cap = AudioCapabilities(1, true, true, 1, 16000, 256, 50, 136, 247)
        assertTrue(cap.canStream(185))
        assertFalse(cap.copy(startupBlocks = 49).canStream(247))
        assertFalse(cap.copy(maximumBlockBytes = 135).canStream(247))
        assertFalse(cap.canStream(184))
        assertEquals(51, Protocol.requiredBlocksForBuffer(801))
        assertThrows(IllegalArgumentException::class.java) { Protocol.requiredBlocksForBuffer(800, blockSamples = 0) }
    }

    @Test fun cursorMapsWrappedNackToBlockIndexAndIgnoresPreWrapAck() {
        val c = ReliableAudioSendCursor(6, firstSequence = 65534)
        c.updateAuthorization(1)
        assertEquals(listOf(65534, 65535, 0, 1), List(4) { c.nextClaim()!!.sequence })
        assertNull(c.nextClaim())
        assertTrue(c.onStatus(Protocol.STATUS_SEQUENCE_GAP, 0))
        assertEquals(AudioSendClaim(2, 0, true), c.nextClaim())
        assertTrue(c.onStatus(Protocol.STATUS_PLAYING, 2))
        assertTrue(c.onStatus(Protocol.STATUS_SEQUENCE_GAP, 65535))
        assertNull(c.nextClaim())
        c.updateAuthorization(3)
        assertEquals(AudioSendClaim(4, 2, false), c.nextClaim())
    }

    @Test fun advancingAckSkipsAlreadyAcknowledgedPendingSuffix() {
        val c = ReliableAudioSendCursor(10)
        c.updateAuthorization(9)
        repeat(10) { c.nextClaim() }
        c.onStatus(Protocol.STATUS_SEQUENCE_GAP, 1)
        assertEquals(1, c.nextClaim()!!.blockIndex)
        c.onStatus(Protocol.STATUS_PLAYING, 8)
        assertEquals(8, c.nextClaim()!!.blockIndex)
        c.onStatus(Protocol.STATUS_PLAYING, 10)
        assertNull(c.nextClaim())
    }

    @Test fun shiftingNacksCannotBypassPerBlockBudget() {
        val c = ReliableAudioSendCursor(20, 3)
        c.updateAuthorization(19)
        repeat(20) { c.nextClaim() }
        val counts = IntArray(20)
        for (i in 0..19) {
            if (!c.onStatus(Protocol.STATUS_SEQUENCE_GAP, i)) break
            while (true) {
                val claim = c.nextClaim() ?: break
                counts[claim.blockIndex]++
            }
        }
        assertEquals(3, counts.max())
        assertTrue(c.exhausted)
        assertNull(c.nextClaim())
    }

    @Test fun duplicateNacksDoNotSpendRetryBudgetDuringCooldown() {
        var now = 0L
        val c = ReliableAudioSendCursor(2, 1) { now }
        c.updateAuthorization(1)
        repeat(2) { c.nextClaim() }
        repeat(2000) { assertTrue(c.onStatus(Protocol.STATUS_SEQUENCE_GAP, 0)) }
        repeat(2) { assertTrue(c.nextClaim()!!.retransmission) }
        now = 499
        assertTrue(c.onStatus(Protocol.STATUS_UNDERRUN, 0))
        assertNull(c.nextClaim())
        now = 500
        assertFalse(c.onStatus(Protocol.STATUS_UNDERRUN, 0))
    }

    @Test fun halfRangeAmbiguityDoesNotGrantNewWindow() {
        val window = CumulativeAuthorizationWindow(65535)
        window.updateAuthorizedThrough(65535)
        assertEquals(65535, window.claimNext())
        window.updateAuthorizedThrough(32767)
        assertNull(window.claimNext())
        window.updateAuthorizedThrough(0)
        assertEquals(0, window.claimNext())
    }
}
