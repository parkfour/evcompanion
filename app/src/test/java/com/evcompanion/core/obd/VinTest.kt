package com.evcompanion.core.obd

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class VinTest {

    private val vin = "KM8TESTTEST123456"
    private val vinHex = vin.toByteArray().joinToString("") { "%02X".format(it) }

    @Test
    fun `an EV that ignores the standard request is asked module by module`() = runTest {
        val transport = FakeObdTransport().apply { respondTo("22F190", "62F190$vinHex") }
        assertEquals(vin, Vin.read(Elm327Driver(transport), listOf("7E4", "7E4", "7E2")))
        assertEquals(listOf("ATSH 7DF", "0902", "ATSH 7E4", "22F190"), transport.sentCommands)
    }

    @Test
    fun `a 29-bit car stays on its protocol, and silence is no VIN`() = runTest {
        val transport = FakeObdTransport()
        assertNull(Vin.read(Elm327Driver(transport), List(9) { "18DA0${it}F1" }))
        assertFalse("ATSH 7DF" in transport.sentCommands)
        assertEquals(4, transport.sentCommands.count { it == "22F190" })
    }

    @Test
    fun `filler and two modules talking at once are not a VIN`() {
        assertNull(Vin.parse(ByteArray(17) { '0'.code.toByte() }))
        assertNull(Vin.parse(ByteArray(20) { 0xFF.toByte() }))
        assertNull(Vin.parse("\u0001KM8I\u0002\u0001KM8TEST".toByteArray()))
    }

    @Test
    fun `the log never shows a VIN, also when the reply comes late`() {
        val reply = "014\r0:4902014B4D38\r1:54455354544553\r2:54313233343536"
        assertEquals("(VIN hidden)", Vin.loggable("0902", reply))
        assertEquals("(VIN hidden)", Vin.loggable("ATSH 7E4", reply))
        assertEquals("(VIN hidden)", Vin.loggable("220101", "62 F1 90 $vinHex"))
        assertEquals("NO DATA\\r", Vin.loggable("0902", "NO DATA\r"))
        assertEquals("41 0D 60\\r", Vin.loggable("010D", "41 0D 60\r"))
    }
}
