package com.evcompanion.ipc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChargeHoldTest {

    private val live = EvTelemetryPacket(
        vehicleProfileId = "ioniq5", obdConnected = true, socPercent = 62f,
        cumulativeDischargedKwh = 1234.5, odometerKm = 20_000.0,
    )

    @Test
    fun `holds last fresh values while the adapter is gone`() {
        val (_, hold) = ChargeHold().apply(live)
        val (out, _) = hold.apply(EvTelemetryPacket(vehicleProfileId = "ioniq5", obdConnected = false))
        assertEquals(62f, out.socPercent)
        assertEquals(1234.5, out.cumulativeDischargedKwh, 0.0)
        assertEquals(20_000.0, out.odometerKm, 0.0)
    }

    @Test
    fun `stale readings do not overwrite the hold`() {
        val (_, hold) = ChargeHold().apply(live)
        val (out, _) = hold.apply(EvTelemetryPacket(vehicleProfileId = "ioniq5", obdConnected = false, socPercent = 7f))
        assertEquals(62f, out.socPercent)
    }

    @Test
    fun `fresh reading replaces the hold, implausible one does not`() {
        val (_, hold) = ChargeHold().apply(live)
        val (out, hold2) = hold.apply(live.copy(socPercent = 60f))
        assertEquals(60f, out.socPercent)
        val (out2, _) = hold2.apply(live.copy(socPercent = 0f))
        assertEquals(60f, out2.socPercent)
    }

    @Test
    fun `not connected until every held field is live again`() {
        val (_, held) = ChargeHold().apply(live)
        val (_, away) = held.apply(EvTelemetryPacket(vehicleProfileId = "ioniq5", obdConnected = false))
        // Reconnected, but only SOC read so far.
        val partial = EvTelemetryPacket(vehicleProfileId = "ioniq5", obdConnected = true, socPercent = 61f, timestampMs = 1_000)
        val (out1, h1) = away.apply(partial)
        assertFalse(out1.obdConnected)
        assertEquals(61f, out1.socPercent) // live value shown even while gated
        assertEquals(1234.5, out1.cumulativeDischargedKwh, 0.0)
        val (out2, _) = h1.apply(live.copy(socPercent = 61f, timestampMs = 4_000))
        assertTrue(out2.obdConnected)
    }

    @Test
    fun `goes connected after the wait even if a field never returns`() {
        val (_, held) = ChargeHold().apply(live)
        val partial = EvTelemetryPacket(vehicleProfileId = "ioniq5", obdConnected = true, socPercent = 61f, timestampMs = 1_000)
        val (_, h1) = held.apply(partial)
        val (out, _) = h1.apply(partial.copy(timestampMs = 1_000 + ChargeHold.LIVE_WAIT_MS))
        assertTrue(out.obdConnected)
    }

    @Test
    fun `a second car with the same preset starts empty, an unknown adapter keeps the hold`() {
        val away = EvTelemetryPacket(vehicleProfileId = "ioniq5", obdConnected = false)
        val (_, hold) = ChargeHold().apply(live, "A")
        val (same, kept) = hold.apply(away, null) // process restarted, nothing connected yet
        assertEquals(live.socPercent, same.socPercent)
        assertTrue(kept.apply(away, "B").first.socPercent.isNaN())
        assertEquals(live.socPercent, kept.apply(away, "A").first.socPercent)
    }

    @Test
    fun `a different car starts empty`() {
        val (_, hold) = ChargeHold().apply(live)
        val (out, _) = hold.apply(EvTelemetryPacket(vehicleProfileId = "id4", obdConnected = false))
        assertTrue(out.socPercent.isNaN())
    }
}
