package com.evcompanion.core.efficiency

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FuelUsedCounterTest {

    private class MapStore : FuelUsedStore {
        val saved = mutableMapOf<String, Double>()
        override fun load(adapterKey: String) = saved[adapterKey]
        override fun save(adapterKey: String, liters: Double) { saved[adapterKey] = liters }
    }

    private val store = MapStore()
    private fun counter(key: String = "VAN") = FuelUsedCounter(store).apply { start(key) }

    /** One reading a second for [seconds] seconds, both ends included. */
    private fun FuelUsedCounter.burn(litersPerHour: Double?, fromS: Int, seconds: Int) =
        (fromS..fromS + seconds).forEach { update(litersPerHour, it * 1_000L) }

    @Test
    fun `unknown until measured, then integrates and never drops`() {
        val c = counter()
        assertNull(c.total)
        c.update(null, 0)
        assertNull(c.total)
        var last = 0.0
        for (s in 0..600) {
            c.update(if (s % 100 < 10) 0.0 else 6.0, s * 1_000L) // coasting now and then
            val now = c.total!!
            assertTrue(now >= last)
            last = now
        }
        assertEquals(0.9, last, 0.01) // 90% of 10 min at 6 L/h
    }

    @Test
    fun `gaps and nonsense add nothing`() {
        val c = counter()
        c.burn(6.0, 0, 60)
        val before = c.total!!
        c.update(6.0, 3_600_000) // an hour unseen
        listOf(-5.0, Double.NaN, Double.POSITIVE_INFINITY, null).forEachIndexed { i, bad -> c.update(bad, 3_601_000L + i * 1_000) }
        c.update(6.0, 3_606_000)
        assertEquals(before, c.total!!, 1e-9)
    }

    @Test
    fun `a restart goes on from exactly what was reported`() {
        val c = counter()
        c.burn(20.0, 0, 61)
        val told = c.total!!
        val restarted = counter() // killed without warning
        assertEquals(told, restarted.total!!, 0.0)
        restarted.burn(20.0, 0, 60)
        assertTrue(restarted.total!! > told)
    }

    @Test
    fun `each adapter has its own total`() {
        val c = counter()
        c.burn(6.0, 0, 60)
        val van = c.total!!
        c.start("TRUCK")
        assertNull(c.total)
        c.burn(12.0, 100, 10)
        c.start("VAN")
        assertEquals(van, c.total!!, 0.005)
    }
}
