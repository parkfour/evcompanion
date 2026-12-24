package com.evcompanion

import android.content.Context
import androidx.car.app.connection.CarConnection
import com.evcompanion.core.adapters.AdapterDataStore
import com.evcompanion.core.adapters.AdapterGarage
import com.evcompanion.core.adapters.AdapterKey
import com.evcompanion.core.adapters.CarSetup
import com.evcompanion.core.adapters.CarSetupSwitch
import com.evcompanion.core.adapters.NewAdapter
import com.evcompanion.core.bluetooth.BluetoothDeviceRepository
import com.evcompanion.core.debug.DebugFileLogger
import com.evcompanion.core.dashboard.DashboardConfigRepository
import com.evcompanion.core.location.VehicleLocationProvider
import com.evcompanion.core.obd.ObdConnectionState
import com.evcompanion.core.obd.ObdTransportFactory
import com.evcompanion.core.poi.EvChargerRepository
import com.evcompanion.core.poi.GasStationRepository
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import com.evcompanion.core.vehicle.VehicleProfile.FuelType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/** Small hand-rolled DI container - no framework needed for a project this size. */
class AppContainer(private val context: Context) {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val presetRepository = PresetRepository(context)
    val bluetoothDeviceRepository = BluetoothDeviceRepository(context)
    val dashboardLayoutConfig = DashboardLayoutConfig(context)
    val dashboardConfigRepository = DashboardConfigRepository(context)
    val vehicleProfileRepository = VehicleProfileRepository(context)
    val vehicleLocationProvider = VehicleLocationProvider(context)

    /** Bumped when a profile or dashboard file changed underneath an unchanged preset id. */
    private val setupVersion = MutableStateFlow(0)
    /** (preset id, [setupVersion]) the polling engine is working from. */
    private val setupInUse = MutableStateFlow<Pair<String, Int>?>(null)

    /** Whether the selected car burns fuel; null until known. Doesn't wait for the presets to load. */
    val isIce: StateFlow<Boolean?> = combine(presetRepository.activePresetId, setupVersion) { id, _ ->
        vehicleProfileRepository.load(id).isIce
    }.flowOn(Dispatchers.IO).stateIn(appScope, SharingStarted.Eagerly, null)

    val evChargerRepository = EvChargerRepository(context, vehicleLocationProvider, isIce.map { it == false }, appScope)
    internal val gasStationRepository = GasStationRepository(
        locations = combine(vehicleLocationProvider.currentLocation, isIce) { loc, ice ->
            loc?.takeIf { ice == true }?.let { it.latitude to it.longitude }
        },
        cacheFile = File(context.cacheDir, "gas_stations.json"),
        scope = appScope,
    )
    // The lambda defers the sensorHub lookup to replay time - it's declared after the engine.
    private val transportFactory = ObdTransportFactory(context, vehicleLocationProvider, replaySensorSink = { sensorHub })
    val adapterGarage = AdapterGarage(AdapterDataStore(context), SetupSwitch(), transportFactory::transportOf)
    val pollingEngine: PollingEngine = PollingEngine(
        transportFactory = transportFactory,
        scope = appScope,
        onConnecting = adapterGarage::connecting,
        onConnected = adapterGarage::connected,
    )
    val sensorRepository = SensorRepository(context)
    val sensorHub: SensorHub = SensorHub(context, sensorRepository, pollingEngine::setExternalValues, appScope)
    val routePlannerRepository: com.evcompanion.core.route.RoutePlannerRepository =
        com.evcompanion.core.route.RoutePlannerRepository(context, pollingEngine, appScope, autoStart = false)
    internal val chargeHoldStore = ChargeHoldStore(context)

