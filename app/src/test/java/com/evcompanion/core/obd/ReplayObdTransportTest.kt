package com.evcompanion.core.obd

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class ReplayObdTransportTest {

    @Test
    fun `replays the recorded response for a captured command`() = runTest {
        val log = listOf(
            "14:32:10.100 I/BleObdTransport: TX: 22E004",
            "14:32:10.200 I/BleObdTransport: RX: 62E0045A\\r\\r",
        )
        val transport = ReplayObdTransport(log)

        assertEquals("62E0045A\r\r", transport.sendRaw("22E004"))
    }

    @Test
    fun `answers with the response recorded most recently before the replay clock`() = runTest {
        val log = listOf(
            "14:32:10.100 I/BleObdTransport: TX: 22E004",
            "14:32:10.200 I/BleObdTransport: RX: 62E00420",
            "14:32:12.100 I/BleObdTransport: TX: 22E004",
            "14:32:12.200 I/BleObdTransport: RX: 62E00440",
        )
        var now = 1_000_000L
        val transport = ReplayObdTransport(log, clock = { now })
        transport.connect("ignored")

        assertEquals("62E00420", transport.sendRaw("22E004")) // log time 10.100
        assertEquals("62E00420", transport.sendRaw("22E004")) // repeated asks don't skip ahead
        now += 2_000                                          // log time 12.100
        assertEquals("62E00440", transport.sendRaw("22E004"))
    }

    @Test
    fun `speed factor runs the log faster than real time`() = runTest {
        val log = listOf(
            "14:32:10.000 I/BleObdTransport: TX: 22E004",
            "14:32:10.100 I/BleObdTransport: RX: 62E00420",
            "14:32:14.000 I/BleObdTransport: TX: 22E004",
            "14:32:14.100 I/BleObdTransport: RX: 62E00440",
            "14:32:20.000 I/X: end",
        )
        var now = 0L
        val transport = ReplayObdTransport(log, speed = 4.0, clock = { now })
        transport.connect("ignored")

        now = 1_000 // 4 s of log time
        assertEquals("62E00440", transport.sendRaw("22E004"))
    }

    @Test
    fun `loops back to the start once the clock passes the end of the log`() = runTest {
        val log = listOf(
            "14:32:10.000 I/BleObdTransport: TX: 22E004",
            "14:32:10.100 I/BleObdTransport: RX: 62E00420",
            "14:32:11.000 I/BleObdTransport: TX: 22E004",
            "14:32:11.100 I/BleObdTransport: RX: 62E00440",
        )
        var now = 0L
        val transport = ReplayObdTransport(log, clock = { now })
        transport.connect("ignored")

        now = 1_150 // span is 1.1 s, so this is 0.049 s into the second pass
        assertEquals("62E00420", transport.sendRaw("22E004"))
    }

    @Test
    fun `a log without timestamps still cycles through responses in order`() = runTest {
        val log = listOf("TX: 22E004", "RX: 62E00420", "TX: 22E004", "RX: 62E00440")
        val transport = ReplayObdTransport(log)

        assertEquals("62E00420", transport.sendRaw("22E004"))
        assertEquals("62E00440", transport.sendRaw("22E004"))
        assertEquals("62E00420", transport.sendRaw("22E004"))
    }

    @Test
    fun `a drive crossing midnight keeps counting forward`() {
        val times = ReplayObdTransport.normalizedTimestamps(
            listOf("23:59:59.000 I/X: a", "00:00:01.000 I/X: b", "no time here"),
        )
        assertEquals(listOf(86_399_000L, 86_401_000L, null), times)
    }

    @Test
    fun `sensor packets fire when the clock reaches their recorded time`() = runTest {
        val log = listOf(
            "14:32:10.000 I/BleObdTransport: TX: 22E004",
            "14:32:11.000 I/SensorHub: SENSOR RX bm6 BM6 ..:AA:BB:CC 0A0B -> Voltage=12.600",
            "14:32:13.000 I/SensorHub: SENSOR RX ruuvi Ruuvi-2 ..:DD:EE:FF FF99 -> UNPARSED",
        )
        var now = 0L
        val transport = ReplayObdTransport(log, clock = { now })
        val fired = mutableListOf<String>()
        transport.onSensorPacket = { driver, label, packet -> fired += "$driver $label ${packet.size}" }
        transport.connect("ignored")
        transport.stopPlayback() // drive it by hand instead of the background loop

        transport.advancePlayback()
        assertEquals(emptyList<String>(), fired)
        now = 1_500
        transport.advancePlayback()
        assertEquals(listOf("bm6 BM6 2"), fired)
        now = 3_000
        transport.advancePlayback()
        assertEquals(listOf("bm6 BM6 2", "ruuvi Ruuvi-2 2"), fired)
    }

    @Test
    fun `replay address carries an optional speed`() {
        assertEquals("/x/log.txt" to 1.0, ReplayObdTransport.parseAddress("replay:/x/log.txt"))
        assertEquals("/x/log.txt" to 4.0, ReplayObdTransport.parseAddress(ReplayObdTransport.address("/x/log.txt", 4.0)))
        assertEquals("replay:/x/log.txt", ReplayObdTransport.address("/x/log.txt"))
    }

    @Test
    fun `an AT command never seen in the log defaults to OK`() = runTest {
        val transport = ReplayObdTransport(emptyList())

        assertEquals("OK", transport.sendRaw("ATZ"))
    }

    @Test
    fun `a non-AT command never seen in the log defaults to NO DATA`() = runTest {
        val transport = ReplayObdTransport(emptyList())

        assertEquals("NO DATA", transport.sendRaw("22BC06"))
    }

    @Test
    fun `command matching is case-insensitive`() = runTest {
        val log = listOf(
            "14:32:10.100 I/BleObdTransport: TX: atsh770",
            "14:32:10.200 I/BleObdTransport: RX: OK",
        )
        val transport = ReplayObdTransport(log)

        assertEquals("OK", transport.sendRaw("ATSH770"))
    }

    @Test
    fun `connect reports Connected without touching any real transport`() = runTest {
        val transport = ReplayObdTransport(emptyList())

        transport.connect("ignored")

        assertEquals(ObdConnectionState.Connected, transport.connectionState.value)
    }

    @Test
    fun `parses LOC lines from log with coordinates, speed, bearing and timestamp`() = runTest {
        val log = listOf(
            "14:32:10.100 I/BleObdTransport: TX: 22E004",
            "14:32:10.200 I/VehicleLocation: LOC: 37.7749,-122.4194,15.0,25.5,180.0,4.0",
            "14:32:11.200 I/VehicleLocation: LOC: 37.7755,-122.4190,15.5,26.0,182.0,3.5",
        )
        val transport = ReplayObdTransport(log)

        assertEquals(2, transport.recordedLocations.size)
        val pt1 = transport.recordedLocations[0]
        assertEquals(37.7749, pt1.latitude, 1e-6)
        assertEquals(-122.4194, pt1.longitude, 1e-6)
        assertEquals(15.0, pt1.altitude, 1e-6)
        assertEquals(25.5f, pt1.speed, 0.01f)
        assertEquals(180.0f, pt1.bearing, 0.01f)
        assertEquals(4.0f, pt1.accuracy, 0.01f)
        assertEquals(14 * 3600000L + 32 * 60000L + 10 * 1000L + 200L, pt1.timestampMillis)
    }

    @Test
    fun `steps through location points and notifies simulated location`() = runTest {
        val log = listOf(
            "14:32:10.200 I/VehicleLocation: LOC: 37.7749,-122.4194,15.0,25.5,180.0,4.0",
        )
        val transport = ReplayObdTransport(log)
        val point = transport.recordedLocations[0]

        transport.stepLocation(point)

        assertEquals(point, transport.simulatedLocation.value)
    }

    @Test
    fun `does not simulate location when the log has no LOC lines`() = runTest {
        val transport = ReplayObdTransport(listOf("14:32:10.100 I/BleObdTransport: TX: 22E004"))
        var updates = 0
        transport.onLocationUpdated = { updates++ }

        transport.startPlayback()

        org.junit.Assert.assertFalse(transport.isUsingRecordedLocations)
        org.junit.Assert.assertNull(transport.simulatedLocation.value)
        transport.stopPlayback()
    }

    @Test
    fun `calls onDisconnected when disconnect is invoked`() = runTest {
        var disconnectedCalled = false
        val transport = ReplayObdTransport(emptyList())
        transport.onDisconnected = { disconnectedCalled = true }

        transport.disconnect()

        org.junit.Assert.assertTrue(disconnectedCalled)
    }
}
