package com.evcompanion.ipc

import com.evcompanion.core.polling.DecodedValue
import com.evcompanion.core.preset.PidCategory
import com.evcompanion.core.vehicle.VehicleProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EvTelemetryPacketTest {

    private val now = 1_000_000L
    private fun dv(name: String, value: Double, unit: String = "", age: Long = 500) =
        name to DecodedValue(name, name, PidCategory.CALCULATED, value, unit, now - age)

    private val rows = listOf(
        "000_State of Charge BMS", "000_State of Charge Display", "000_Battery Min Temperature",
        "000_Battery Current", "000_Battery Power", "000_Cumulative Energy Charged", "000_Cumulative Energy Discharged",
        "001_Outdoor Temperature", "001_Indoor Temperature", "001_Indoor Relative Humidity",
    )
    private val values = mapOf(
        dv("000_State of Charge BMS", 55.0), dv("000_State of Charge Display", 60.5),
        dv("000_Battery Min Temperature", 12.0), dv("000_Battery Power", 20.0, "kW"),
        dv("000_Cumulative Energy Discharged", 1234.5), dv("000_Cumulative Energy Charged", 1300.1),
        dv("001_Outdoor Temperature", -3.5), dv("001_Indoor Temperature", 21.0), dv("001_Indoor Relative Humidity", 64.0),
        dv("Trip Efficiency", 4.0, "mi/kWh"), dv("Instant Efficiency", -1.0, "REGEN"),
    )

    private fun build(connected: Boolean = true, v: Map<String, DecodedValue> = values) =
        EvTelemetryBroadcastService.buildTelemetryPacket(v, rows, "ioniq5_awd_77kwh", VehicleProfile(), connected, false, now)

    @Test
    fun `maps roles, converts units and signs`() {
        val p = build()
        assertTrue(p.obdConnected)
        assertEquals("ioniq5_awd_77kwh", p.vehicleProfileId)
        assertEquals(60.5f, p.socPercent) // SOC Display preferred over BMS
        assertEquals(12f, p.packMinTempCelsius)
        assertEquals(-20f, p.inputPowerKw) // discharging = negative
        assertEquals(1234.5, p.cumulativeDischargedKwh, 0.0)
        assertEquals(1300.1, p.cumulativeRegenKwh, 0.0)
        assertEquals(155.34f, p.tripEfficiencyWhPerKm, 0.01f) // 4 mi/kWh
        assertTrue(p.currentEfficiencyWhPerKm.isNaN()) // regen marker
        assertEquals(-3.5f, p.ambientTempCelsius)
        assertEquals(21f, p.cabinTempCelsius)
        assertEquals(64f, p.cabinHumidityPercent)
        assertEquals(now - 500, p.timestampMs)
    }

    @Test
    fun `stale or disconnected data is not obdConnected`() {
        assertFalse(build(connected = false).obdConnected)
        assertFalse(build(v = mapOf(dv("000_State of Charge Display", 60.0, age = 20_000))).obdConnected)
        assertTrue(build(v = emptyMap()).socPercent.isNaN())
    }

    @Test
    fun `populates telemetry packet correctly for Ford Mustang Mach-E`() {
        val fordRows = listOf(
            "000_State of Charge Display", "000_Battery Min Temperature", "000_Battery Current",
            "004_CALC Battery Power", "000_Outdoor Temperature", "000_Vehicle Speed",
        )
        val fordValues = mapOf(
            dv("000_State of Charge Display", 72.0),
            dv("000_Battery Min Temperature", 18.0),
            dv("000_Battery Current", 50.0),
            dv("004_CALC Battery Power", 19.5, "kW"),
            dv("000_Outdoor Temperature", 22.0),
            dv("Trip Efficiency", 3.2, "mi/kWh"),
        )
        val p = EvTelemetryBroadcastService.buildTelemetryPacket(
            values = fordValues,
            rowNames = fordRows,
            presetId = "ford_mustang_mache",
            profile = VehicleProfile(
                roles = VehicleProfile.Roles(
                    soc = listOf("State of Charge Display", "SOC"),
                    packPower = listOf("Battery Power", "004_CALC Battery Power"),
                    packMinTemp = listOf("Battery Min Temperature"),
                    ambientTemp = listOf("Outdoor Temperature"),
                )
            ),
            adapterConnected = true,
            isCharging = false,
            nowMillis = now,
        )
        assertEquals("ford_mustang_mache", p.vehicleProfileId)
        assertEquals(72.0f, p.socPercent)
        assertEquals(18.0f, p.packMinTempCelsius)
        assertEquals(-19.5f, p.inputPowerKw)
        assertEquals(22.0f, p.ambientTempCelsius)
        assertTrue(p.obdConnected)
    }

    @Test
    fun `populates telemetry packet correctly for VW ID4`() {
        val vwRows = listOf(
            "000_State of Charge Display", "000_Battery Min Temperature",
            "004_CALC Battery Power", "000_Vehicle Speed",
        )
        val vwValues = mapOf(
            dv("000_State of Charge Display", 84.0),
            dv("000_Battery Min Temperature", 25.0),
            dv("004_CALC Battery Power", -45.0, "kW"),
            dv("Trip Efficiency", 3.5, "mi/kWh"),
        )
        val p = EvTelemetryBroadcastService.buildTelemetryPacket(
            values = vwValues,
            rowNames = vwRows,
            presetId = "vw_id4_82kwh",
            profile = VehicleProfile(),
            adapterConnected = true,
            isCharging = true,
            nowMillis = now,
        )
        assertEquals("vw_id4_82kwh", p.vehicleProfileId)
        assertEquals(84.0f, p.socPercent)
        assertEquals(25.0f, p.packMinTempCelsius)
        assertTrue(p.isCharging)
    }
}