    /** The active preset plus the imported files, read and replaced as one - see [AdapterGarage]. */
    private inner class SetupSwitch : CarSetupSwitch {
        override suspend fun current(): CarSetup =
            forPreset(presetRepository.activePresetId.first() ?: PresetRepository.DEFAULT_PRESET_ID)

        override suspend fun forPreset(presetId: String): CarSetup = withContext(Dispatchers.IO) {
            CarSetup(
                presetId,
                vehicleProfileRepository.importedText(presetId),
                dashboardConfigRepository.overrideText(vehicleProfileRepository.load(presetId).isIce),
            )
        }

        override fun isIce(setup: CarSetup): Boolean = vehicleProfileRepository.load(setup).isIce

        override suspend fun apply(setup: CarSetup): Unit = withContext(Dispatchers.IO) {
            if (presetRepository.presets.value.isEmpty()) presetRepository.reload()
            if (presetRepository.presets.value.none { it.id == setup.presetId }) {
                // Never the previous car's: that could be the wrong kind of car altogether.
                val profile = vehicleProfileRepository.load(setup)
                val generic = when {
                    !profile.isIce -> "generic_ev"
                    profile.fuelType == FuelType.DIESEL -> "generic_obd2_diesel"
                    else -> "generic_obd2_gas"
                }
                DebugFileLogger.w(TAG, "Preset '${setup.presetId}' is gone - using $generic")
                if (generic != setup.presetId) apply(forPreset(generic))
                return@withContext
            }
            vehicleProfileRepository.setImported(setup.presetId, setup.profileJson)
            dashboardConfigRepository.setOverrideText(vehicleProfileRepository.load(setup).isIce, setup.dashboardJson)
            presetRepository.setActivePreset(setup.presetId)
            val version = setupVersion.updateAndGet { it + 1 }
            withTimeoutOrNull(SETUP_TIMEOUT_MILLIS) {
                setupInUse.first { it != null && it.first == setup.presetId && it.second >= version }
            } ?: DebugFileLogger.w(TAG, "Setup for '${setup.presetId}' not in use after ${SETUP_TIMEOUT_MILLIS}ms")
            Unit
        }
    }

    /** Re-reads the active preset's profile and dashboard files and saves the change to the connected adapter. */
    suspend fun setupFilesChanged() {
        setupVersion.update { it + 1 }
        adapterGarage.setupChanged()
    }

    /** What the user picks in a preset list, on the phone or in the car. */
    suspend fun selectPreset(id: String) {
        presetRepository.setActivePreset(id)
        adapterGarage.setupChanged()
    }

    /** Connects to an adapter for the first time, for a car using [presetId] (null: the one in use). Goes on if the screen closes. */
    fun connectNew(address: String, bluetoothName: String?, label: String?, presetId: String?): Job = appScope.launch {
        val transport = transportFactory.transportOf(address)
        val preset = presetId ?: presetRepository.activePresetId.first() ?: PresetRepository.DEFAULT_PRESET_ID
        adapterGarage.prepareNew(NewAdapter(address, transport, bluetoothName, label, preset))
        ObdPollingService.start(context, listOf(AdapterKey.of(address, transport)))
    }

    /**
     * Forgets a saved adapter, ending its connection first - and waiting for that, or a connection
     * just succeeding would save it again. Unlike Disconnect, the other cars still connect by themselves.
     */
    suspend fun forgetAdapter(key: String) {
        val inUse = pollingEngine.adapterKey.value == key && pollingEngine.connectionState.value !is ObdConnectionState.Disconnected
        if (inUse) pollingEngine.disconnect()
        adapterGarage.forget(key)
        if (inUse) ObdPollingService.stop(context, pause = false)
    }

