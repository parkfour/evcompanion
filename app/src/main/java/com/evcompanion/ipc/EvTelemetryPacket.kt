package com.evcompanion.ipc

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/**
 * IPC contract streamed by [EvTelemetryBroadcastService]. Subscriber apps mirror this file and the
 * three .aidl files byte-for-byte, same package. Never reorder or remove fields - only append.
 *
 * Any value the car hasn't reported (PID not in the preset, adapter not connected yet) is NaN.
 */
@Parcelize
data class EvTelemetryPacket(
    /** Epoch ms of the newest reading in this packet. */
    val timestampMs: Long = 0L,
    /** Active preset id, e.g. "ioniq5_awd_77kwh". */
    val vehicleProfileId: String = "",
    /** True only while the adapter is connected and readings are fresh. */
    val obdConnected: Boolean = false,
    val socPercent: Float = Float.NaN,
    /** Smoothed instantaneous efficiency; NaN while stopped or regenerating. */
    val currentEfficiencyWhPerKm: Float = Float.NaN,
    val tripEfficiencyWhPerKm: Float = Float.NaN,
    val packMinTempCelsius: Float = Float.NaN,
    /** Parked with sustained inflow to the pack, debounced over the profile's holdSeconds. */
    val isCharging: Boolean = false,
    /** HV pack power; positive = into the pack (charge/regen), negative = discharge. */
    val inputPowerKw: Float = Float.NaN,
    /** BMS lifetime discharge counter (monotonic) - diff two packets for a segment's energy. */
    val cumulativeDischargedKwh: Double = Double.NaN,
    /** BMS lifetime charge counter (monotonic, includes regen) - diff two packets for a segment. */
    val cumulativeRegenKwh: Double = Double.NaN,
    /** Outside air temperature from the car's own sensor. */
    val ambientTempCelsius: Float = Float.NaN,
    /** Cabin temperature - with [cabinHumidityPercent], hints at upcoming heating/cooling load. */
    val cabinTempCelsius: Float = Float.NaN,
    /** Cabin relative humidity (0-100); high values mean A/C dehumidifying even in mild weather. */
    val cabinHumidityPercent: Float = Float.NaN,

    // ---- Version 2 (EV Companion 0.18). Everything below is appended - never reorder. ----

    /**
     * [CURRENT_VERSION] when sent by EV Companion 0.18+. An older EV Companion doesn't write the
     * fields below, and Android then reads them as 0 (not NaN, not their defaults) - so treat
     * every field below as missing unless this is >= 2.
     */
    val packetVersion: Int = CURRENT_VERSION,
    /** From the car's speed PID, converted to km/h (more reliable than GPS in tunnels/cities). */
    val vehicleSpeedKph: Float = Float.NaN,
    /** Car odometer converted to km - diff two packets for distance driven, independent of GPS. */
    val odometerKm: Double = Double.NaN,
    /** Hottest HV module - high values mean the car will throttle DC charging. */
    val packMaxTempCelsius: Float = Float.NaN,
    val packVoltage: Float = Float.NaN,
    /** Battery state of health (0-100) - scales the usable capacity. */
    val stateOfHealthPercent: Float = Float.NaN,
    /** Energy left in the pack as the BMS reports it. */
    val remainingEnergyKwh: Float = Float.NaN,
    /**
     * The BMS limit on power into the pack right now: the ceiling of the charge curve at this
     * SOC/temperature while DC charging (also caps regen while driving).
     */
    val maxChargePowerKw: Float = Float.NaN,
    /** [CHARGE_PORT_UNKNOWN], [CHARGE_PORT_NONE], [CHARGE_PORT_AC] or [CHARGE_PORT_DC] - which plug is in. */
    val chargePort: Int = CHARGE_PORT_UNKNOWN,
    /** Resistive (PTC) cabin heater draw - the biggest HVAC load in winter. Few presets have it. */
    val cabinHeaterPowerKw: Float = Float.NaN,
    /**
     * Bluetooth sensors the user added in EV Companion, by value name (e.g. "Ruuvi Pressure",
     * "BM6 Voltage"; a future anemometer's wind speed would arrive here too). Units in [sensorUnits].
     */
    val sensorValues: Map<String, Float> = emptyMap(),
    val sensorUnits: Map<String, String> = emptyMap(),

    // ---- Version 3 (EV Companion 0.99). Appended - treat as missing unless packetVersion >= 3. ----

    /** Current the BMS is asking the charger for right now, A. NaN when the preset doesn't read it. */
    val requestedChargeCurrentA: Float = Float.NaN,
    /**
     * [requestedChargeCurrentA] x pack voltage, kW - what the car asks for, vs [inputPowerKw] it gets.
     * Rises through a session at constant current because the pack voltage climbs with SOC.
     */
    val requestedChargePowerKw: Float = Float.NaN,

    // ---- Version 4 (Car Companion after 1.0.0 (83)). Appended - treat as missing unless packetVersion >= 4. ----

    /**
     * [POWERTRAIN_EV] or [POWERTRAIN_ICE]; read it through [powertrainOrDefault]. Nullable because
     * a parcel from an older sender ends before this field and reads as null, which a non-null
     * String would answer with an exception for every packet.
     */
    val powertrain: String? = POWERTRAIN_EV,
    /** [FUEL_GASOLINE] or [FUEL_DIESEL], meaningful for ICE only; read it through [fuelTypeOrDefault]. */
    val fuelType: String? = FUEL_GASOLINE,
    /** Tank level, 0-100. */
    val fuelLevelPercent: Float = Float.NaN,
    /** Fuel burn as the car reports it, else worked out from its air flow. */
    val fuelRateLitersPerHour: Float = Float.NaN,
    /** Smoothed instantaneous consumption; NaN while (almost) stopped, 0 while coasting on fuel cut-off. */
    val currentFuelEconomyLPer100Km: Float = Float.NaN,
    val tripFuelEconomyLPer100Km: Float = Float.NaN,
    /**
     * Fuel burned while Car Companion was reading this car (idling included) - diff two packets for
     * a segment's fuel. Only ever grows, across trips and app restarts; NaN until any is measured.
     */
    val cumulativeFuelUsedLiters: Double = Double.NaN,
    val coolantTempCelsius: Float = Float.NaN,
    val oilTempCelsius: Float = Float.NaN,
    val transTempCelsius: Float = Float.NaN,

    // ---- Version 5 (Car Companion after 1.0.0 (87)). Appended - treat as missing unless packetVersion >= 5. ----

    /**
     * The connected car's identification number: which car this is, whatever either app calls it.
     * Blank when the car doesn't report one; null while it hasn't been asked yet (the first seconds
     * of a connection) or no car is connected. Don't log it.
     */
    val vin: String? = null,
) : Parcelable {

    /** [powertrain], or [POWERTRAIN_EV] from a sender that doesn't know the field. */
    val powertrainOrDefault: String get() = powertrain?.takeIf { packetVersion >= 4 } ?: POWERTRAIN_EV

    /** [fuelType], or [FUEL_GASOLINE] from a sender that doesn't know the field. */
    val fuelTypeOrDefault: String get() = fuelType?.takeIf { packetVersion >= 4 } ?: FUEL_GASOLINE

    companion object {
        const val CURRENT_VERSION = 5
        const val POWERTRAIN_EV = "ev"
        const val POWERTRAIN_ICE = "ice"
        const val FUEL_GASOLINE = "gasoline"
        const val FUEL_DIESEL = "diesel"
        const val CHARGE_PORT_UNKNOWN = -1
        const val CHARGE_PORT_NONE = 0
        const val CHARGE_PORT_AC = 1
        const val CHARGE_PORT_DC = 2
    }
}
