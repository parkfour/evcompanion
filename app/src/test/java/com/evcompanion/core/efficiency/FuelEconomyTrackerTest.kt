package com.evcompanion.core.efficiency

import com.evcompanion.core.efficiency.FuelEconomyTracker.Companion.litersPerHour
import com.evcompanion.core.vehicle.VehicleProfile.FuelType.DIESEL
import com.evcompanion.core.vehicle.VehicleProfile.FuelType.GASOLINE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FuelEconomyTrackerTest {

    @Test
    fun `the measured fuel rate wins over air flow`() {
        assertEquals(7.5, litersPerHour(7.5, 20.0, 1.0, GASOLINE)!!, 0.0)
        assertEquals(0.0, litersPerHour(0.0, 20.0, 1.0, GASOLINE)!!, 0.0) // fuel cut while coasting
    }

    @Test
    fun `gasoline fuel burn comes from air flow at 14_7 to 1`() {
        // 20 g/s air = 1.3605 g/s fuel = 4898 g/h = 6.57 L/h
        assertEquals(6.574, litersPerHour(null, 20.0, null, GASOLINE)!!, 0.01)
    }

    @Test
    fun `diesel needs the commanded air-fuel ratio`() {
        assertNull(litersPerHour(null, 40.0, null, DIESEL))
        assertNull(litersPerHour(null, 40.0, 0.0, DIESEL))
        // Twice as lean burns half the fuel.
        val stoich = litersPerHour(null, 40.0, 1.0, DIESEL)!!
        assertEquals(11.936, stoich, 0.01)
        assertEquals(stoich / 2, litersPerHour(null, 40.0, 2.0, DIESEL)!!, 1e-9)
    }

    @Test
    fun `nothing measured means nothing shown`() {
        assertNull(litersPerHour(null, null, null, GASOLINE))
        val s = FuelEconomyTracker().update(60.0, null, 0L)
        assertNull(s.instantMpg)
        assertNull(s.tripMpg)
        assertNull(s.tripLiters)
    }

    @Test
    fun `instant and trip economy`() {
        val t = FuelEconomyTracker()
        val gallonsPerHour2 = 2 * 3.785411784
        assertEquals(30.0, t.update(60.0, gallonsPerHour2, 0L).instantMpg!!, 0.001)
        var last = t.update(60.0, gallonsPerHour2, 1_000L)
        for (s in 2..600) last = t.update(60.0, gallonsPerHour2, s * 1_000L)
        assertEquals(10.0, last.tripMiles, 0.001)
        assertEquals(30.0, last.tripMpg!!, 0.001)
        // Ten minutes idling at 0.5 gal/h pulls the trip average down and reads 0 right now.
        for (s in 601..1200) last = t.update(0.0, gallonsPerHour2 / 4, s * 1_000L)
        assertEquals(0.0, last.instantMpg!!, 0.0)
        assertEquals(24.0, last.tripMpg!!, 0.01)
        t.reset()
        assertEquals(0.0, t.update(60.0, 1.0, 1_300_000L).tripMiles, 0.0)
    }

    @Test
    fun `a polling stall adds no distance`() {
        val t = FuelEconomyTracker()
        t.update(60.0, 5.0, 0L)
        assertEquals(0.0, t.update(60.0, 5.0, 60_000L).tripMiles, 0.0)
    }
}
