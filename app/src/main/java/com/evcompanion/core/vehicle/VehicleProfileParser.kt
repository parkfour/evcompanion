package com.evcompanion.core.vehicle

import org.json.JSONArray
import org.json.JSONObject

/**
 * Parses a vehicle profile JSON (see `assets/vehicles/ioniq5_awd_77kwh.json`). Lenient like the
 * other config parsers: a missing or malformed field keeps its generic default and is reported in
 * [ParseResult.warnings]; only unparseable JSON fails outright.
 */
object VehicleProfileParser {

    data class ParseResult(val profile: VehicleProfile?, val warnings: List<String>)

    fun parse(jsonText: String): ParseResult {
        val warnings = mutableListOf<String>()
        val root = try {
            JSONObject(jsonText)
        } catch (e: Exception) {
            return ParseResult(null, listOf("Invalid JSON: ${e.message}"))
        }
        val defaults = VehicleProfile()
        val profile = VehicleProfile(
            name = root.optString("name", defaults.name),
            powertrain = parseEnum(root, "powertrain", defaults.powertrain, warnings),
            fuelType = parseEnum(root, "fuelType", defaults.fuelType, warnings),
            hybrid = root.optBoolean("hybrid", defaults.hybrid),
            lowFuelThresholdPct = parsePercent(root, "lowFuelThresholdPct", defaults.lowFuelThresholdPct, warnings),
            roles = root.optJSONObject("roles")?.let { parseRoles(it, defaults.roles) } ?: defaults.roles,
            packCurrentPositiveIsDischarge = root.optBoolean("packCurrentPositiveIsDischarge", defaults.packCurrentPositiveIsDischarge),
            charging = root.optJSONObject("charging")?.let { c ->
                VehicleProfile.ChargingDetection(
                    minChargeCurrentAmps = c.optDouble("minChargeCurrentAmps", defaults.charging.minChargeCurrentAmps),
                    maxMotorRpm = c.optDouble("maxMotorRpm", defaults.charging.maxMotorRpm),
                    holdSeconds = c.optInt("holdSeconds", defaults.charging.holdSeconds),
                )
            } ?: defaults.charging,
            ecus = root.optJSONArray("ecus")?.let { parseEcus(it, warnings) } ?: emptyList(),
            chargerLimits = root.optJSONObject("chargerLimits")?.let { parseChargerLimits(it, warnings) } ?: defaults.chargerLimits,
        )
        return ParseResult(profile, warnings)
    }

    /** Reads [key] as one of [T]'s names, in any case. */
    private inline fun <reified T : Enum<T>> parseEnum(obj: JSONObject, key: String, default: T, warnings: MutableList<String>): T {
        if (!obj.has(key)) return default
        val text = obj.optString(key)
        return enumValues<T>().firstOrNull { it.name.equals(text, ignoreCase = true) } ?: default.also {
            warnings += "$key: \"$text\" is not one of ${enumValues<T>().joinToString { v -> v.name.lowercase() }}, using ${default.name.lowercase()}"
        }
    }

    private fun parsePercent(obj: JSONObject, key: String, default: Double, warnings: MutableList<String>): Double {
        if (!obj.has(key)) return default
        return obj.optDouble(key).takeIf { it in 0.0..100.0 } ?: default.also {
            warnings += "$key: must be a number from 0 to 100, using $default"
        }
    }

    private fun parseChargerLimits(obj: JSONObject, warnings: MutableList<String>): VehicleProfile.ChargerLimits {
        fun optKw(o: JSONObject, key: String): Double? = if (o.has(key)) o.optDouble(key).takeIf { !it.isNaN() && it > 0 } else null
        val rules = obj.optJSONArray("networks")?.let { a ->
            (0 until a.length()).mapNotNull { i ->
                val r = a.optJSONObject(i)
                val match = r?.optString("match")?.takeIf { it.isNotBlank() }
                if (r == null || match == null) {
                    warnings += "chargerLimits.networks[$i]: missing \"match\", skipped"
                    return@mapNotNull null
                }
                VehicleProfile.NetworkRule(match, optKw(r, "maxKw"), r.optBoolean("exclude", false))
            }
        } ?: emptyList()
        return VehicleProfile.ChargerLimits(optKw(obj, "maxDcKw"), optKw(obj, "maxAcKw"), rules)
    }

