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
) : Parcelable