    init {
        // Loaded here (not lazily from a ViewModel, unlike presetRepository) since the car-side
        // DashboardScreen depends on it directly and may be the very first screen shown - it
        // can't rely on the phone UI having opened first.
        appScope.launch { dashboardConfigRepository.reload() }
        appScope.launch { adapterGarage.migrate() }

        // Single source of truth: whichever Preset object matches the repository's active id,
        // merged with the active dashboard config's own customPids (see DashboardConfigRepository's
        // override doc), always drives the polling engine - so any UI (phone or car)
        // only ever needs to call presetRepository.setActivePreset(id) or import a dashboard
        // config; neither has to remember to push the resolved Preset into the polling engine
        // itself.
        //
        // The vehicle profile follows the preset, and says whether the EV or the combustion
        // dashboard applies - so profile, then dashboard, then preset.
        appScope.launch {
            combine(presetRepository.presets, presetRepository.activePresetId, setupVersion) { presets, id, version ->
                presets.firstOrNull { it.id == id } to version
            }.collectLatest { (base, version) ->
                if (base == null) return@collectLatest
                val profile = vehicleProfileRepository.load(base.id)
                dashboardConfigRepository.use(ice = profile.isIce)
                pollingEngine.setVehicleProfile(profile)
                dashboardConfigRepository.activeConfig.collect { dashboardConfig ->
                    val customRows = dashboardConfig?.customPids.orEmpty().map { it.toPidRow() }
                    pollingEngine.setActivePreset(
                        if (customRows.isEmpty()) base else Preset(base.id, base.displayName, base.rows + customRows),
                    )
                    setupInUse.value = base.id to version
                }
            }
        }

        // The planner plans charging stops, so it has no part in a combustion car.
        appScope.launch {
            isIce.filterNotNull().collect { ice -> if (ice) routePlannerRepository.disconnect() else routePlannerRepository.connect() }
        }

        // Android Auto connecting = we're in the car, whether or not our app gets opened there.
        // (Not simply on process start: Bluetooth wake-ups start the process too - see
        // CarBluetoothReceiver.) Runs on the main thread, as observeForever needs.
        CarConnection(context).type.observeForever { type ->
            val inCar = type != CarConnection.CONNECTION_TYPE_NOT_CONNECTED
            if (inCar != pollingEngine.carConnected) DebugFileLogger.i("CarConnection", "Android Auto connected=$inCar")
            pollingEngine.carConnected = inCar
            if (inCar && !pollingEngine.isConnecting) reconnectIfPermitted()
        }

        // Keep the held charge current even with no telemetry subscriber: a drive taken with the
        // planner closed must not leave it the last SoC from whenever the planner was last open.
        appScope.launch {
            while (true) {
                if (!pollingEngine.vehicleProfile.value.isIce) chargeHoldStore.apply(EvTelemetryBroadcastService.livePacket(pollingEngine, isCharging = false), adapterGarage.session.value)
                delay(EvTelemetryBroadcastService.BROADCAST_INTERVAL_MS)
            }
        }
    }

    /**
     * Reconnects to whichever saved adapter is here, most recently used first, so the driver
     * doesn't have to re-pick it every drive. Not if they disconnected it themselves. [waitForCar]: only a guess that
     * we're in the car - see [ObdPollingService.start].
     */
    fun reconnectIfPermitted(waitForCar: Boolean = false): Job? {
        if (!ObdPollingService.hasBluetoothPermission(context)) return null
        // Between two tries the state is Error too: don't cut off a first connection to a new adapter.
        if (pollingEngine.isConnecting) return null
        // Error = the last attempt gave up (adapter asleep after the previous drive): try again.
        val state = pollingEngine.connectionState.value
        if (state !is ObdConnectionState.Disconnected && state !is ObdConnectionState.Error) return null
        return appScope.launch {
            val keys = adapterGarage.reconnectKeys()
            if (keys.isEmpty()) return@launch
            ObdPollingService.start(context, keys, waitForCar)
            // Started in the background, no screen has loaded these - and without a preset
            // there is nothing to ask the car for.
            if (presetRepository.presets.value.isEmpty()) presetRepository.reload()
        }
    }

    private companion object {
        const val TAG = "AppContainer"
        const val SETUP_TIMEOUT_MILLIS = 5_000L
    }
}
