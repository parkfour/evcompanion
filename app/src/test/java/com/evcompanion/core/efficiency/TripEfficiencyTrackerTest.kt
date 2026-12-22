package com.evcompanion.core.efficiency

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TripEfficiencyTrackerTest {

    @Test
    fun `update returns null average when insufficient distance or energy`() {
        val tracker = TripEfficiencyTracker()
        val snap = tracker.update(
            speedMph = 60.0,
            batteryPowerKw = 15.0,
            cumDischargedKwh = 100.0,
            cumChargedKwh = 10.0,
            odometerMiles = 1000.0,
        )
        // First sample seeds baseline, delta is 0
        assertNull(snap.tripAverageMiPerKwh)
        assertEquals(0.0, snap.tripDistanceMiles!!, 0.001)
        assertEquals(0.0, snap.tripNetKwh!!, 0.001)
    }

    @Test
    fun `update computes accurate trip average efficiency`() {
        val tracker = TripEfficiencyTracker()
        // Baseline
        tracker.update(60.0, 15.0, 100.0, 10.0, 1000.0)

        // Driven 10 miles (unpolled, so the jump needs a second matching reading), discharged
        // 3.5 kWh, regen charged 0.5 kWh -> net 3.0 kWh
        tracker.update(60.0, 15.0, 103.5, 10.5, 1010.0)
        val snap = tracker.update(
            speedMph = 60.0,
            batteryPowerKw = 15.0,
            cumDischargedKwh = 103.5,
            cumChargedKwh = 10.5,
            odometerMiles = 1010.0,
        )

        assertEquals(10.0, snap.tripDistanceMiles!!, 0.001)
        assertEquals(3.0, snap.tripNetKwh!!, 0.001)
        // 10 miles / 3.0 kWh = 3.333 mi/kWh
        assertNotNull(snap.tripAverageMiPerKwh)
        assertEquals(3.333, snap.tripAverageMiPerKwh!!, 0.01)
    }

    @Test
    fun `instant efficiency detects regen`() {
        val tracker = TripEfficiencyTracker()
        val snap = tracker.update(
            speedMph = 45.0,
            batteryPowerKw = -25.0, // Regen
            cumDischargedKwh = 100.0,
            cumChargedKwh = 10.0,
            odometerMiles = 1000.0,
        )
        assertTrue(snap.isRegen)
        assertNull(snap.instantMiPerKwh)
    }

    @Test
    fun `instant efficiency computes speed over power when cruising`() {
        val tracker = TripEfficiencyTracker(emaAlpha = 1.0) // raw
        val snap = tracker.update(
            speedMph = 60.0,
            batteryPowerKw = 15.0,
            cumDischargedKwh = 100.0,
            cumChargedKwh = 10.0,
            odometerMiles = 1000.0,
        )
        // 60 / 15 = 4.0 mi/kWh
        assertEquals(4.0, snap.instantMiPerKwh!!, 0.01)
    }

    @Test
    fun `energy charged at a standstill is left out of the trip`() {
        val tracker = TripEfficiencyTracker()
        tracker.update(60.0, 15.0, 100.0, 10.0, 1000.0)
        // Drive 10 mi using 3 kWh, then stop and DC fast charge 50 kWh, then drive 10 more mi using 3 kWh.
        // (Each 10-mile jump is read twice - one unrepeated jump is treated as a garbage frame.)
        tracker.update(60.0, 15.0, 103.0, 10.0, 1010.0)
        tracker.update(60.0, 15.0, 103.0, 10.0, 1010.0)
        tracker.update(0.0, -120.0, 103.0, 35.0, 1010.0)
        tracker.update(0.0, -120.0, 103.0, 60.0, 1010.0)
        tracker.update(60.0, 15.0, 106.0, 60.0, 1020.0)
        val snap = tracker.update(60.0, 15.0, 106.0, 60.0, 1020.0)

        assertEquals(6.0, snap.tripNetKwh!!, 0.001)
        assertEquals(20.0 / 6.0, snap.tripAverageMiPerKwh!!, 0.001)
    }

    @Test
    fun `speed fills in tenths between whole-mile odometer ticks`() {
        val tracker = TripEfficiencyTracker()
        var t = 0L
        fun at(odo: Double, seconds: Int) = (1..seconds).map {
            t += 1000L
            tracker.update(36.0, 15.0, 100.0, 10.0, odo, t).tripDistanceMiles!!
        }.last()
        tracker.update(36.0, 15.0, 100.0, 10.0, 1000.0, t)

        // 36 mph = 0.01 mi/s
        assertEquals(0.3, at(1000.0, 30), 0.001)
        // The first tick after 0.4 mi: the start was at x.6, so it counts only what was driven.
        assertEquals(0.4, at(1001.0, 10), 0.001)
        assertEquals(0.9, at(1001.0, 50), 0.001)
        // The second tick resyncs to the odometer: 0.31 to the first tick + 1 mile.
        assertEquals(1.31, at(1002.0, 1), 0.001)
        assertEquals(1.81, at(1002.0, 50), 0.001)
    }

    @Test
    fun `distance never goes backwards when speed ran ahead of a km odometer tick`() {
        val tracker = TripEfficiencyTracker()
        val km = 0.621371
        tracker.update(36.0, 15.0, 100.0, 10.0, 1000 * km, 0L)
        tracker.update(36.0, 15.0, 100.0, 10.0, 1000 * km, 1_000L) // seeds the clock
        tracker.update(36.0, 15.0, 100.0, 10.0, 1001 * km, 2_000L) // first tick
        // 70 s at 0.01 mi/s: 0.7 mi integrated, past the 0.62 mi the odometer will report.
        val ahead = (3..72).map { tracker.update(36.0, 15.0, 100.0, 10.0, 1001 * km, it * 1_000L) }.last().tripDistanceMiles!!
        val atTick = tracker.update(36.0, 15.0, 100.0, 10.0, 1002 * km, 73_000L).tripDistanceMiles!!
        assertTrue(ahead > 0.01 + km)
        assertEquals(ahead, atTick, 0.0)
    }

    @Test
    fun `a polling stall is not integrated and the odometer catches up`() {
        val tracker = TripEfficiencyTracker()
        tracker.update(60.0, 15.0, 100.0, 10.0, 1000.0, 0L)
        tracker.update(60.0, 15.0, 100.0, 10.0, 1000.0, 1_000L)
        val afterStall = tracker.update(60.0, 15.0, 100.0, 10.0, 1000.0, 600_000L)
        assertEquals(1.0 / 60.0, afterStall.tripDistanceMiles!!, 0.001)
        tracker.update(60.0, 15.0, 100.0, 10.0, 1010.0, 601_000L) // a jump this big needs a second reading
        val caughtUp = tracker.update(60.0, 15.0, 100.0, 10.0, 1010.0, 602_000L)
        // The start fraction is unknown here, so the first tick counts the 9 whole miles surely driven.
        assertEquals(9.0, caughtUp.tripDistanceMiles!!, 0.001)
    }

    @Test
    fun `a one-off garbage odometer reading adds no distance`() {
        val tracker = TripEfficiencyTracker()
        tracker.update(0.0, 0.0, 100.0, 10.0, 49_370.0)
        // 2026-12-17 charge stop: the cluster answered with another frame's bytes, once each.
        tracker.update(0.0, 0.0, 100.0, 10.0, 56_476.0)
        tracker.update(0.0, 0.0, 100.0, 10.0, 49_370.0)
        tracker.update(0.0, 0.0, 100.0, 10.0, 407_385.0)
        val snap = tracker.update(30.0, 10.0, 101.0, 10.0, 49_371.0)
        assertEquals(1.0, snap.tripDistanceMiles!!, 0.001)
    }
}
