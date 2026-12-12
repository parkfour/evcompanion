package com.evcompanion

import android.content.Context
import androidx.car.app.connection.CarConnection
import com.evcompanion.core.bluetooth.BluetoothDeviceRepository
import com.evcompanion.core.bluetooth.LastObdDeviceRepository
import com.evcompanion.core.debug.DebugFileLogger
import com.evcompanion.core.dashboard.DashboardConfigRepository
import com.evcompanion.core.location.VehicleLocationProvider
import com.evcompanion.core.obd.ObdConnectionState
import com.evcompanion.core.obd.ObdTransportFactory
import com.evcompanion.core.poi.EvChargerRepository
import com.evcompanion.core.polling.ObdPollingService
import com.evcompanion.core.polling.PollingEngine
import com.evcompanion.core.preset.Preset
import com.evcompanion.core.preset.PresetRepository
import com.evcompanion.core.sensors.SensorHub
import com.evcompanion.core.sensors.SensorRepository
import com.evcompanion.core.settings.DashboardLayoutConfig
import com.evcompanion.core.vehicle.VehicleProfileRepository
import com.evcompanion.ipc.ChargeHoldStore
import com.evcompanion.ipc.EvTelemetryBroadcastService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Small hand-rolled DI container - no framework needed for a project this size. */
class AppContainer(private val context: Context) {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val presetRepository = PresetRepository(context)
    val bluetoothDeviceRepository = BluetoothDeviceRepository(context)
    val lastObdDeviceRepository = LastObdDeviceRepository(context)
    val dashboardLayoutConfig = DashboardLayoutConfig(context)
    val dashboardConfigRepository = DashboardConfigRepository(context)
    val vehicleProfileRepository = VehicleProfileRepository(context)
    val vehicleLocationProvider = VehicleLocationProvider(context)
    val evChargerRepository = EvChargerRepository(context, vehicleLocationProvider, appScope)
    val pollingEngine: PollingEngine = PollingEngine(
        // The lambda defers the sensorHub lookup to replay time - it's declared after the engine.
        transportFactory = ObdTransportFactory(context, vehicleLocationProvider, replaySensorSink = { sensorHub }),
        scope = appScope,
        lastDeviceRepository = lastObdDeviceRepository,
    )
    val sensorRepository = SensorRepository(context)
    val sensorHub: SensorHub = SensorHub(context, sensorRepository, pollingEngine::setExternalValues, appScope)
    val routePlannerRepository: com.evcompanion.core.route.RoutePlannerRepository =
        com.evcompanion.core.route.RoutePlannerRepository(context, pollingEngine, appScope)
    internal val chargeHoldStore = ChargeHoldStore(context)

    init {
        // Loaded here (not lazily from a ViewModel, unlike presetRepository) since the car-side
        // DashboardScreen depends on it directly and may be the very first screen shown - it
        // can't rely on the phone UI having opened first.
        appScope.launch { dashboardConfigRepository.reload() }

        // Single source of truth: whichever Preset object matches the repository's active id,
        // merged with the active dashboard config's own customPids (see DashboardConfigRepository's
        // override doc), always drives the polling engine - so any UI (phone or car)
        // only ever needs to call presetRepository.setActivePreset(id) or import a dashboard
        // config; neither has to remember to push the resolved Preset into the polling engine
        // itself.
        appScope.launch {
            combine(
                presetRepository.presets,
                presetRepository.activePresetId,
                dashboardConfigRepository.activeConfig,
            ) { presets, id, dashboardConfig ->
                val base = presets.firstOrNull { it.id == id } ?: return@combine null
                val customRows = dashboardConfig?.customPids.orEmpty().map { it.toPidRow() }
                if (customRows.isEmpty()) base else Preset(base.id, base.displayName, base.rows + customRows)
            }.filterNotNull().collect { pollingEngine.setActivePreset(it) }
        }

        // The vehicle profile follows the active preset - see VehicleProfileRepository.
        appScope.launch {
            presetRepository.activePresetId.collect { id ->
                pollingEngine.setVehicleProfile(vehicleProfileRepository.load(id))
            }
        }

        // Android Auto connecting = we're in the car, whether or not our app gets opened there.
        // (Not simply on process start: Bluetooth wake-ups start the process too - see
        // CarBluetoothReceiver.) Runs on the main thread, as observeForever needs.
        CarConnection(context).type.observeForever { type ->
            val inCar = type != CarConnection.CONNECTION_TYPE_NOT_CONNECTED
            if (inCar != pollingEngine.carConnected) DebugFileLogger.i("CarConnection", "Android Auto connected=$inCar")
            pollingEngine.carConnected = inCar
            if (inCar && !pollingEngine.isConnecting) reconnectLastDeviceIfPermitted()
        }

        // Keep the held charge current even with no telemetry subscriber: a drive taken with the
        // planner closed must not leave it the last SoC from whenever the planner was last open.
        appScope.launch {
            while (true) {
                chargeHoldStore.apply(EvTelemetryBroadcastService.livePacket(pollingEngine, isCharging = false))
                delay(EvTelemetryBroadcastService.BROADCAST_INTERVAL_MS)
            }
        }
    }

    /**
     * Reconnects to whatever adapter last actually worked, so the driver doesn't have to re-pick
     * it every drive. Not if they disconnected it themselves. [waitForCar]: only a guess that
     * we're in the car - see [ObdPollingService.start].
     */
    fun reconnectLastDeviceIfPermitted(waitForCar: Boolean = false): Job? {
        if (!ObdPollingService.hasBluetoothPermission(context)) return null
        // Error = the last attempt gave up (adapter asleep after the previous drive): try again.
        val state = pollingEngine.connectionState.value
        if (state !is ObdConnectionState.Disconnected && state !is ObdConnectionState.Error) return null
        return appScope.launch {
            lastObdDeviceRepository.autoConnectAddress.first()?.let { address ->
                ObdPollingService.start(context, address, waitForCar)
                // Started in the background, no screen has loaded these - and without a preset
                // there is nothing to ask the car for.
                if (presetRepository.presets.value.isEmpty()) presetRepository.reload()
            }
        }
    }
}