    private fun parseRoles(obj: JSONObject, d: VehicleProfile.Roles): VehicleProfile.Roles {
        fun names(key: String, default: List<String>): List<String> =
            obj.optJSONArray(key)?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: default
        return VehicleProfile.Roles(
            speed = names("speed", d.speed),
            odometer = names("odometer", d.odometer),
            packPower = names("packPower", d.packPower),
            packCurrent = names("packCurrent", d.packCurrent),
            energyDischarged = names("energyDischarged", d.energyDischarged),
            energyCharged = names("energyCharged", d.energyCharged),
            soc = names("soc", d.soc),
            packMinTemp = names("packMinTemp", d.packMinTemp),
            ambientTemp = names("ambientTemp", d.ambientTemp),
            cabinTemp = names("cabinTemp", d.cabinTemp),
            cabinHumidity = names("cabinHumidity", d.cabinHumidity),
            motorSpeeds = names("motorSpeeds", d.motorSpeeds),
            packMaxTemp = names("packMaxTemp", d.packMaxTemp),
            packVoltage = names("packVoltage", d.packVoltage),
            stateOfHealth = names("stateOfHealth", d.stateOfHealth),
            remainingEnergy = names("remainingEnergy", d.remainingEnergy),
            maxChargePower = names("maxChargePower", d.maxChargePower),
            acChargePort = names("acChargePort", d.acChargePort),
            dcChargePort = names("dcChargePort", d.dcChargePort),
            cabinHeaterPower = names("cabinHeaterPower", d.cabinHeaterPower),
            requestedChargeCurrent = names("requestedChargeCurrent", d.requestedChargeCurrent),
            requestedChargePower = names("requestedChargePower", d.requestedChargePower),
            rpm = names("rpm", d.rpm),
            fuelLevel = names("fuelLevel", d.fuelLevel),
            maf = names("maf", d.maf),
            fuelRate = names("fuelRate", d.fuelRate),
            lambda = names("lambda", d.lambda),
            coolantTemp = names("coolantTemp", d.coolantTemp),
            oilTemp = names("oilTemp", d.oilTemp),
            transTemp = names("transTemp", d.transTemp),
            intakeTemp = names("intakeTemp", d.intakeTemp),
            boostOrMap = names("boostOrMap", d.boostOrMap),
            barometricPressure = names("barometricPressure", d.barometricPressure),
            batteryVoltage = names("batteryVoltage", d.batteryVoltage),
        )
    }

    private fun parseEcus(array: JSONArray, warnings: MutableList<String>): List<VehicleProfile.Ecu> =
        (0 until array.length()).mapNotNull { i ->
            val o = array.optJSONObject(i)
            val header = o?.optString("header")?.takeIf { it.isNotBlank() }
            if (o == null || header == null) {
                warnings += "ecus[$i]: missing \"header\", skipped"
                return@mapNotNull null
            }
            VehicleProfile.Ecu(
                header = header.uppercase(),
                name = o.optString("name").takeIf { it.isNotBlank() },
                minIntervalMs = if (o.has("minIntervalMs")) o.optLong("minIntervalMs") else null,
                pidIntervalsMs = o.optJSONObject("pidIntervalsMs")?.let { p ->
                    p.keys().asSequence().associate { it.removePrefix("0x").uppercase() to p.optLong(it) }
                } ?: emptyMap(),
                receiveFilter = o.optString("receiveFilter").takeIf { it.isNotBlank() },
                flowControl = o.optBoolean("flowControl", false),
                diagnosticSession = o.optString("diagnosticSession").takeIf { it.isNotBlank() }?.uppercase(),
            )
        }
}
