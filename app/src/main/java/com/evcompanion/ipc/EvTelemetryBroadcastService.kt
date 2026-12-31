package com.evcompanion.ipc

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.RemoteCallbackList
import android.os.RemoteException
import com.evcompanion.App
import com.evcompanion.car.screens.dashboard.ChargingDetector
import com.evcompanion.core.debug.DebugFileLogger
import com.evcompanion.core.obd.ObdConnectionState
import com.evcompanion.core.polling.DecodedValue
import com.evcompanion.core.vehicle.VehicleProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Streams [EvTelemetryPacket]s to other apps on the device (signature permission only - see the
 * manifest) every [BROADCAST_INTERVAL_MS]. Reads the same [com.evcompanion.core.polling.PollingEngine]
 * the dashboards use; while anyone is subscribed it also keeps the PIDs it needs polled on the
 * medium tier, so the packet fills in even when no dashboard page shows them. With no
 * subscribers nothing runs and nothing extra is polled.
 */
class EvTelemetryBroadcastService : Service() {

    private val engine get() = (application as App).container.pollingEngine
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var streamJob: Job? = null

    private val callbacks = object : RemoteCallbackList<IEvTelemetryCallback>() {
        override fun onCallbackDied(callback: IEvTelemetryCallback) = updateStreaming()
    }

    // Only touched by the stream coroutine, except the @Volatile isCharging read by snapshot().
    @Volatile private var chargingDetector = ChargingDetector()
    private var detectorProfile: VehicleProfile? = null

    private val binder = object : IEvTelemetryService.Stub() {
        override fun registerCallback(callback: IEvTelemetryCallback?) {
            if (callback == null || !callbacks.register(callback)) return
            // Initial state right away, instead of making the subscriber wait for the next tick.
            try {
                callback.onTelemetryUpdated(snapshot())
            } catch (e: RemoteException) {
                DebugFileLogger.w(TAG, "Initial push failed: ${e.message}")
            }
            updateStreaming()
        }

        override fun unregisterCallback(callback: IEvTelemetryCallback?) {
            if (callback == null) return
            callbacks.unregister(callback)
            updateStreaming()
        }

        override fun getLatestTelemetry(): EvTelemetryPacket = snapshot()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        callbacks.kill()
        scope.cancel()
        super.onDestroy()
    }

    @Synchronized
    private fun updateStreaming() {
        val wanted = callbacks.registeredCallbackCount > 0
        if (wanted && streamJob?.isActive != true) {
            streamJob = scope.launch { stream() }
        } else if (!wanted) {
            streamJob?.cancel()
            streamJob = null
        }
    }

    private suspend fun stream() = coroutineScope {
        detectorProfile = null // fresh debounce per streaming session
        launch { keepRolePidsPolled() }
        while (isActive) {
            updateChargingDetector()
            broadcast(snapshot())
            delay(BROADCAST_INTERVAL_MS)
        }
    }

    /** Re-subscribes whenever the preset or profile changes; unsubscribes when cancelled. */
    private suspend fun keepRolePidsPolled() {
        combine(engine.activePresetState, engine.vehicleProfile, ::Pair).collectLatest { (preset, profile) ->
            val rowNames = preset?.rows?.map { it.name }.orEmpty()
            val names = profile.roles.allCandidateLists().mapNotNull { resolveRow(rowNames, it) }.toSet()
            engine.subscribeMediumNames(names)
            try {
                awaitCancellation()
            } finally {
                engine.unsubscribeMediumNames(names)
            }
        }
    }

    private fun updateChargingDetector() {
        val profile = engine.vehicleProfile.value
        if (profile !== detectorProfile) {
            detectorProfile = profile
            chargingDetector = ChargingDetector(
                minChargeCurrentAmps = profile.charging.minChargeCurrentAmps,
                stoppedRpm = profile.charging.maxMotorRpm,
                holdMillis = profile.charging.holdSeconds * 1000L,
            )
        }
        val rowNames = engine.activePresetState.value?.rows?.map { it.name }.orEmpty()
        val values = engine.values.value
        fun read(c: List<String>) = resolveRow(rowNames, c)?.let { values[it]?.value }
        chargingDetector.update(
            read(profile.roles.packCurrent)?.let(profile::chargeCurrent),
            profile.roles.motorSpeeds.map { read(listOf(it)) },
            System.currentTimeMillis(),
        )
    }

