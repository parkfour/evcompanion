package com.evcompanion.core.obd

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class Elm327DriverTest {

    @Test
    fun `initialize sends the enhanced fast AT init sequence`() = runTest {
        val transport = FakeObdTransport()
        val driver = Elm327Driver(transport)

        driver.initialize()

        assertEquals(
            listOf("ATZ", "ATE0", "ATL0", "ATS0", "ATH0", "ATAT2", "ATST 32", "ATCAF1", "ATCFC1", "ATSP6"),
            transport.sentCommands,
        )
    }

    @Test
    fun `initialize falls back to ATSP0 if ATSP6 is rejected`() = runTest {
        val transport = FakeObdTransport()
        transport.respondTo("ATSP6", "?")
        val driver = Elm327Driver(transport)

        driver.initialize()

        assertEquals(
            listOf("ATZ", "ATE0", "ATL0", "ATS0", "ATH0", "ATAT2", "ATST 32", "ATCAF1", "ATCFC1", "ATSP6", "ATSP0"),
            transport.sentCommands,
        )
    }

    @Test
    fun `requestPid sets header only when it changes`() = runTest {
        val transport = FakeObdTransport()
        transport.respondTo("220102", "62 01 02 AA BB")
        transport.respondTo("220103", "62 01 03 AA BB")
        transport.respondTo("220100", "62 01 00 AA BB")
        val driver = Elm327Driver(transport)

        driver.requestPid("0x220102", "7E4")
        driver.requestPid("0x220103", "7E4")
        driver.requestPid("0x220100", "7B3")

        assertEquals(
            listOf("ATSH 7E4", "220102", "220103", "ATSH 7B3", "220100"),
            transport.sentCommands,
        )
    }

    @Test
    fun `requestPid configures custom CRA for header 770 and restores ATAR when leaving 770`() = runTest {
        val transport = FakeObdTransport()
        transport.respondTo("22BC03", "62 BC 03 00 00 00 00")
        transport.respondTo("220102", "62 01 02 AA BB")
        // From the IONIQ 5 vehicle profile (ecus[].receiveFilter) - set by PollingEngine.
        val driver = Elm327Driver(transport).apply { receiveFilters = mapOf("770" to "778") }

        driver.requestPid("0x22BC03", "770")
        driver.requestPid("0x220102", "7E4")

        assertEquals(
            listOf("ATSH 770", "ATCRA 778", "22BC03", "ATSH 7E4", "ATAR", "220102"),
            transport.sentCommands,
        )
    }

    @Test
    fun `requestPid throws instead of silently continuing when a header switch is not acknowledged`() = runTest {
        val transport = FakeObdTransport()
        transport.respondTo("ATSH 7E4", "?")
        transport.respondTo("220102", "62 01 02 AA BB")
        val driver = Elm327Driver(transport)

        val error = runCatching { driver.requestPid("0x220102", "7E4") }.exceptionOrNull()

        assertTrue(error is ObdTransportException)
    }

    @Test
    fun `29-bit header switches to protocol 7 with priority and back to protocol 6 for 11-bit`() = runTest {
        val transport = FakeObdTransport()
        transport.respondTo("2227C6", "62 27 C6 80 00")
        transport.respondTo("220101", "62 01 01 AA")
        val driver = Elm327Driver(transport).apply { receiveFilters = mapOf("18DACBF1" to "18DAF1CB") }

        driver.requestPid("0x2227C6", "18DACBF1")
        driver.requestPid("0x220101", "7E4")

        assertEquals(
            listOf(
                "ATSP7", "ATCP 18", "ATSH DACBF1", "ATCRA 18DAF1CB", "2227C6",
                "ATSP6", "ATSH 7E4", "ATAR", "220101",
            ),
            transport.sentCommands,
        )
    }

    @Test
    fun `a half-done switch to 29-bit does not stop the next 11-bit request from re-addressing`() = runTest {
        val transport = FakeObdTransport()
        transport.respondTo("ATCP 1D", "?")
        transport.respondTo("220101", "62 01 01 AA")
        val driver = Elm327Driver(transport)
        driver.requestPid("0x220101", "7E4")

        runCatching { driver.requestPid("0x224801", "1DD01635") }
        transport.sentCommands.clear()
        driver.requestPid("0x220101", "7E4")

        assertEquals(listOf("ATSP6", "ATSH 7E4", "220101"), transport.sentCommands)
    }

    @Test
    fun `extended address and flow control are set for the ECU and cleared when leaving it`() = runTest {
        val transport = FakeObdTransport()
        transport.respondTo("22DDBC", "62 DD BC 03 E8")
        transport.respondTo("220101", "62 01 01 AA")
        val driver = Elm327Driver(transport).apply {
            receiveFilters = mapOf("6F1:07" to "607")
            flowControlHeaders = setOf("6F1:07")
        }

        driver.requestPid("0x22DDBC", "6F1:07")
        driver.requestPid("0x220101", "7E4")

        assertEquals(
            listOf(
                "ATSH 6F1", "ATCEA 07", "ATCRA 607", "ATFCSH 6F1", "ATFCSD 07300000", "ATFCSM1", "22DDBC",
                "ATSH 7E4", "ATCEA", "ATAR", "ATFCSM0", "220101",
            ),
            transport.sentCommands,
        )
    }

    @Test
    fun `diagnostic session is opened for its ECU and refreshed only after the refresh interval`() = runTest {
        val transport = FakeObdTransport()
        transport.respondTo("221802", "62 18 02 02 49")
        var now = 0L
        val driver = Elm327Driver(transport) { now }.apply { diagnosticSessions = mapOf("7E5" to "03") }

        driver.requestPid("0x221802", "7E5")
        now = 1_000
        driver.requestPid("0x221802", "7E5")
        now = 2_500
        driver.requestPid("0x221802", "7E5")

        assertEquals(
            listOf("ATSH 7E5", "1003", "221802", "221802", "1003", "221802"),
            transport.sentCommands,
        )
    }

    @Test
    fun `adapter without extended addressing fails the request instead of asking the wrong module`() = runTest {
        val transport = FakeObdTransport()
        transport.respondTo("ATCEA 07", "?")
        val driver = Elm327Driver(transport)

        val error = runCatching { driver.requestPid("0x22DDBC", "6F1:07") }.exceptionOrNull()

        assertTrue(error is ObdTransportException)
        assertTrue("22DDBC" !in transport.sentCommands)
    }

    @Test
    fun `requestPid returns decoded response bytes with the response framing stripped`() = runTest {
        val transport = FakeObdTransport()
        transport.respondTo("220102", "62 01 02 AA BB")
        val driver = Elm327Driver(transport)

        val bytes = driver.requestPid("0x220102", "7E4")

        assertArrayEquals(byteArrayOf(0xAA.toByte(), 0xBB.toByte()), bytes)
    }

    @Test
    fun `requestPid throws on mismatched SID in response`() = runTest {
        val transport = FakeObdTransport()
        // Response contains SID 0x61 instead of positive response SID 0x62 (to request 0x22)
        transport.respondTo("220102", "61 01 02 AA BB")
        val driver = Elm327Driver(transport)

        val error = runCatching { driver.requestPid("0x220102", "7E4") }.exceptionOrNull()
        assertTrue("Expected ObdTransportException, got $error", error is ObdTransportException)
    }

    @Test
    fun `requestPid throws on mismatched DID echo in response`() = runTest {
        val transport = FakeObdTransport()
        // Response echoes PID 0105 when 0102 was requested (straggler from previous PID)
        transport.respondTo("220102", "62 01 05 AA BB")
        val driver = Elm327Driver(transport)

        val error = runCatching { driver.requestPid("0x220102", "7E4") }.exceptionOrNull()
        assertTrue("Expected ObdTransportException, got $error", error is ObdTransportException)
    }

    @Test
    fun `requestPid throws on UDS negative response code`() = runTest {
        val transport = FakeObdTransport()
        // UDS NRC: Service 0x22 rejected with conditionNotCorrect (0x22)
        transport.respondTo("220102", "7F 22 22")
        val driver = Elm327Driver(transport)

        val error = runCatching { driver.requestPid("0x220102", "7E4") }.exceptionOrNull()
        assertTrue("Expected ObdNegativeResponseException, got $error", error is ObdResponseParser.ObdNegativeResponseException)
    }

    @Test
    fun `requestPid strips framing from a real packed multi-frame capture`() = runTest {
        val transport = FakeObdTransport()
        transport.respondTo(
            "220105",
            "SEARCHING...02E0:620105FFFB741:0F012C01012C1A2:1B1B1B1B1B1A6C3:34616200004B1D" +
                "4:0003E8272AEB005:410000000000006:001B1B1C1BAAAA",
        )
        val driver = Elm327Driver(transport)

        val bytes = driver.requestPid("220105", "7E4")

        // First data byte is the byte after 62 01 05; SOC display sits at data offset 31.
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0xFB.toByte()), bytes.copyOfRange(0, 2))
        assertEquals(0x41, bytes[31].toInt() and 0xFF) // af/2 -> SOC display 32.5%
    }

    @Test
    fun `auto protocol searches instead of forcing 11-bit CAN, and sends no header`() = runTest {
        val transport = FakeObdTransport()
        transport.respondTo("0100", "SEARCHING...\r41 00 BE 3E B8 13")
        transport.respondTo("ATDPN", "A6")
        transport.respondTo("010C", "41 0C 0B B8")
        val driver = Elm327Driver(transport).apply { autoProtocol = true }

        driver.initialize()
        val data = driver.requestPid("010C", null)

        assertEquals(listOf("ATSP0", "0100", "ATDPN", "010C"), transport.sentCommands.takeLast(4))
        assertArrayEquals(byteArrayOf(0x0B, 0xB8.toByte()), data)
    }

    @Test
    fun `auto protocol goes back to the whole car after asking one module`() = runTest {
        val transport = FakeObdTransport()
        transport.respondTo("ATDPN", "A6")
        transport.respondTo("221E1C", "62 1E 1C 50")
        transport.respondTo("010C", "41 0C 0B B8")
        val driver = Elm327Driver(transport).apply { autoProtocol = true }
        driver.initialize()
        transport.sentCommands.clear()

        driver.requestPid("221E1C", "7E1")
        driver.requestPid("010C", null)
        driver.requestPid("010C", null)

        assertEquals(listOf("ATSH 7E1", "221E1C", "ATSH 7DF", "010C", "010C"), transport.sentCommands)
    }

    @Test
    fun `auto protocol uses the 29-bit whole-car address on a 29-bit car`() = runTest {
        val transport = FakeObdTransport()
        transport.respondTo("ATDPN", "A7")
        transport.respondTo("221E1C", "62 1E 1C 50")
        transport.respondTo("010C", "41 0C 0B B8")
        val driver = Elm327Driver(transport).apply { autoProtocol = true }
        driver.initialize()
        transport.sentCommands.clear()

        driver.requestPid("221E1C", "18DA18F1")
        driver.requestPid("010C", null)

        assertEquals(
            listOf("ATCP 18", "ATSH DA18F1", "221E1C", "ATCP 18", "ATSH DB33F1", "010C"),
            transport.sentCommands,
        )
    }
}
