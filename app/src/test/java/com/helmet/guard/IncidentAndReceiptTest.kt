package com.helmet.guard

import com.helmet.guard.core.sms.*
import com.helmet.guard.data.db.SmsPartEntity
import com.helmet.guard.domain.*
import com.helmet.guard.service.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class IncidentAndReceiptTest {
    private val receipt = SmsReceipt(4, 2, 0, 2, "SENT", SmsPartState.SUBMITTED, -1, "accepted")
    private val part = SmsPartEntity(4, 2, "stored", "***", 0, 2, "SENT", "TIMED_OUT", 0, "waiting", 1)

    @Test fun lateSubmissionCorrectsFailedAndPartialSummaryWithoutChangingDelivery() {
        val plan = listOf(part, part.copy(partIndex = 1), part.copy(kind = "DELIVERED", state = "QUEUED"))
        assertEquals(EmergencyStage.FAILED, submissionSummary(plan).stage)
        val first = receipt.applyTo(plan, 2)!!
        assertEquals("stored", first.contactName)
        val next = listOf(first, plan[1], plan[2])
        assertEquals(EmergencyStage.PARTIAL_SUCCESS, submissionSummary(next).stage)
        val second = receipt.copy(partIndex = 1).applyTo(next, 3)!!
        assertEquals(EmergencyStage.SENT, submissionSummary(listOf(first, second, plan[2])).stage)
        assertEquals("QUEUED", plan[2].state)
    }

    @Test fun duplicateSubmissionAndConflictingFailureCannotRewriteTerminalPart() {
        for (state in listOf("SUBMITTED", "FAILED")) {
            val plan = listOf(part.copy(state = state))
            assertNull(receipt.applyTo(plan, 2))
            assertNull(receipt.copy(state = SmsPartState.FAILED).applyTo(plan, 2))
        }
    }

    @Test fun noReceiptCanCreateOrRetargetAPlan() {
        assertNull(receipt.applyTo(emptyList(), 5))
        for (stale in listOf(receipt.copy(eventId = 5), receipt.copy(contactId = 3), receipt.copy(kind = "OTHER"),
            receipt.copy(partCount = 3), receipt.copy(partIndex = -1), receipt.copy(partIndex = 2),
            receipt.copy(state = SmsPartState.DELIVERED))) assertNull(stale.applyTo(listOf(part), 2))
    }

    @Test fun deliveryCannotBeCountedAsSubmission() {
        val delivered = part.copy(kind = "DELIVERED", state = "DELIVERED")
        assertEquals(EmergencyStage.FAILED, submissionSummary(listOf(delivered)).stage)
        val report = receipt.copy(kind = "DELIVERED", state = SmsPartState.QUEUED)
        assertNull(report.applyTo(listOf(delivered), 5))
        assertNotNull(report.applyTo(listOf(delivered.copy(state = "QUEUED")), 5))
    }

    @Test fun lateSummaryCannotOverrideActiveCancelledOrSimulatedEvents() {
        for (stage in EmergencyStage.entries) {
            assertEquals(stage in setOf(EmergencyStage.FAILED, EmergencyStage.PARTIAL_SUCCESS),
                needsLateSummary("SENT", stage.name))
            assertFalse(needsLateSummary("DELIVERED", stage.name))
        }
    }

    @Test fun actionRequiresSamePositiveIdAndLiveCountdown() {
        val active = EmergencyUiState(EmergencyStage.COUNTDOWN, eventId = 4294967297L, canCancel = true)
        assertTrue(active.acceptsCountdownAction(active.eventId))
        for (id in listOf(null, 1L, 0L, -1L)) assertFalse(active.acceptsCountdownAction(id))
        for (stage in EmergencyStage.entries - EmergencyStage.COUNTDOWN) {
            assertFalse(active.copy(stage = stage).acceptsCountdownAction(active.eventId))
        }
    }

    @Test fun restoredCountdownRoundsUpBoundsRollbackAndCannotOverflow() {
        assertEquals(0L, remainingCountdownMs(Long.MIN_VALUE, 1))
        assertEquals(0L, remainingCountdownMs(10, 10))
        assertEquals(30000L, remainingCountdownMs(Long.MAX_VALUE, 20))
        assertEquals(1, countdownSecondsLeft(remainingCountdownMs(11, 10)))
        assertEquals(2, countdownSecondsLeft(1001))
        assertEquals(30, countdownSecondsLeft(Long.MAX_VALUE))
    }

    @Test fun idempotentCancellationRetriesOnlyUntilSuccess() = runTest {
        var calls = 0
        assertTrue(persistCancellation { if (++calls == 1) error("locked") })
        assertEquals(2, calls)
        assertFalse(persistCancellation { calls++; error("full") })
        assertEquals(5, calls)
    }

    @Test fun cancellationExceptionIsNeverARetryOrStorageWarning() = runTest {
        var attempts = 0
        val result = runCatching {
            persistCancellation { attempts++; throw CancellationException() }
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(1, attempts)
        val ignored = runCatching {
            optionalGuardOperation({ fail() }) { throw CancellationException() }
        }
        assertTrue(ignored.exceptionOrNull() is CancellationException)
    }

    @Test fun feedbackFailureCannotKillNextEventOrBlockShutdown() = runTest {
        val events = mutableListOf<String>()
        optionalGuardOperation({ events += "warn" }) { error("locked") }
        optionalGuardOperation({ fail() }) { events += "next" }
        assertEquals(listOf("warn", "next"), events)
    }

    @Test fun untrustedOrMismatchedRootCannotRegisterAWindow() {
        assertFalse(trustedWindowMatches(1, 1, "a", "a", false))
        assertFalse(trustedWindowMatches(1, 2, "a", "a", true))
        assertFalse(trustedWindowMatches(1, 1, "a", "b", true))
        assertFalse(trustedWindowMatches(-1, -1, "a", "a", true))
        assertTrue(trustedWindowMatches(1, 1, "a", "a", true))
        assertFalse(isSmsConfirmationTitle("将发送短信", "「 」"))
    }

    @Test fun windowOwnershipAndEventOrderAreBoundAtOpenAndRecheckedAtClick() {
        val gate = SmsConfirmationGate()
        gate.begin("a", 20, 1)
        assertTrue(gate.shouldInspect(3, 25, 25, true, "trusted"))
        assertFalse(gate.shouldInspect(3, 24, 26, false, "trusted"))
        assertFalse(gate.shouldInspect(3, 26, 26, false, "another"))
        assertFalse(gate.click(3, 26, 26, "another") { error("wrong owner") })
        assertTrue(gate.click(3, 26, 26, "trusted") { true })
        assertFalse(gate.active(27))
    }

    @Test fun databaseLockFallsBackToOnlyTheCancelledCountdownId() = runTest {
        val pending = mutableSetOf<String>()
        val saved = saveCancellation({ error("database locked") }, { pending += "19" })
        assertEquals(CancellationStorage.PREFERENCES, saved)
        assertTrue(cancelledBeforeRestart(19, "COUNTDOWN", pending))
        assertFalse(cancelledBeforeRestart(20, "COUNTDOWN", pending))
        assertFalse(cancelledBeforeRestart(19, "SENDING", pending))
        pending.remove("19")
        assertFalse(cancelledBeforeRestart(19, "COUNTDOWN", pending))
    }

    @Test fun cancellationDoesNotTouchFallbackWhenDatabaseSucceedsAndReportsDoubleFailure() = runTest {
        assertEquals(CancellationStorage.DATABASE, saveCancellation({}, { fail("unnecessary write") }))
        assertEquals(CancellationStorage.UNAVAILABLE, saveCancellation({ error("busy") }, { error("full") }))
    }
}
