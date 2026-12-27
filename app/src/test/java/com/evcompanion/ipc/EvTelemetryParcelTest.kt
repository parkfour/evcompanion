package com.evcompanion.ipc

import android.app.Application
import android.os.Parcel
import kotlinx.parcelize.parcelableCreator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The wire format shared with other apps, on a real [Parcel]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class EvTelemetryParcelTest {

    private val gasCar = EvTelemetryPacket(
        timestampMs = 123L, vehicleProfileId = "generic_obd2_gas", obdConnected = true,
        vehicleSpeedKph = 96f, odometerKm = 41_234.5,
        sensorValues = mapOf("BM6 Voltage" to 12.6f), sensorUnits = mapOf("BM6 Voltage" to "V"),
        requestedChargePowerKw = 7f,
        powertrain = EvTelemetryPacket.POWERTRAIN_ICE, fuelType = EvTelemetryPacket.FUEL_DIESEL,
        fuelLevelPercent = 50f, fuelRateLitersPerHour = 6.5f, currentFuelEconomyLPer100Km = 6.8f,
        tripFuelEconomyLPer100Km = 7.2f, cumulativeFuelUsedLiters = 321.125,
        coolantTempCelsius = 90f, oilTempCelsius = 95f, transTempCelsius = 80f, vin = "KM8TESTTEST123456",
    )

    private fun read(write: Parcel.() -> Unit): EvTelemetryPacket = Parcel.obtain().run {
        write()
        setDataPosition(0)
        parcelableCreator<EvTelemetryPacket>().createFromParcel(this).also { recycle() }
    }

    /** Everything up to version 3 of a packet with only the fields named here set, in contract order. */
    private fun Parcel.writeVersions1To3(packetVersion: Int) {
        writeLong(123L)
        writeString("ioniq5_awd_77kwh")
        writeInt(1) // obdConnected
        repeat(4) { writeFloat(Float.NaN) } // soc, efficiencies, pack min temp
        writeInt(0) // isCharging
        writeFloat(Float.NaN) // input power
        repeat(2) { writeDouble(Double.NaN) } // energy counters
        repeat(3) { writeFloat(Float.NaN) } // ambient, cabin, humidity
        writeInt(packetVersion)
        writeFloat(96f) // speed
        writeDouble(41_234.5) // odometer
        repeat(5) { writeFloat(Float.NaN) } // pack max temp .. max charge power
        writeInt(EvTelemetryPacket.CHARGE_PORT_UNKNOWN)
        writeFloat(Float.NaN) // cabin heater
        writeInt(1); writeString("BM6 Voltage"); writeFloat(12.6f)
        writeInt(1); writeString("BM6 Voltage"); writeString("V")
        writeFloat(Float.NaN) // requested charge current
        writeFloat(7f) // requested charge power
    }

    @Test
    fun `every field survives a round trip`() {
        assertEquals(5, EvTelemetryPacket.CURRENT_VERSION)
        assertEquals(gasCar, read { gasCar.writeToParcel(this, 0) })
        val empty = EvTelemetryPacket()
        assertEquals(empty, read { empty.writeToParcel(this, 0) })
    }

    @Test
    fun `versions 1 to 3 keep their positions and versions 4 and 5 follow in the promised order`() {
        val packet = read {
            writeVersions1To3(packetVersion = 5)
            writeString("ice"); writeString("diesel")
            writeFloat(50f); writeFloat(6.5f); writeFloat(6.8f); writeFloat(7.2f)
            writeDouble(321.125)
            writeFloat(90f); writeFloat(95f); writeFloat(80f)
            writeString("KM8TESTTEST123456")
        }
        assertEquals(gasCar.copy(vehicleProfileId = "ioniq5_awd_77kwh"), packet)
    }

    /** Android answers reads past a parcel's end with null and zeros; Robolectric throws, so they are written out here. */
    @Test
    fun `a version 3 packet reads as an EV instead of throwing`() {
        val old = read {
            writeVersions1To3(packetVersion = 3)
            writeString(null); writeString(null)
            repeat(4) { writeFloat(0f) }
            writeDouble(0.0)
            repeat(3) { writeFloat(0f) }
            writeString(null)
        }
        assertNull(old.vin)
        assertEquals("ioniq5_awd_77kwh", old.vehicleProfileId)
        assertEquals(7f, old.requestedChargePowerKw)
        assertNull(old.powertrain)
        assertNull(old.fuelType)
        assertEquals(EvTelemetryPacket.POWERTRAIN_EV, old.powertrainOrDefault)
        assertEquals(EvTelemetryPacket.FUEL_GASOLINE, old.fuelTypeOrDefault)
    }
}
