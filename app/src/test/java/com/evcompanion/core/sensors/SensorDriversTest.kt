package com.evcompanion.core.sensors

import com.evcompanion.core.bm6.Bm6Protocol
import com.evcompanion.core.obd.ReplayObdTransport
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Cipher

class SensorDriversTest {

    private fun List<SensorReading>?.byName() = orEmpty().associate { it.quantity to it.value }

    @Test
    fun `BM2 voltage from the documented decrypted sample`() {
        // From KrystianD/bm2-battery-monitor: F5 5081.. -> 0x508 = 1288 -> 12.88 V
        val packet = Bm2Driver.crypt(Cipher.ENCRYPT_MODE, "F550816400FA00000000000000000000".hexToByteArray())

        assertEquals(mapOf("Voltage" to 12.88), Bm2Driver.decode(packet).byName())
    }

    @Test
    fun `BM2 ignores non-voltage packets and odd lengths`() {
        assertNull(Bm2Driver.decode(Bm2Driver.crypt(Cipher.ENCRYPT_MODE, "E7000000000000000000000000000000".hexToByteArray())))
        assertNull(Bm2Driver.decode(ByteArray(10)))
    }

    @Test
    fun `BM6 driver keeps the existing value names`() {
        val packet = Bm6Protocol.crypt(Cipher.ENCRYPT_MODE, "d1550700140b5a04ec00000000000000".hexToByteArray())
        val values = SensorHub.toValues(Bm6Driver.label, Bm6Driver.decode(packet)!!, 0L)

        assertEquals(setOf("BM6 Voltage", "BM6 SOC", "BM6 Temperature"), values.keys)
        assertEquals(12.60, values.getValue("BM6 Voltage").value, 1e-9)
        assertEquals("BM6 V", values.getValue("BM6 Voltage").displayName)
    }

    @Test
    fun `RuuviTag RAWv2 official test vector`() {
        // docs.ruuvi.com "valid data" vector, wrapped as flags + manufacturer data (0x0499), zero-padded like Android's buffer.
        val raw = "0201061BFF9904" + "0512FC5394C37C0004FFFC040CAC364200CDCBB8334C884F" + "00000000"
        val advert = Advertisement("Ruuvi 884F", "CB:B8:33:4C:88:4F", -60, raw.hexToByteArray())
        assertEquals(RuuviDriver, SensorDrivers.recognize(advert))

        val v = RuuviDriver.decode(advert.raw).byName()
        assertEquals(24.3, v.getValue("Temperature"), 1e-9)
        assertEquals(53.49, v.getValue("Humidity"), 1e-9)
        assertEquals(1000.44, v.getValue("Pressure"), 1e-9)
        assertEquals(0.004, v.getValue("Accel X"), 1e-9)
        assertEquals(-0.004, v.getValue("Accel Y"), 1e-9)
        assertEquals(1.036, v.getValue("Accel Z"), 1e-9)
        assertEquals(2.977, v.getValue("Battery"), 1e-9)
    }

    @Test
    fun `BTHome v2 decodes objects, numbers repeats, and stops at an unknown id`() {
        // info 0x40 (v2, unencrypted); packet id; temp 25.06; humidity 50.55; temp again 0x45 = 21.5; unknown 0xEE
        val serviceData = "40" + "0009" + "02CA09" + "03BF13" + "45D700" + "EE0102"
        val raw = "%02X".format(1 + 2 + serviceData.length / 2) + "16D2FC" + serviceData
        val advert = Advertisement("SBHT-003C", "11:22:33:44:55:66", -70, raw.hexToByteArray())
        assertEquals(BtHomeDriver, SensorDrivers.recognize(advert))

        val v = BtHomeDriver.decode(advert.raw).byName()
        assertEquals(setOf("Temperature", "Humidity", "Temperature 2"), v.keys)
        assertEquals(25.06, v.getValue("Temperature"), 1e-9)
        assertEquals(50.55, v.getValue("Humidity"), 1e-9)
        assertEquals(21.5, v.getValue("Temperature 2"), 1e-9)
    }

    @Test
    fun `BTHome signed values and encrypted packets`() {
        fun advert(serviceData: String) = ("%02X".format(3 + serviceData.length / 2) + "16D2FC" + serviceData).hexToByteArray()

        assertEquals(-15.0, BtHomeDriver.decode(advert("40" + "456AFF")).byName().getValue("Temperature"), 1e-9) // 0xFF6A = -150 x 0.1
        assertNull(BtHomeDriver.decode(advert("41" + "02CA09"))) // encryption bit set
    }

    @Test
    fun `a final value of zero survives the removal of Android's buffer padding`() {
        // BTHome humidity 0x2E = 0 as the very last byte, then the zero padding of a 62-byte buffer.
        val raw = ("06" + "16D2FC" + "40" + "2E00").hexToByteArray() + ByteArray(20)
        val advert = Advertisement(null, "11:22:33:44:55:66", -70, raw)

        assertEquals(7, advert.raw.size)
        assertEquals(mapOf("Humidity" to 0.0), BtHomeDriver.decode(advert.raw).byName())
    }

    @Test
    fun `labels stay unique without spaces`() {
        assertEquals("BM6", SensorHub.uniqueLabel("BM6", emptySet()))
        assertEquals("BM6-3", SensorHub.uniqueLabel("BM6", setOf("BM6", "BM6-2")))
    }

    @Test
    fun `claims survive a save and load`() {
        val claims = listOf(ClaimedSensor("AA:BB:CC:DD:EE:FF", "bm2", "BM2"), ClaimedSensor("11:22:33:44:55:66", "ruuvi", "Ruuvi-2"))
        assertEquals(claims, SensorRepository.decode(SensorRepository.encode(claims)))
    }

    @Test
    fun `a logged packet replays through the same driver`() = runTest {
        val packet = Bm2Driver.crypt(Cipher.ENCRYPT_MODE, "F550816400FA00000000000000000000".hexToByteArray())
        val line = "10:00:00.000 I/SensorHub: " + SensorHub.rxLine("bm2", "BM2", "AA:BB:CC:DD:EE:FF", packet, Bm2Driver.decode(packet))
        assertTrue(line.contains("..:DD:EE:FF"))

        val replay = ReplayObdTransport(listOf(line), clock = { 0L })
        var replayed: List<SensorReading>? = null
        replay.onSensorPacket = { driverId, _, bytes -> replayed = SensorDrivers.byId(driverId)?.decode(bytes) }
        replay.advancePlayback()

        assertEquals(mapOf("Voltage" to 12.88), replayed.byName())
    }
}
