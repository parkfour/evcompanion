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
    fun `cycles through multiple recorded responses for the same command then loops back`() = runTest {
        val log = listOf(
            "14:32:10.100 I/BleObdTransport: TX: 22E004",
            "14:32:10.200 I/BleObdTransport: RX: 62E00420",
            "14:32:10.300 I/BleObdTransport: TX: 22E004",
            "14:32:10.400 I/BleObdTransport: RX: 62E00440",
        )
        val transport = ReplayObdTransport(log)

        assertEquals("62E00420", transport.sendRaw("22E004"))
        assertEquals("62E00440", transport.sendRaw("22E004"))
        assertEquals("62E00420", transport.sendRaw("22E004"))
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

        transport.startLocationPlayback()

        org.junit.Assert.assertFalse(transport.isUsingRecordedLocations)
        org.junit.Assert.assertNull(transport.simulatedLocation.value)
        transport.stopLocationPlayback()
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
