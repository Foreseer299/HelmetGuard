package com.helmet.guard

import com.helmet.guard.core.audio.HelmetAudioProtocol
import com.helmet.guard.core.ble.*
import org.junit.Assert.*
import org.junit.Test

class GattProgressTest {
    private val telemetry = GattTarget(GattAction.SUBSCRIBE, HelmetProtocol.TELEMETRY_UUID, 1, HelmetProtocol.CCCD_UUID)
    private val event = telemetry.copy(characteristic = HelmetProtocol.EVENT_UUID, instanceId = 2)
    private val audio = telemetry.copy(characteristic = HelmetAudioProtocol.STATUS_UUID, instanceId = 3)
    private val gate = GattProgress().apply { requireSubscriptions(setOf(telemetry.characteristic, event.characteristic)) }

    @Test fun duplicateSuccessAndFailureCannotConsumeNextDescriptor() {
        gate.begin(telemetry)
        assertTrue(gate.complete(telemetry, true))
        gate.begin(event)
        repeat(12) { assertFalse(gate.complete(telemetry, it % 2 == 0)) }
        assertEquals(1, gate.count)
        assertTrue(gate.busy)
        assertFalse(gate.ready)
        assertTrue(gate.complete(event, true))
        assertTrue(gate.ready)
        assertFalse(gate.complete(event, true))
    }

    @Test fun missingOptionalAudioDoesNotBlockTwoSubscriptionsButAdvertisedAudioIsRequired() {
        gate.requireSubscriptions(setOf(telemetry.characteristic, event.characteristic, audio.characteristic))
        for (target in listOf(telemetry, event, audio)) {
            assertFalse(gate.ready)
            gate.begin(target)
            assertTrue(gate.complete(target, true))
        }
        assertTrue(gate.ready)
    }

    @Test fun instanceDescriptorCharacteristicAndKindMustAllMatch() {
        gate.begin(telemetry)
        for (wrong in listOf(telemetry.copy(instanceId = 20), telemetry.copy(descriptor = null),
            telemetry.copy(descriptor = event.characteristic), event, audio,
            telemetry.copy(action = GattAction.WRITE), telemetry.copy(action = GattAction.READ))) {
            assertFalse(gate.complete(wrong, true))
            assertEquals(0, gate.count)
        }
        assertTrue(gate.complete(telemetry, true))
    }

    @Test fun failedSubscriptionCannotContributeToReady() {
        gate.begin(telemetry)
        assertTrue(gate.complete(telemetry, false))
        assertFalse(gate.busy)
        assertEquals(0, gate.count)
        assertFalse(gate.ready)
    }

    @Test fun resetDropsInFlightCallbackAndAllCredits() {
        gate.begin(telemetry)
        gate.complete(telemetry, true)
        gate.begin(event)
        gate.reset()
        assertFalse(gate.complete(event, true))
        assertFalse(gate.ready)
        assertEquals(0, gate.count)
    }

    @Test fun readAndWriteAreDifferentEvenOnSameHandle() {
        val read = audio.copy(action = GattAction.READ, descriptor = null)
        val write = read.copy(action = GattAction.WRITE)
        gate.begin(read)
        assertFalse(gate.complete(write, true))
        assertTrue(gate.complete(read, true))
        gate.begin(write)
        assertFalse(gate.complete(read, false))
        assertTrue(gate.complete(write, true))
        assertEquals(0, gate.count)
    }
}
