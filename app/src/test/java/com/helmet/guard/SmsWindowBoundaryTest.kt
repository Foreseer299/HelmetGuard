package com.helmet.guard

import com.helmet.guard.core.sms.SmsConfirmationGate
import com.helmet.guard.core.sms.isSmsConfirmationCancel
import com.helmet.guard.core.sms.isSmsConfirmationTitle
import org.junit.Assert.*
import org.junit.Test

class SmsWindowBoundaryTest {
    private val gate = SmsConfirmationGate().apply { begin("one", 100, 2) }

    @Test fun deadlineIsRecheckedAfterInspection() {
        assertTrue(gate.shouldInspect(1, 100, 100, true))
        assertTrue(gate.click(1, 100, 15_099) { true })
        assertTrue(gate.shouldInspect(2, 15_099, 15_099, true))
        assertFalse(gate.click(2, 15_099, 15_100) { error("expired") })
    }

    @Test fun invalidEventsCannotPrimeLaterContentUpdates() {
        assertFalse(gate.shouldInspect(-1, 100, 100, true))
        assertFalse(gate.shouldInspect(4, 99, 100, true))
        assertFalse(gate.shouldInspect(4, 101, 100, true))
        assertFalse(gate.shouldInspect(4, 102, 102, false))
        assertTrue(gate.shouldInspect(4, 102, 102, true))
        assertFalse(gate.click(4, 99, 103) { error("old callback") })
    }

    @Test fun failedAndThrowingActionsConsumeBudgetAndCannotBeRetried() {
        assertTrue(gate.shouldInspect(5, 101, 101, true))
        assertFalse(gate.click(5, 101, 101) { false })
        assertFalse(gate.shouldInspect(5, 102, 102, true))
        assertTrue(gate.shouldInspect(6, 102, 102, true))
        val failure = runCatching { gate.click(6, 102, 102) { error("vanished") } }.exceptionOrNull()
        assertEquals("vanished", failure?.message)
        assertFalse(gate.shouldInspect(7, 103, 103, true))
    }

    @Test fun overlapRevokesInspectedWindowsEvenAfterOtherAttemptEnds() {
        assertTrue(gate.shouldInspect(4, 101, 101, true))
        gate.begin("two", 102, 1)
        gate.end("two")
        assertFalse(gate.click(4, 101, 103) { error("overlap") })
        assertFalse(gate.shouldInspect(5, 103, 103, true))
        gate.end("one")
        gate.begin("three", 104, 1)
        assertFalse(gate.shouldInspect(4, 104, 104, false))
        assertTrue(gate.shouldInspect(4, 104, 104, true))
        gate.clear()
        assertFalse(gate.click(4, 104, 105) { error("interrupted") })
    }

    @Test fun titleAndCancelMustMatchEntireLabels() {
        assertTrue(isSmsConfirmationTitle("「Helmet Guard」 将发送短信", "Helmet Guard"))
        assertFalse(isSmsConfirmationTitle("Helmet Guard 将发送短信并拨号", "Helmet Guard"))
        assertFalse(isSmsConfirmationTitle("Helmet Guard Pro 将发送短信", "Helmet Guard"))
        assertFalse(isSmsConfirmationTitle("将发送短信", "  "))
        assertTrue(isSmsConfirmationCancel("Cancel (10)"))
        assertFalse(isSmsConfirmationCancel("取消并始终允许"))
    }
}