    // Persisted so a restarted process (killed overnight) still reports the last known charge.
    private val prefs by lazy { getSharedPreferences("telemetry_charge_hold", MODE_PRIVATE) }
    private var chargeHold: ChargeHold? = null

    @Synchronized
    private fun holdCharge(packet: EvTelemetryPacket): EvTelemetryPacket {
        val before = chargeHold ?: ChargeHold(
            prefs.getString(KEY_PRESET, "").orEmpty(),
            prefs.all.filterKeys { it != KEY_PRESET }.mapNotNull { (k, v) -> (v as? Long)?.let { k to Double.fromBits(it) } }.toMap(),
        )
        val (out, after) = before.apply(packet)
        chargeHold = after
        if (after.values != before.values || after.presetId != before.presetId) {
            prefs.edit().clear().putString(KEY_PRESET, after.presetId)
                .apply { after.values.forEach { (k, v) -> putLong(k, v.toRawBits()) } }.apply()
        }
        return out
    }

    private fun snapshot(): EvTelemetryPacket = holdCharge(liveSnapshot())

    private fun liveSnapshot(): EvTelemetryPacket {
        val preset = engine.activePresetState.value
        return buildTelemetryPacket(
            values = engine.values.value,
            rowNames = preset?.rows?.map { it.name }.orEmpty(),
            presetId = preset?.id.orEmpty(),
            profile = engine.vehicleProfile.value,
            adapterConnected = engine.connectionState.value is ObdConnectionState.Connected,
            isCharging = chargingDetector.isCharging,
            nowMillis = System.currentTimeMillis(),
            sensorValues = engine.sensorValues(),
        )
    }

    private fun broadcast(packet: EvTelemetryPacket) {
        val count = callbacks.beginBroadcast()
        try {
            for (i in 0 until count) {
                try {
                    callbacks.getBroadcastItem(i).onTelemetryUpdated(packet)
                } catch (e: RemoteException) {
                    // Dead subscriber - RemoteCallbackList drops it and calls onCallbackDied.
                    DebugFileLogger.w(TAG, "Push to subscriber $i failed: ${e.message}")
                }
            }
        } finally {
            callbacks.finishBroadcast()
        }
    }

