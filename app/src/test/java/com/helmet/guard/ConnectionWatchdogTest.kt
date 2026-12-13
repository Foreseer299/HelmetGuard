package com.helmet.guard

import com.helmet.guard.core.ble.FrameStreamDecoder
import com.helmet.guard.core.ble.HelmetFrameCodec
import com.helmet.guard.core.ble.HelmetProtocol
import com.helmet.guard.core.ble.OperationGeneration
import com.helmet.guard.core.ble.watchConnection
import com.helmet.guard.core.ble.operationTimeout
import com.helmet.guard.domain.ConnectionPhase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionWatchdogTest {
    @Test fun preparationHasOneDeadlineAcrossAllPhases() = runTest {
        val owner = Any()
        val lock = Any()
        val expired = mutableListOf<ConnectionPhase>()
        val preparing = listOf(ConnectionPhase.CONNECTING, ConnectionPhase.NEGOTIATING,
            ConnectionPhase.DISCOVERING, ConnectionPhase.SUBSCRIBING)
        for (phase in ConnectionPhase.entries) {
            watchConnection(owner, lock, { owner }, { phase }) {
                assertTrue(Thread.holdsLock(lock))
                expired += phase
            }
        }
        advanceTimeBy(19_999)
        runCurrent()
        assertTrue(expired.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(preparing, expired)
    }

    @Test fun equalDeviceOnNewGattAndPermissionRevocationInvalidatePendingTimers() = runTest {
        data class Link(val address: String)
        val old = Link("device")
        var current: Link? = old
        val lock = Any()
        watchConnection(old, lock, { current }, { ConnectionPhase.CONNECTING }) { fail("old owner") }
        advanceTimeBy(1_000)
        current = old.copy()
        watchConnection(current, lock, { current }, { ConnectionPhase.SUBSCRIBING }) { fail("disconnected") }
        advanceTimeBy(19_000)
        runCurrent()
        current = null
        advanceUntilIdle()
    }

    @Test fun automaticAttachHasShorterTimeoutAndReadyCancelsManualTimeout() = runTest {
        val owner = Any()
        var expired = 0
        val manual = watchConnection(owner, owner, { owner }, { ConnectionPhase.CONNECTING }) { fail() }
        watchConnection(owner, owner, { owner }, { ConnectionPhase.CONNECTING }, true) { expired++ }
        advanceTimeBy(7_999)
        assertEquals(0, expired)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, expired)
        manual.cancel()
        advanceUntilIdle()
    }

    @Test fun timeoutResetsOnlyTheOutstandingOperationAtFiveSeconds() = runTest {
        val generations = OperationGeneration()
        val lock = Any()
        val first = generations.begin()
        operationTimeout(lock, generations, first) { fail("stale operation") }.start()
        advanceTimeBy(1_000)
        assertTrue(generations.finish(first))
        val second = generations.begin()
        var resets = 0
        operationTimeout(lock, generations, second) {
            assertTrue(Thread.holdsLock(lock))
            assertFalse(generations.isCurrent(second))
            resets++
        }.start()
        advanceTimeBy(4_999)
        runCurrent()
        assertTrue(generations.isCurrent(second))
        assertEquals(0, resets)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, resets)
        assertFalse(generations.finish(second))
    }

    @Test fun disconnectDiscardsPartialFrameAndInvalidatesEveryPreviousTimeout() {
        val decoder = FrameStreamDecoder()
        val bytes = HelmetFrameCodec.command(HelmetProtocol.CMD_CALIBRATE, sequence = 17)
        val generation = OperationGeneration()
        val old = generation.begin()
        assertTrue(decoder.append(bytes.copyOfRange(0, 6)).isEmpty())
        decoder.reset()
        generation.clear()
        val next = generation.begin()
        assertFalse(generation.finish(old))
        assertTrue(decoder.append(bytes.copyOfRange(6, bytes.size)).isEmpty())
        assertEquals(17, decoder.append(bytes).single().sequence)
        assertTrue(generation.finish(next))
    }
}
