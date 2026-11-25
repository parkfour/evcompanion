package com.evcompanion.core.sensors

import com.evcompanion.core.preset.PidCategory

/**
 * RuuviTag, data format 5 (RAWv2) in manufacturer data 0x0499 - docs.ruuvi.com. Gives air
 * pressure (for air density), temperature, humidity and a 3-axis accelerometer. Fields holding
 * their "not available" marker are left out.
 */
object RuuviDriver : SensorDriver {
    override val id = "ruuvi"
    override val displayName = "RuuviTag"
    override val label = "Ruuvi"
    override val gatt: GattSpec? = null

    private const val COMPANY_ID = 0x0499
    private const val FORMAT_5 = 5

    private fun data(advert: Advertisement) =
        advert.manufacturerData(COMPANY_ID)?.takeIf { it.size >= 15 && it.u8(0) == FORMAT_5 }

    override fun recognizes(advert: Advertisement) = data(advert) != null

    override fun decode(packet: ByteArray): List<SensorReading>? {
        val d = data(Advertisement(null, "", 0, packet)) ?: return null
        return buildList {
            if (d.u16be(1) != 0x8000) add(SensorReading("Temperature", "TEMP", d.s16be(1) * 0.005, "°C"))
            if (d.u16be(3) != 0xFFFF) add(SensorReading("Humidity", "RH", d.u16be(3) * 0.0025, "%"))
            if (d.u16be(5) != 0xFFFF) add(SensorReading("Pressure", "hPa", (d.u16be(5) + 50_000) / 100.0, "hPa"))
            listOf("X" to 7, "Y" to 9, "Z" to 11).forEach { (axis, at) ->
                if (d.u16be(at) != 0x8000) add(SensorReading("Accel $axis", "G$axis", d.s16be(at) / 1000.0, "g", PidCategory.CHASSIS))
            }
            val batteryMv = d.u16be(13) shr 5
            if (batteryMv != 0x7FF) add(SensorReading("Battery", "BATT", (batteryMv + 1600) / 1000.0, "V", PidCategory.BATTERY))
        }
    }
}

/**
 * BTHome v2 (bthome.io/format): an open, self-describing advertisement format used by Shelly BLU
 * devices, Xiaomi thermometers on custom firmware and many DIY boards. Service data 0xFCD2, then
 * a device-info byte, then (object id, little-endian value) pairs. Encrypted devices aren't
 * supported. Parsing stops at the first unknown id, as the spec requires - the length of an
 * unknown object can't be known.
 */
object BtHomeDriver : SensorDriver {
    override val id = "bthome"
    override val displayName = "BTHome sensor"
    override val label = "BTHome"
    override val gatt: GattSpec? = null

    private const val SERVICE_UUID = 0xFCD2

    /** [name] null = known length but not a reading (packet id, device type, firmware...). */
    private class Obj(val name: String?, val short: String, val bytes: Int, val signed: Boolean, val factor: Double, val unit: String)

    private fun u(name: String, short: String, bytes: Int, factor: Double, unit: String) = Obj(name, short, bytes, false, factor, unit)
    private fun s(name: String, short: String, bytes: Int, factor: Double, unit: String) = Obj(name, short, bytes, true, factor, unit)
    private fun skip(bytes: Int) = Obj(null, "", bytes, false, 1.0, "")

    private val BINARY = listOf(
        "Generic", "Power On", "Opening", null, null, null, "Battery Low", "Battery Charging", "Carbon Monoxide",
        "Cold", "Connectivity", "Door", "Garage Door", "Gas", "Heat", "Light", "Lock", "Moisture Wet",
        "Motion", "Moving", "Occupancy", "Plug", "Presence", "Problem", "Running", "Safety", "Smoke",
        "Sound", "Tamper", "Vibration", "Window",
    ) // ids 0x0F..0x2D; 0x12-0x14 are numeric (below)