    companion object {
        private const val TAG = "EvTelemetryIpc"
        private const val KEY_PRESET = "presetId"

        /** Push cadence; keep within 2000-5000 ms (0.2-0.5 Hz), the contract subscribers expect. */
        const val BROADCAST_INTERVAL_MS = 3000L

        /** Older readings than this mean the link is up but data isn't flowing. */
        private const val STALE_AFTER_MS = 10_000L

        private const val KM_PER_MILE = 1.609344

        private fun VehicleProfile.Roles.allCandidateLists(): List<List<String>> =
            listOf(speed, odometer, packPower, packCurrent, energyDischarged, energyCharged, soc, packMinTemp,
                ambientTemp, cabinTemp, cabinHumidity, packMaxTemp, packVoltage, stateOfHealth, remainingEnergy,
                maxChargePower, acChargePort, dcChargePort, cabinHeaterPower) +
                motorSpeeds.map { listOf(it) }

        /** Same lookup the engine and dashboard use: exact name first, then substring, per candidate in order. */
        internal fun resolveRow(rowNames: List<String>, candidates: List<String>): String? =
            candidates.firstNotNullOfOrNull { c -> rowNames.firstOrNull { it == c } }
                ?: candidates.firstNotNullOfOrNull { c -> rowNames.firstOrNull { it.contains(c, ignoreCase = true) } }

        /** mi/kWh (what the engine computes) to Wh/km; 0 or negative (stopped / regen marker) is NaN. */
        private fun whPerKm(miPerKwh: Double?): Float =
            if (miPerKwh != null && miPerKwh > 0.0) (1000.0 / (miPerKwh * KM_PER_MILE)).toFloat() else Float.NaN

        internal fun buildTelemetryPacket(
            values: Map<String, DecodedValue>,
            rowNames: List<String>,
            presetId: String,
            profile: VehicleProfile,
            adapterConnected: Boolean,
            isCharging: Boolean,
            nowMillis: Long,
            sensorValues: Map<String, DecodedValue> = emptyMap(),
        ): EvTelemetryPacket {
            fun entry(c: List<String>) = resolveRow(rowNames, c)?.let { values[it] }
            fun read(c: List<String>) = entry(c)?.value
            fun Double?.f() = this?.toFloat() ?: Float.NaN
            val newest = values.values.maxOfOrNull { it.timestampMillis }
            val fresh = adapterConnected && newest != null && nowMillis - newest < STALE_AFTER_MS
            val instant = values["Instant Efficiency"]?.takeIf { it.unit == "mi/kWh" }?.value
            return EvTelemetryPacket(
                timestampMs = newest ?: nowMillis,
                vehicleProfileId = presetId,
                obdConnected = fresh,
                socPercent = read(profile.roles.soc).f(),
                currentEfficiencyWhPerKm = whPerKm(instant),
                tripEfficiencyWhPerKm = whPerKm(values["Trip Efficiency"]?.value),
                packMinTempCelsius = read(profile.roles.packMinTemp).f(),
                isCharging = isCharging,
                inputPowerKw = read(profile.roles.packPower)?.let(profile::chargeCurrent).f(),
                cumulativeDischargedKwh = read(profile.roles.energyDischarged) ?: Double.NaN,
                cumulativeRegenKwh = read(profile.roles.energyCharged) ?: Double.NaN,
                ambientTempCelsius = read(profile.roles.ambientTemp).f(),
                cabinTempCelsius = read(profile.roles.cabinTemp).f(),
                cabinHumidityPercent = read(profile.roles.cabinHumidity).f(),
                vehicleSpeedKph = entry(profile.roles.speed)?.let { toKm(it.value, it.unit) }.f(),
                odometerKm = entry(profile.roles.odometer)?.let { toKm(it.value, it.unit) } ?: Double.NaN,
                packMaxTempCelsius = read(profile.roles.packMaxTemp).f(),
                packVoltage = read(profile.roles.packVoltage).f(),
                stateOfHealthPercent = read(profile.roles.stateOfHealth).f(),
                remainingEnergyKwh = read(profile.roles.remainingEnergy).f(),
                maxChargePowerKw = read(profile.roles.maxChargePower).f(),
                chargePort = chargePort(read(profile.roles.acChargePort), read(profile.roles.dcChargePort)),
                cabinHeaterPowerKw = read(profile.roles.cabinHeaterPower).f(),
                sensorValues = sensorValues.mapValues { it.value.value.toFloat() },
                sensorUnits = sensorValues.mapValues { it.value.unit },
            )
        }

        /** km or km/h from a value in miles/mph (by its unit), else unchanged. */
        private fun toKm(value: Double, unit: String): Double {
            val u = unit.replace("/", "").lowercase()
            return if (u == "mi" || u == "miles" || u == "mph" || u == "mih") value * KM_PER_MILE else value
        }

        private fun chargePort(ac: Double?, dc: Double?): Int = when {
            ac == null && dc == null -> EvTelemetryPacket.CHARGE_PORT_UNKNOWN
            (dc ?: 0.0) > 0.5 -> EvTelemetryPacket.CHARGE_PORT_DC
            (ac ?: 0.0) > 0.5 -> EvTelemetryPacket.CHARGE_PORT_AC
            else -> EvTelemetryPacket.CHARGE_PORT_NONE
        }
    }
}
