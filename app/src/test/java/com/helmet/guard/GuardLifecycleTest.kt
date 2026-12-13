package com.helmet.guard

import com.helmet.guard.core.detector.GuardMode
import com.helmet.guard.domain.EmergencyStage
import com.helmet.guard.service.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GuardLifecycleTest {
    @Test fun slowStartCannotOvertakeStopOrFollowingStart() = runTest {
        val commands = GuardCommands(this)
        val release = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        commands.enqueue { events += "starting"; release.await(); events += "started" }
        commands.enqueue { events += "stopped" }
        commands.enqueue { events += "restarted" }
        runCurrent()
        assertEquals(listOf("starting"), events)
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf("starting", "started", "stopped", "restarted"), events)
    }

    @Test fun serviceDestructionCancelsQueuedCommands() = runTest {
        val owner = CoroutineScope(coroutineContext + SupervisorJob())
        val commands = GuardCommands(owner)
        commands.enqueue { awaitCancellation() }
        val waiting = commands.enqueue { fail("destroyed") }
        runCurrent()
        owner.cancel()
        waiting.join()
        assertTrue(waiting.isCancelled)
    }

    @Test fun onePreferenceFailureDoesNotTerminateLaterHardwareOrTelemetryEvents() = runTest {
        val handled = mutableListOf<Int>()
        var errors = 0
        flowOf(1, 2, 3).collectGuardEvents({ errors++ }) {
            if (it == 2) throw java.io.IOException("busy")
            handled += it
        }
        assertEquals(listOf(1, 3), handled)
        assertEquals(1, errors)
    }

    @Test fun restoreReadsBothSwitchesWithoutEnablingLiveGuardForTesting() {
        assertFalse(GuardMode(false, false, 0).restoreConnection())
        val testing = GuardMode(false, true, 1)
        assertTrue(testing.restoreConnection())
        assertFalse(testing.permitsAutomaticAlarm)
        assertTrue(GuardMode(true, false, 2).restoreConnection())
    }

    @Test fun interruptedSendingWithPersistedPlanNeverRestartsSms() {
        assertEquals(RecoveryStep.RECEIPTS, recoveryStep(EmergencyStage.SENDING, false, true))
        assertEquals(RecoveryStep.DISPATCH, recoveryStep(EmergencyStage.SENDING, false, false))
        assertEquals(RecoveryStep.COUNTDOWN, recoveryStep(EmergencyStage.COUNTDOWN, false, false))
    }

    @Test fun simulationRecoveryIgnoresEvenStrayRealReceipts() {
        for (stage in listOf(EmergencyStage.LOCATING, EmergencyStage.SENDING)) {
            for (plan in listOf(true, false)) assertEquals(RecoveryStep.SIMULATION, recoveryStep(stage, true, plan))
        }
        assertEquals(RecoveryStep.COUNTDOWN, recoveryStep(EmergencyStage.COUNTDOWN, true, false))
    }
}