    private val OBJECTS: Map<Int, Obj> = buildMap {
        BINARY.forEachIndexed { i, name -> if (name != null) put(0x0F + i, u(name, name.uppercase().take(6), 1, 1.0, "")) }
        put(0x00, skip(1)) // packet id
        put(0x01, u("Battery", "BATT", 1, 1.0, "%"))
        put(0x02, s("Temperature", "TEMP", 2, 0.01, "°C"))
        put(0x03, u("Humidity", "RH", 2, 0.01, "%"))
        put(0x04, u("Pressure", "hPa", 3, 0.01, "hPa"))
        put(0x05, u("Illuminance", "LUX", 3, 0.01, "lx"))
        put(0x06, u("Mass", "KG", 2, 0.01, "kg"))
        put(0x07, u("Mass", "LB", 2, 0.01, "lb"))
        put(0x08, s("Dew Point", "DEW", 2, 0.01, "°C"))
        put(0x09, u("Count", "CNT", 1, 1.0, ""))
        put(0x0A, u("Energy", "kWh", 3, 0.001, "kWh"))
        put(0x0B, u("Power", "W", 3, 0.01, "W"))
        put(0x0C, u("Voltage", "V", 2, 0.001, "V"))
        put(0x0D, u("PM2.5", "PM2.5", 2, 1.0, "µg/m³"))
        put(0x0E, u("PM10", "PM10", 2, 1.0, "µg/m³"))
        put(0x12, u("CO2", "CO2", 2, 1.0, "ppm"))
        put(0x13, u("TVOC", "TVOC", 2, 1.0, "µg/m³"))
        put(0x14, u("Moisture", "MOIST", 2, 0.01, "%"))
        put(0x2E, u("Humidity", "RH", 1, 1.0, "%"))
        put(0x2F, u("Moisture", "MOIST", 1, 1.0, "%"))
        put(0x3A, u("Button", "BTN", 1, 1.0, ""))
        put(0x3C, skip(2)) // dimmer event
        put(0x3D, u("Count", "CNT", 2, 1.0, ""))
        put(0x3E, u("Count", "CNT", 4, 1.0, ""))
        put(0x3F, s("Rotation", "ROT", 2, 0.1, "°"))
        put(0x40, u("Distance", "MM", 2, 1.0, "mm"))
        put(0x41, u("Distance", "M", 2, 0.1, "m"))
        put(0x42, u("Duration", "S", 3, 0.001, "s"))
        put(0x43, u("Current", "A", 2, 0.001, "A"))
        put(0x44, u("Speed", "M/S", 2, 0.01, "m/s"))
        put(0x45, s("Temperature", "TEMP", 2, 0.1, "°C"))
        put(0x46, u("UV Index", "UV", 1, 0.1, ""))
        put(0x47, u("Volume", "L", 2, 0.1, "L"))
        put(0x48, u("Volume", "ML", 2, 1.0, "mL"))
        put(0x49, u("Flow Rate", "FLOW", 2, 0.001, "m³/h"))
        put(0x4A, u("Voltage", "V", 2, 0.1, "V"))
        put(0x4B, u("Gas", "GAS", 3, 0.001, "m³"))
        put(0x4C, u("Gas", "GAS", 4, 0.001, "m³"))
        put(0x4D, u("Energy", "kWh", 4, 0.001, "kWh"))
        put(0x4E, u("Volume", "L", 4, 0.001, "L"))
        put(0x4F, u("Water", "L", 4, 0.001, "L"))
        put(0x50, skip(4)) // timestamp
        put(0x51, u("Acceleration", "ACC", 2, 0.001, "m/s²"))
        put(0x52, u("Gyroscope", "GYRO", 2, 0.001, "°/s"))
        put(0x55, u("Volume Storage", "L", 4, 0.001, "L"))
        put(0x56, u("Conductivity", "COND", 2, 1.0, "µS/cm"))
        put(0x57, s("Temperature", "TEMP", 1, 1.0, "°C"))
        put(0x58, s("Temperature", "TEMP", 1, 0.35, "°C"))
        put(0x59, s("Count", "CNT", 1, 1.0, ""))
        put(0x5A, s("Count", "CNT", 2, 1.0, ""))
        put(0x5B, s("Count", "CNT", 4, 1.0, ""))
        put(0x5C, s("Power", "W", 4, 0.01, "W"))
        put(0x5D, s("Current", "A", 2, 0.001, "A"))
        put(0x5E, u("Direction", "DIR", 2, 0.01, "°"))
        put(0x5F, u("Precipitation", "MM", 2, 0.1, "mm"))
        put(0x60, u("Channel", "CH", 1, 1.0, ""))
        put(0x61, u("Rotational Speed", "RPM", 2, 1.0, "rpm"))
        put(0x62, s("Speed", "M/S", 4, 0.000001, "m/s"))
        put(0x63, s("Acceleration", "ACC", 4, 0.000001, "m/s²"))
        put(0x64, u("Light Level", "LIGHT", 1, 1.0, ""))
        put(0xF0, skip(2)) // device type
        put(0xF1, skip(4)) // firmware version
        put(0xF2, skip(3)) // firmware version
    }

    override fun recognizes(advert: Advertisement) = advert.serviceData16(SERVICE_UUID) != null

    override fun decode(packet: ByteArray): List<SensorReading>? {
        val d = Advertisement(null, "", 0, packet).serviceData16(SERVICE_UUID) ?: return null
        if (d.isEmpty()) return null
        val info = d.u8(0)
        if (info and 0x01 != 0 || info shr 5 != 2) return null // encrypted, or not v2
        val seen = mutableMapOf<String, Int>()
        val readings = mutableListOf<SensorReading>()
        var i = 1
        while (i < d.size) {
            val obj = OBJECTS[d.u8(i)] ?: break
            if (i + 1 + obj.bytes > d.size) break
            var raw = 0L
            for (b in obj.bytes - 1 downTo 0) raw = (raw shl 8) or d.u8(i + 1 + b).toLong()
            if (obj.signed) raw = (raw shl (64 - 8 * obj.bytes)) shr (64 - 8 * obj.bytes)
            if (obj.name != null) {
                // The spec allows repeats (e.g. two temperature probes): second becomes "Temperature 2".
                val n = (seen[obj.name] ?: 0) + 1
                seen[obj.name] = n
                val quantity = if (n == 1) obj.name else "${obj.name} $n"
                readings += SensorReading(quantity, if (n == 1) obj.short else "${obj.short}$n", raw * obj.factor, obj.unit)
            }
            i += 1 + obj.bytes
        }
        return readings
    }
}
