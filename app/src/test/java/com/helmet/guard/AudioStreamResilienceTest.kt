package com.helmet.guard

import com.helmet.guard.core.audio.*
import com.helmet.guard.core.audio.HelmetAudioProtocol as Protocol
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AudioStreamResilienceTest {
    private class Transport : AudioTransport {
        override val audioStatuses = MutableSharedFlow<AudioStatus>(extraBufferCapacity = 2048)
        val packets = mutableListOf<AudioDataPacket>()
        var aborts = 0
        var queries = 0
        var starts = 0
        var open: () -> Unit = { status(Protocol.STATUS_OPEN) }
        var start: () -> Unit = { status(Protocol.STATUS_BUFFERING) }
        var write: (AudioDataPacket) -> Boolean = { true }
        var query: () -> Unit = {}
        fun status(code: Int, expected: Int = 0, through: Int = 49, session: Long = 12, submitted: Int = expected) {
            check(audioStatuses.tryEmit(AudioStatus(code, session, expected, through, true, expected, submitted)))
        }
        override fun openAudioSession(sessionId: Long): Boolean { open(); return true }
        override fun startAudio(sessionId: Long, audioId: Long, payload: ByteArray): Boolean { starts++; start(); return true }
        override fun writeAudioPacket(packet: ByteArray): Boolean {
            val block = Protocol.decodeDataPacket(packet)!!
            packets.add(block)
            return write(block)
        }
        override fun queryAudioStatus(sessionId: Long, audioId: Long): Boolean { queries++; query(); return true }
        override fun abortAudio(sessionId: Long, audioId: Long): Boolean { aborts++; return true }
    }
    private val link = Transport()
    private val block = ImaAdpcmCodec.encodeBlock(ShortArray(256)).toByteArray()
    private suspend fun TestScope.send(count: Int = 1, expires: Long = 60000, allowed: () -> Boolean = { true }) =
        streamAudio(link, 12, 34, count * 256, List(count) { block }, 75, expires, { currentTime }, allowed)

    @Test fun sendsOnlyApprovedWindowThenWaitsForRealCompletion() = runTest {
        link.write = {
            when (it.blockSequence) {
                49 -> link.status(Protocol.STATUS_PLAYING, 50, 51, submitted = 2)
                51 -> link.status(Protocol.STATUS_COMPLETED, 52)
            }
            true
        }
        assertEquals(StreamOutcome.PLAYED_CONFIRMED, send(52))
        assertEquals((0..51).toList(), link.packets.map { it.blockSequence })
        assertEquals(1, link.packets.sumOf { it.flags })
        assertEquals(1, link.packets.last().flags)
        assertEquals(0, link.aborts + link.queries)
        assertEquals(0, link.audioStatuses.subscriptionCount.value)
    }

    @Test fun openWithoutAcceptedStartCannotSendAudio() = runTest {
        link.start = { link.status(Protocol.STATUS_START_REJECTED) }
        assertEquals(StreamOutcome.NOT_SENT, send())
        assertTrue(link.packets.isEmpty())
        assertEquals(1, link.aborts)
    }

    @Test fun expiryWhileWaitingForStartDropsAllData() = runTest {
        link.start = {}
        launch { delay(100); link.status(Protocol.STATUS_BUFFERING) }
        assertEquals(StreamOutcome.NOT_SENT, send(expires = 100))
        assertTrue(link.packets.isEmpty())
        assertEquals(1, link.aborts)
    }

    @Test fun cancellationDuringOpenAbortsEvenBeforeFirstPacketAndDetachesListener() = runTest {
        link.open = {}
        val sending = launch { send() }
        runCurrent()
        sending.cancelAndJoin()
        assertEquals(1, link.aborts)
        assertEquals(0, link.starts)
        assertEquals(0, link.audioStatuses.subscriptionCount.value)
    }

    @Test fun contactRevocationBetweenPacketsAbortsOnce() = runTest {
        val result = runCatching { send(10) { link.packets.size < 2 } }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(2, link.packets.size)
        assertEquals(1, link.aborts)
    }

    @Test fun queryIsPacedEvenWhenReceiverImmediatelyRespondsAndFloodsDuplicates() = runTest {
        link.start = { repeat(1000) { link.status(Protocol.STATUS_OPEN) } }
        link.query = { link.status(Protocol.STATUS_OPEN) }
        val sending = launch { send() }
        advanceTimeBy(750)
        assertEquals(0, link.queries)
        runCurrent()
        assertEquals(1, link.queries)
        advanceTimeBy(1499)
        assertEquals(2, link.queries)
        sending.cancelAndJoin()
        assertEquals(1, link.aborts)
    }

    @Test fun lostLastPacketIsRetriedOnlyOnStalledProbe() = runTest {
        link.query = { link.status(Protocol.STATUS_BUFFERING, 0) }
        link.write = {
            if (link.packets.size == 2) link.status(Protocol.STATUS_COMPLETED, 1)
            true
        }
        assertEquals(StreamOutcome.PLAYED_CONFIRMED, send())
        assertEquals(750L, currentTime)
        assertEquals(listOf(0, 0), link.packets.map { it.blockSequence })
    }

    @Test fun repeatedGapsStopAtThreeActualRetransmissions() = runTest {
        link.query = { link.status(Protocol.STATUS_SEQUENCE_GAP, 0) }
        assertEquals(StreamOutcome.QUEUED_RESULT_UNKNOWN, send(2))
        assertEquals(8, link.packets.size)
        assertEquals(4, link.queries)
        assertEquals(1, link.aborts)
    }

    @Test fun incompleteOrContradictoryCompletionNeverConfirmsPlayback() = runTest {
        link.write = { link.status(Protocol.STATUS_COMPLETED, 1, submitted = 0); true }
        assertEquals(StreamOutcome.QUEUED_RESULT_UNKNOWN, send())
        assertEquals(1, link.aborts)
    }

    @Test fun wrongSessionAndUnsentCompletionDoNotCreateSuccess() = runTest {
        link.start = {
            link.status(Protocol.STATUS_COMPLETED, 1, session = 99)
            link.status(Protocol.STATUS_COMPLETED, 1)
        }
        assertEquals(StreamOutcome.NOT_SENT, send())
        assertEquals(1, link.aborts)
    }

    @Test fun terminalFailureCannotBeOverwrittenByLaterProgress() = runTest {
        link.write = {
            link.status(Protocol.STATUS_INTEGRITY_ERROR)
            link.status(Protocol.STATUS_COMPLETED, 1)
            true
        }
        assertEquals(StreamOutcome.QUEUED_RESULT_UNKNOWN, send())
        assertEquals(1, link.aborts)
    }

    @Test fun lostAllStatusesHasDeadlineAndNoSpeculativeSends() = runTest {
        assertEquals(StreamOutcome.QUEUED_RESULT_UNKNOWN, send(51))
        assertEquals(50, link.packets.size)
        assertEquals(11000L, currentTime)
        assertEquals(14, link.queries)
        assertEquals(1, link.aborts)
    }

    @Test fun failedQueueWriteAfterFirstPacketRemainsUncertain() = runTest {
        link.write = { it.blockSequence == 0 }
        assertEquals(StreamOutcome.QUEUED_RESULT_UNKNOWN, send(2))
        assertEquals(1, link.aborts)
    }

    @Test fun legacyCompletionNeedsCompleteExpectedSequenceAndReadyOutput() {
        val status = AudioStatus(Protocol.STATUS_COMPLETED, 12, 10, 59, true)
        assertTrue(status.confirmsCompletion(10))
        assertFalse(status.confirmsCompletion(11))
        assertFalse(status.copy(outputReady = false).confirmsCompletion(10))
        assertFalse(status.copy(receivedBlocks = 9).confirmsCompletion(10))
    }
}
