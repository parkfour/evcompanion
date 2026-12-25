package com.evcompanion.core.obd

import com.evcompanion.core.obd.CarCheck.Companion.DIESEL
import com.evcompanion.core.obd.CarCheck.Companion.GAS
import com.evcompanion.core.obd.CarCheck.Companion.HYBRID
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarCheckTest {

    private suspend fun check(vararg replies: Pair<String, String>): CarCheck? {
        val transport = FakeObdTransport().apply { replies.forEach { (pid, reply) -> respondTo(pid, reply) } }
        return CarCheck.run(Elm327Driver(transport).apply { autoProtocol = true })
    }

    @Test
    fun `follows the ranges, merges what several modules answer and reads the fuel type`() = runTest {
        val check = check(
            // Engine: 0C 0D 10 and the next range; a second module adds 05.
            "0100" to "41 00 00 19 00 01\r41 00 08 00 00 00",
            "0120" to "41 20 00 00 00 01",
            "0140" to "41 40 00 00 80 20", // 51 and 5B, no further range
            "0151" to "41 51 11",
        )!!
        assertEquals(setOf(0x05, 0x0C, 0x0D, 0x10, 0x20, 0x40, 0x51, 0x5B), check.supportedPids)
        assertEquals(17, check.fuelTypeCode)
        assertTrue(check.lacks(0x5E))
        assertTrue(check.lacks(0xA6)) // the range isn't there at all
        assertFalse(check.lacks(0x0C))
    }

    @Test
    fun `a range that fails is unknown, not missing`() = runTest {
        val check = check("0100" to "41 00 00 18 00 01")!!
        assertTrue(check.lacks(0x10))
        assertFalse(check.lacks(0x2F))
        assertNull(check.fuelTypeCode)
    }

    @Test
    fun `silence or nonsense is no answer`() = runTest {
        assertNull(check())
        assertNull(check("0100" to "41 00 00 00 00 00"))
    }

    @Test
    fun `suggests a generic preset that fits better`() {
        fun better(current: String?, code: Int?, vararg pids: Int) = CarCheck(pids.toSet(), fuelTypeCode = code).betterPreset(current)
        assertEquals(HYBRID, better(GAS, 17))
        assertEquals(HYBRID, better(GAS, 1, 0x5B)) // plain gasoline, but it has a drive battery
        assertEquals(HYBRID, better(GAS, null, 0x9A))
        assertEquals(DIESEL, better(GAS, 4))
        assertEquals(DIESEL, better(GAS, 19)) // diesel hybrid: the fuel maths matters most
        assertEquals(GAS, better(DIESEL, 1))
        assertEquals(HYBRID, better(DIESEL, 17))
        assertEquals(DIESEL, better(HYBRID, 4))
        // Right already, or nothing known.
        assertNull(better(GAS, 1))
        assertNull(better(GAS, null))
        assertNull(better(DIESEL, 4))
        assertNull(better(DIESEL, 21, 0x5B)) // could be a diesel hybrid
        assertNull(better(HYBRID, 1))
        // Never a preset somebody chose for a particular car.
        assertNull(better("ioniq5_awd_77kwh", 17))
        assertNull(better("my_import", 4))
    }
}
