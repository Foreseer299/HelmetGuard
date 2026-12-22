package com.helmet.guard

import com.helmet.guard.core.ble.Crc8
import com.helmet.guard.core.ble.FrameStreamDecoder
import com.helmet.guard.core.ble.HelmetFrameCodec
import com.helmet.guard.core.ble.HelmetProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class BleProtocolTest {
    @Test fun `crc vector stays firmware compatible`() {
        val input = byteArrayOf(0xAA.toByte(), 0x55, 0x01, 0x03, 0x08, 0x01, 0x02)
        assertEquals(0x0F.toByte(), Crc8.compute(input))
    }

    @Test fun `fragmented and coalesced notifications are reassembled`() {
        val first = HelmetFrameCodec.encode(HelmetProtocol.TYPE_BUTTON, 7, byteArrayOf(3))
        val second = HelmetFrameCodec.encode(HelmetProtocol.TYPE_HEARTBEAT, 8, byteArrayOf(1, 2, 3))
        val decoder = FrameStreamDecoder()
        assertTrue(decoder.append(first.copyOfRange(0, 4)).isEmpty())
        val frames = decoder.append(first.copyOfRange(4, first.size) + second)
        assertEquals(2, frames.size)
        assertEquals(7, frames[0].sequence)
        assertEquals(8, frames[1].sequence)
    }

    @Test fun `corrupt crc is rejected and stream recovers`() {
        val bad = HelmetFrameCodec.encode(HelmetProtocol.TYPE_BUTTON, 1, byteArrayOf(1)).also { it[it.lastIndex] = 0 }
        val good = HelmetFrameCodec.encode(HelmetProtocol.TYPE_BUTTON, 2, byteArrayOf(2))
        val frames = FrameStreamDecoder().append(bad + good)
        assertEquals(1, frames.size)
        assertEquals(2, frames.single().sequence)
    }

    @Test fun `telemetry payload retains engineering units`() {
        val payload = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(1234)
            .putShort(100).putShort((-200).toShort()).putShort(980)
            .putShort(125).putShort((-225).toShort()).putShort(50)
            .putShort(120).putShort((-35).toShort()).putShort(900)
            .put(87).put(3).array()
        val frame = FrameStreamDecoder().parse(HelmetFrameCodec.encode(HelmetProtocol.TYPE_TELEMETRY, 9, payload))
        val value = frame?.let { HelmetFrameCodec.telemetry(it, 10, 20) }
        assertNotNull(value)
        assertEquals(0.1f, value!!.ax, 0.0001f)
        assertEquals(-22.5f, value.gy, 0.0001f)
        assertEquals(87, value.batteryPercent)
        assertTrue(value.imuHealthy)
        assertTrue(value.calibrated)
        assertTrue(value.batteryValid) // Legacy non-zero battery remains compatible without bit 2.
    }

    @Test fun `zero battery is unknown unless firmware marks it valid`() {
        fun decode(flags: Byte) = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(1)
            .putShort(0).putShort(0).putShort(1000)
            .putShort(0).putShort(0).putShort(0)
            .putShort(0).putShort(0).putShort(0)
            .put(0).put(flags).array()
            .let { HelmetFrameCodec.encode(HelmetProtocol.TYPE_TELEMETRY, 1, it) }
            .let { FrameStreamDecoder().parse(it)!! }
            .let { HelmetFrameCodec.telemetry(it, 1, 1)!! }

        assertEquals(false, decode(0x03).batteryValid)
        assertEquals(true, decode(0x07).batteryValid)
    }

    @Test fun `published telemetry vector is byte exact`() {
        val payload = hex("04 03 02 01 64 00 38 FF D4 03 7D 00 1F FF 32 00 78 00 DD FF 84 03 57 07")
        val actual = HelmetFrameCodec.encode(HelmetProtocol.TYPE_TELEMETRY, 0x2A, payload)
        assertArrayEquals(
            hex("AA 55 01 01 2A 18 04 03 02 01 64 00 38 FF D4 03 7D 00 1F FF 32 00 78 00 DD FF 84 03 57 07 3F"),
            actual
        )
    }

    @Test fun `published incident vector decodes exact fields`() {
        val frame = FrameStreamDecoder().parse(
            hex("AA 55 01 02 2B 10 44 33 22 11 88 77 66 55 82 02 DB 02 19 00 0F 03 7B")
        )!!
        val incident = HelmetFrameCodec.incident(frame)!!
        assertEquals(0x11223344L, incident.deviceId)
        assertEquals(0x55667788L, incident.eventId)
        assertEquals(6.42f, incident.peakAccelerationG, 0.001f)
        assertEquals(731f, incident.peakAngularSpeedDps, 0.001f)
        assertEquals(2.5f, incident.stillnessSeconds, 0.001f)
        assertEquals(15, incident.requestedCountdownSeconds)
        assertTrue(incident.needsAck)
    }

    @Test fun `button wire codes do not depend on enum ordinal`() {
        val expected = listOf(1 to com.helmet.guard.core.ble.HelmetButton.SINGLE, 2 to com.helmet.guard.core.ble.HelmetButton.DOUBLE, 3 to com.helmet.guard.core.ble.HelmetButton.LONG)
        expected.forEach { (code, button) ->
            val frame = FrameStreamDecoder().parse(HelmetFrameCodec.encode(HelmetProtocol.TYPE_BUTTON, code, byteArrayOf(code.toByte())))!!
            assertEquals(button, HelmetFrameCodec.button(frame))
        }
    }

    @Test fun `ack and cancel retain unsigned hardware event id and source byte`() {
        for (command in listOf(HelmetProtocol.CMD_ACK_INCIDENT, HelmetProtocol.CMD_CANCEL)) {
            val encoded = HelmetFrameCodec.command(command, 0xF1234567L, argument = 3)
            val frame = FrameStreamDecoder().parse(encoded)!!
            assertArrayEquals(hex("${"%02X".format(command)} 67 45 23 F1 03"), frame.payload)
        }
    }

    @Test fun `helmet name matcher accepts HelmetGuard and Hel prefixes case-insensitively`() {
        assertTrue(HelmetProtocol.matchesHelmetName("HelmetGuard-S3-1A2B"))
        assertTrue(HelmetProtocol.matchesHelmetName("hel-01"))
        assertTrue(HelmetProtocol.matchesHelmetName("Helmet_Pro"))
        assertEquals(false, HelmetProtocol.matchesHelmetName("Xiaomi Watch"))
        assertEquals(false, HelmetProtocol.matchesHelmetName(null))
    }

    @Test fun `extended 28-byte telemetry vector decodes INA219 voltage current and power`() {
        val raw = hex("AA 55 01 01 2A 1C 04 03 02 01 64 00 38 FF D4 03 7D 00 1F FF 32 00 78 00 DD FF 84 03 57 0F 36 0F 28 02 4C")
        val frame = FrameStreamDecoder().parse(raw)!!
        val sample = HelmetFrameCodec.telemetry(frame, 100L, 200L)!!
        assertTrue(sample.powerReported)
        assertTrue(sample.powerValid)
        assertTrue(sample.batteryValid)
        assertEquals(87, sample.batteryPercent)
        assertEquals(3894, sample.voltageMv)
        assertEquals(3.894f, sample.voltageV!!, 0.0001f)
        assertEquals(55.2f, sample.currentMa!!, 0.01f)
        assertEquals(214.9488f, sample.powerMw!!, 0.05f)
        assertEquals("215" to "mW", sample.formattedPowerMetric())
        assertEquals("3.894 V · 55.2 mA · 215 mW", sample.formattedPowerSummary())
    }

    @Test fun `extended telemetry supports bench mode without battery and flags INA219 faults`() {
        fun build28(battery: Int, flags: Int, mv: Int, deciMa: Int): ByteArray =
            ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(500).putShort(0).putShort(0).putShort(1000)
                .putShort(0).putShort(0).putShort(0)
                .putShort(0).putShort(0).putShort(0)
                .put(battery.toByte()).put(flags.toByte())
                .putShort(mv.toShort()).putShort(deciMa.toShort())
                .array()

        // USB bench mode: battery unplugged (bit2=0, battery=50 ignored for batteryValid), INA219 0x40 healthy (bit3=1)
        val benchFrame = FrameStreamDecoder().parse(HelmetFrameCodec.encode(HelmetProtocol.TYPE_TELEMETRY, 3, build28(50, 0x0B, 4980, 725)))!!
        val bench = HelmetFrameCodec.telemetry(benchFrame, 10L, 20L)!!
        assertEquals(false, bench.batteryValid)
        assertTrue(bench.powerReported)
        assertTrue(bench.powerValid)
        assertEquals(4980, bench.voltageMv)
        assertEquals(72.5f, bench.currentMa!!, 0.01f)

        // INA219 0x40 fault: bit3=0 -> powerReported=true, powerValid=false, readings null
        val faultFrame = FrameStreamDecoder().parse(HelmetFrameCodec.encode(HelmetProtocol.TYPE_TELEMETRY, 4, build28(0, 0x03, 3894, 552)))!!
        val fault = HelmetFrameCodec.telemetry(faultFrame, 10L, 20L)!!
        assertTrue(fault.powerReported)
        assertEquals(false, fault.powerValid)
        assertEquals(null, fault.voltageMv)
        assertEquals(null, fault.currentMa)
        assertEquals(null, fault.powerMw)

        // 30-byte explicit powerMw >= 1000 mW formats in Watts, and negative current represents charging
        val explicit30 = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
            .put(build28(92, 0x0F, 4120, -3690))
            .putShort((-1520).toShort())
            .array()
        val chgFrame = FrameStreamDecoder().parse(HelmetFrameCodec.encode(HelmetProtocol.TYPE_TELEMETRY, 5, explicit30))!!
        val charging = HelmetFrameCodec.telemetry(chgFrame, 10L, 20L)!!
        assertEquals(-369.0f, charging.currentMa!!, 0.01f)
        assertEquals(-1520f, charging.powerMw!!, 0.01f)
        assertEquals("-1.52" to "W", charging.formattedPowerMetric())
    }

    @Test fun `1Hz power heartbeat vector decodes and overlays legacy 24-byte telemetry`() {
        val hbFrame = FrameStreamDecoder().parse(
            hex("AA 55 01 05 2C 0A 04 03 02 01 57 0F 36 0F 28 02 73")
        )!!
        val hb = HelmetFrameCodec.powerHeartbeat(hbFrame, 1_000L)!!
        assertTrue(hb.powerValid)
        assertEquals(3894, hb.voltageMv)
        assertEquals(55.2f, hb.currentMa!!, 0.01f)

        val legacyFrame = FrameStreamDecoder().parse(
            hex("AA 55 01 01 2A 18 04 03 02 01 64 00 38 FF D4 03 7D 00 1F FF 32 00 78 00 DD FF 84 03 57 07 3F")
        )!!
        val legacy = HelmetFrameCodec.telemetry(legacyFrame, 1_200L, 2_000L)!!
        assertEquals(false, legacy.powerReported)
        val merged = HelmetFrameCodec.overlayPowerHeartbeat(legacy, hb)
        assertTrue(merged.powerReported)
        assertTrue(merged.powerValid)
        assertEquals(3894, merged.voltageMv)
        assertEquals(55.2f, merged.currentMa!!, 0.01f)
    }

    private fun hex(value: String): ByteArray = value.trim().split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray()
}
