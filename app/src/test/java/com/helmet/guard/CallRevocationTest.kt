package com.helmet.guard

import android.telephony.TelephonyManager.CALL_STATE_IDLE
import android.telephony.TelephonyManager.CALL_STATE_OFFHOOK
import android.telephony.TelephonyManager.CALL_STATE_RINGING
import com.helmet.guard.core.call.CallSessionCoordinator
import com.helmet.guard.core.notification.AnnouncementRepository
import com.helmet.guard.domain.AnnouncementSource
import com.helmet.guard.domain.NotificationEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CallRevocationTest {
    private val repository = AnnouncementRepository()
    private fun TestScope.coordinator() = CallSessionCoordinator(repository, backgroundScope, { currentTime })
    private fun identity(name: String) = NotificationEvent(
        "trace", "dialer", "key", null, name, "正在来电", "call", 4, 0, 0,
        false, false, AnnouncementSource.CALL, senderLabel = name
    )

    @Test fun answerDuringJoinDelayNeverQueuesAndNextRingHasItsOwnDelay() = runTest {
        val calls = coordinator()
        calls.onState(1, CALL_STATE_RINGING, currentTime)
        advanceTimeBy(699)
        calls.onState(1, CALL_STATE_OFFHOOK, currentTime)
        calls.onState(1, CALL_STATE_RINGING, currentTime)
        advanceTimeBy(699)
        runCurrent()
        assertNull(repository.poll(currentTime))
        advanceTimeBy(1)
        runCurrent()
        assertEquals("有来电", repository.poll(currentTime)!!.speechText)
        assertNull(repository.poll(currentTime))
    }

    @Test fun offHookRevokesPolledTraceAndIdleRemovesOnlyItsOwnQueuedSim() = runTest {
        val calls = coordinator()
        calls.onState(1, CALL_STATE_RINGING, 0)
        calls.onDialerNotification(identity("小明"))
        advanceTimeBy(701)
        val active = repository.poll(currentTime)!!
        assertEquals("小明来电", active.speechText)
        val epoch = repository.epoch
        calls.onState(2, CALL_STATE_RINGING, currentTime)
        advanceTimeBy(701)
        calls.onState(1, CALL_STATE_OFFHOOK, currentTime)
        assertFalse(repository.permits(active.traceId, epoch))
        val second = repository.lastEvaluation.value!!.announcement!!
        assertTrue(repository.permits(second.traceId, epoch))
        calls.onState(2, CALL_STATE_IDLE, currentTime)
        assertFalse(repository.permits(second.traceId, epoch))
        assertNull(repository.poll(currentTime))
    }

    @Test fun removedOrEndedNotificationCannotNameNextCall() = runTest {
        val calls = coordinator()
        for (removed in listOf(true, false)) {
            calls.onDialerNotification(identity("上一通"))
            if (removed) calls.removePendingIdentity("key") else calls.onState(1, CALL_STATE_IDLE, currentTime)
            calls.onState(1, CALL_STATE_RINGING, currentTime)
            advanceTimeBy(701)
            assertEquals("有来电", repository.poll(currentTime)!!.speechText)
            calls.onState(1, CALL_STATE_IDLE, currentTime)
        }
    }

    @Test fun concurrentRingsDoNotShareOneDialerIdentity() = runTest {
        val calls = coordinator()
        calls.onState(1, CALL_STATE_RINGING, 0)
        calls.onState(2, CALL_STATE_RINGING, 0)
        calls.onDialerNotification(identity("仅一个名字"))
        advanceTimeBy(701)
        repeat(2) { assertEquals("有来电", repository.poll(currentTime)!!.speechText) }
    }

    @Test fun incidentRejectsNewCallsAndInvalidatesInFlightTraceAcrossUnblock() = runTest {
        val calls = coordinator()
        calls.onState(1, CALL_STATE_RINGING, 0)
        advanceTimeBy(701)
        val first = repository.poll(currentTime)!!
        val before = repository.epoch
        repository.setSafetyBlocked(true)
        calls.onState(2, CALL_STATE_RINGING, currentTime)
        advanceTimeBy(701)
        repository.setSafetyBlocked(false)
        assertNull(repository.poll(currentTime))
        assertFalse(repository.permits(first.traceId, before))
    }
}
