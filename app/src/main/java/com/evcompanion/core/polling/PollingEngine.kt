package com.evcompanion.core.polling

import com.evcompanion.core.adapters.AdapterKey
import com.evcompanion.core.debug.DebugFileLogger
import com.evcompanion.core.efficiency.FuelEconomyTracker
import com.evcompanion.core.efficiency.FuelReadings
import com.evcompanion.core.efficiency.FuelUsedCounter
import com.evcompanion.core.efficiency.FuelUsedStore
import com.evcompanion.core.efficiency.TripEfficiencyTracker
import com.evcompanion.core.obd.CarCheck
import com.evcompanion.core.obd.Elm327Driver
import com.evcompanion.core.obd.ObdConnectionState
import com.evcompanion.core.obd.ObdTransport
import com.evcompanion.core.obd.ObdTransportException
import com.evcompanion.core.obd.ObdTransportFactory
import com.evcompanion.core.obd.Vin
import com.evcompanion.core.obd.dtc.DtcCode
import com.evcompanion.core.obd.dtc.DtcClearResult
import com.evcompanion.core.obd.dtc.DtcScanResult
import com.evcompanion.core.obd.dtc.DtcScanState
import com.evcompanion.core.obd.dtc.DtcScanner
import com.evcompanion.core.preset.PidCategory
import com.evcompanion.core.preset.Preset
import com.evcompanion.core.preset.PresetEvaluator
import com.evcompanion.core.preset.QueryGroup
import com.evcompanion.core.vehicle.VehicleProfile
import com.evcompanion.ipc.EvTelemetryBroadcastService
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Single source of truth for live vehicle data, shared by the phone UI and the Car App Library
 * screens (same process, see the plan's "single process" decision - no IPC needed).
 *
 * Implements tiered adaptive polling modeled after professional automotive scan tools
 * (Torque Pro, Car Scanner ELM OBD2):
 * 1. High-frequency polling (FAST tier ~150ms) for dynamic powertrain telemetry (power,
 *    current, voltage, motor RPM, accelerator pedal position) to provide smooth, real-time gauges.
 * 2. Medium tier (~2000ms) for moderate-frequency telemetry (min/max cell voltages, lighting).
 * 3. Slow tier (~8000ms) for slow-changing indicators (aux 12V battery, climate temperatures, SOH).
 * 4. Automatic ECU safety throttling: low-speed body ECUs (TPMS, Climate FATC, Cluster Odometer)
 *    are strictly rate-limited regardless of subscription tier, preventing Central Gateway congestion
 *    and CAN bus flooding that previously caused the car's own instrument cluster to lose readings.
 * 5. Sticky header batching: queries sharing the current header are executed first, eliminating
 *    wasteful ATSH round-trips.
 */
class PollingEngine(
    private val transportFactory: ObdTransportFactory,
    private val scope: CoroutineScope,
    /** Called before each try at an adapter / once one delivers data - see AdapterGarage. */
    private val onConnecting: suspend (String) -> Unit = {},
    private val onConnected: suspend (String) -> Unit = {},
    fuelUsedStore: FuelUsedStore = FuelUsedStore.None,
    private val pollIntervalMillis: Long = FAST_POLL_INTERVAL_MILLIS,
    private val timeProvider: () -> Long = { System.currentTimeMillis() },
) {
    private val _connectionState = MutableStateFlow<ObdConnectionState>(ObdConnectionState.Disconnected)
    val connectionState: StateFlow<ObdConnectionState> = _connectionState.asStateFlow()

    // OBD-decoded values and values pushed in from other sources (Bluetooth sensors - see
    // SensorHub) are kept apart, per source, so each can be cleared/replaced without wiping the
    // others, then published merged.
    private val _obdValues = MutableStateFlow<Map<String, DecodedValue>>(emptyMap())
    private var externalValues: Map<String, Map<String, DecodedValue>> = emptyMap()
    private val publishLock = Any()
    private val _values = MutableStateFlow<Map<String, DecodedValue>>(emptyMap())
    val values: StateFlow<Map<String, DecodedValue>> = _values.asStateFlow()

    private fun publishLocked() {
        _values.value = externalValues.values.fold(_obdValues.value) { acc, source -> acc + source }
    }

    private fun setObdValues(obd: Map<String, DecodedValue>) = synchronized(publishLock) {
        _obdValues.value = obd
        if (obd.isEmpty()) _fuelReadings.update { FuelReadings(cumulativeLiters = it.cumulativeLiters) }
        publishLocked()
    }

    /** Replaces every value from one non-OBD [source] (e.g. one sensor); an empty map removes them. */
    fun setExternalValues(source: String, values: Map<String, DecodedValue>) = synchronized(publishLock) {
        externalValues = if (values.isEmpty()) externalValues - source else externalValues + (source to values)
        publishLocked()
    }

    /** Every current Bluetooth-sensor value by name - e.g. for the telemetry IPC packet. */
    fun sensorValues(): Map<String, DecodedValue> = synchronized(publishLock) {
        // Route Planner values came from the planner - echoing them back would pose as sensors.
        (externalValues - com.evcompanion.core.route.RoutePlannerRepository.SOURCE).values
            .fold(emptyMap()) { acc, source -> acc + source }
    }

    /** Sensor readings by name, so calculated rows can use them (e.g. a headwind from an anemometer). */
    private fun externalRaw(): Map<String, Double> = synchronized(publishLock) {
        externalValues.values.flatMap { it.values }.associate { it.pidName to it.value }
    }

    private val _activePresetState = MutableStateFlow<Preset?>(null)
    /** Public read of the active preset - e.g. so a screen can look up which category a
     * user-picked PID name belongs to before subscribing. */
    val activePresetState: StateFlow<Preset?> = _activePresetState.asStateFlow()

    private val _vehicleProfile = MutableStateFlow(VehicleProfile())
    /** The active car's profile (roles, sign conventions, ECU limits/quirks) - see [VehicleProfile]. */
    val vehicleProfile: StateFlow<VehicleProfile> = _vehicleProfile.asStateFlow()

    fun setVehicleProfile(profile: VehicleProfile) {
        val otherPowertrain = _vehicleProfile.value.powertrain != profile.powertrain
        _vehicleProfile.value = profile
        driver?.let(::applyEcuLinks)
        if (otherPowertrain) {
            resetCarState()
            // The adapter was set up for the other kind of car (protocol, addressing): start over.
            val key = _adapterKey.value
            if (key != null && driver != null && connectJob?.isActive != true) connectAsync(key)
        }
    }

    /** Hands the driver the profile's per-ECU addressing quirks (receive filters, flow control). */
    private fun applyEcuLinks(driver: Elm327Driver) {
        driver.autoProtocol = _vehicleProfile.value.isIce
        val ecus = _vehicleProfile.value.ecus
        driver.receiveFilters = ecus.mapNotNull { e -> e.receiveFilter?.let { e.header to it.uppercase() } }.toMap()
        driver.flowControlHeaders = ecus.filter { it.flowControl }.map { it.header }.toSet()
        driver.diagnosticSessions = ecus.mapNotNull { e -> e.diagnosticSession?.let { e.header to it } }.toMap()
    }

    private var transport: ObdTransport? = null
    private var driver: Elm327Driver? = null
    private var connectionForwardingJob: Job? = null

    private val connectionLock = Mutex()
    private val lock = Mutex()
    private var activePreset: Preset? = null
    private val lastKnownRaw = mutableMapOf<String, Double>()
    private var pollJob: Job? = null
    private var connectJob: Job? = null
    private var candidateKeys: List<String> = emptyList()

    private val _adapterKey = MutableStateFlow<String?>(null)
    /** The adapter connected to, or being tried. */
    val adapterKey: StateFlow<String?> = _adapterKey.asStateFlow()

    /** The adapter whose car the trip, trouble codes and readings belong to. */
    private var carKey: String? = null

    /** Android Auto is connected: [connect] then keeps trying instead of giving up - set by AppContainer. */
    @Volatile
    var carConnected = false

    /** [connect] is waiting to see data - see [keepAliveGroups]. */
    @Volatile
    private var checkingData = false

    /** A connection attempt (or the wait before the next one) is running. */
    val isConnecting: Boolean get() = connectJob?.isActive == true

    // Group-level next poll timestamp tracking (epoch ms)
    private val nextPollAt = ConcurrentHashMap<QueryGroup, Long>()
    /** Groups that have answered / failed since the preset was set - see [failureBackoffMillis]. */
    private val answeredGroups: MutableSet<QueryGroup> = ConcurrentHashMap.newKeySet()
    private val failuresInARow = ConcurrentHashMap<QueryGroup, Int>()

    // Subscriptions use a plain synchronized block so Car App Library Screen onDestroy can call synchronously
    private val subscribersLock = Any()
    private val subscriberCounts = mutableMapOf<PidCategory, Int>()
    private val nameSubscriberCounts = mutableMapOf<String, Int>()
    private val slowNameSubscriberCounts = mutableMapOf<String, Int>()
    private val mediumNameSubscriberCounts = mutableMapOf<String, Int>()

    val dtcScanner = DtcScanner { header -> _vehicleProfile.value.ecu(header)?.name }
    private val efficiencyTracker = TripEfficiencyTracker()
    private val fuelEconomyTracker = FuelEconomyTracker()
    private val fuelUsedCounter = FuelUsedCounter(fuelUsedStore)
    /** When the car last answered with a fuel rate or air flow - a held value must not keep burning fuel. */
    private var fuelReadAt: Long? = null
    private var rpmReadAt: Long? = null
    /** This car has given a usable fuel figure (a diesel's air flow alone doesn't). */
    private var fuelMeasured = false

    private val _carCheck = MutableStateFlow<CarCheck?>(null)
    /** Which standard PIDs the connected combustion car has, and its fuel; null = not known. */
    val carCheck: StateFlow<CarCheck?> = _carCheck.asStateFlow()

    private val _vin = MutableStateFlow<String?>(null)
    /** The connected car's VIN; blank when it doesn't report one, null until it has been asked. */
    val vin: StateFlow<String?> = _vin.asStateFlow()

    private val _fuelReadings = MutableStateFlow(FuelReadings())
    /** A combustion car's fuel burn and consumption, for the telemetry packet. */
    val fuelReadings: StateFlow<FuelReadings> = _fuelReadings.asStateFlow()

    private val _dtcScanState = MutableStateFlow<DtcScanState>(DtcScanState.Idle)
    val dtcScanState: StateFlow<DtcScanState> = _dtcScanState.asStateFlow()

    private val diagnosticMutex = Mutex()
    @Volatile
    private var isDiagnosticRunning = false
    private var dtcScanJob: Job? = null

    suspend fun <T> runDiagnosticRoutine(action: suspend (Elm327Driver) -> T): T = diagnosticMutex.withLock {
        isDiagnosticRunning = true
        try {
            val currentDriver = driver ?: throw ObdTransportException("Not connected to vehicle")
            action(currentDriver)
        } finally {
            isDiagnosticRunning = false
            driver?.resetHeaderTracking()
        }
    }

    fun startDtcScan() {
        val currentJob = dtcScanJob
        if (currentJob?.isActive == true) return
        dtcScanJob = scope.launch {
            val currentDriver = driver
            if (currentDriver == null) {
                _dtcScanState.value = DtcScanState.Error("Not connected to vehicle")
                return@launch
            }
            val headers = DtcScanner.discoverTargetHeaders(activePreset)
            val firstH = headers.firstOrNull()
            _dtcScanState.value = DtcScanState.Scanning(firstH, 0f, dtcScanner.resolveEcuName(firstH))
            try {
                val result = runDiagnosticRoutine { drv ->
                    dtcScanner.scan(drv, headers) { header, scanned, total, ecuName ->
                        _dtcScanState.value = DtcScanState.Scanning(header, scanned.toFloat() / total.toFloat(), ecuName)
                    }
                }
                _dtcScanState.value = DtcScanState.Completed(result)
            } catch (e: CancellationException) {
                _dtcScanState.value = DtcScanState.Idle
                throw e
            } catch (e: Exception) {
                _dtcScanState.value = DtcScanState.Error(e.message ?: "Scan failed")
            }
        }
    }

    fun clearDtc(isCarParkedOrStopped: Boolean) {
        val currentJob = dtcScanJob
        if (currentJob?.isActive == true) return
        dtcScanJob = scope.launch {
            val currentDriver = driver
            if (currentDriver == null) {
                _dtcScanState.value = DtcScanState.Error("Not connected to vehicle")
                return@launch
            }
            val headers = DtcScanner.discoverTargetHeaders(activePreset)
            _dtcScanState.value = DtcScanState.Clearing(0f)
            try {
                val clearResult = runDiagnosticRoutine { drv ->
                    dtcScanner.clear(drv, headers, isCarParkedOrStopped) { _, cleared, total ->
                        _dtcScanState.value = DtcScanState.Clearing(cleared.toFloat() / total.toFloat())
                    }
                }
                if (!clearResult.success) {
                    _dtcScanState.value = DtcScanState.Error(clearResult.errorMessage ?: "Failed to clear codes")
                } else {
                    // Re-scan to verify
                    val verifyResult = runDiagnosticRoutine { drv ->
                        dtcScanner.scan(drv, headers) { header, scanned, total, ecuName ->
                            _dtcScanState.value = DtcScanState.Scanning(header, scanned.toFloat() / total.toFloat(), ecuName)
                        }
                    }
                    _dtcScanState.value = DtcScanState.Completed(verifyResult)
                }
            } catch (e: CancellationException) {
                _dtcScanState.value = DtcScanState.Idle
                throw e
            } catch (e: Exception) {
                _dtcScanState.value = DtcScanState.Error(e.message ?: "Clear failed")
            }
        }
    }

    /**
     * Connects to the first of [keys] (see AdapterKey; plain addresses work too) that delivers
     * data, trying them in turn. [firstOneFirst]: the first is where we just lost the link, so it
     * gets several tries of its own before the others.
     */
    fun connectAsync(keys: List<String>, firstOneFirst: Boolean = false) {
        if (keys.isEmpty()) return
        val previous = connectJob
        connectJob = scope.launch {
            previous?.cancelAndJoin()
            connect(keys, firstOneFirst)
        }
    }

    fun connectAsync(key: String) = connectAsync(listOf(key))

    suspend fun connect(key: String) = connect(listOf(key))

    private suspend fun connect(keys: List<String>, firstOneFirst: Boolean = false) {
        if (!connectionLock.tryLock()) {
            DebugFileLogger.w(TAG, "connect($keys) ignored - a connection attempt is already in progress")
            return
        }
        try {
            candidateKeys = keys
            setObdValues(emptyMap())
            val isReplay = keys.first().startsWith(com.evcompanion.core.obd.ReplayObdTransport.ADDRESS_PREFIX)
            // Tries at the first one before taking turns, then at least one round for everybody.
            val headStart = if (firstOneFirst) MAX_CONNECT_ATTEMPTS - 1 else 0
            val maxAttempts = if (firstOneFirst) headStart + keys.size else maxOf(MAX_CONNECT_ATTEMPTS, 2 * keys.size)
            var attempt = 0
            while (attempt < maxAttempts || (carConnected && !isReplay)) {
                if (attempt >= maxAttempts && (attempt - maxAttempts) % keys.size == 0) {
                    // In the car, so the adapter may just be slow to wake - but pace it, in case
                    // this car has no adapter at all.
                    releaseTransport("Adapter not responding - still trying")
                    delay(IN_CAR_RETRY_MILLIS)
                    if (!carConnected) break
                }
                val key = keys[(attempt - headStart).coerceAtLeast(0) % keys.size]
                attempt++
                try {
                    if (tryConnect(key, bounded = keys.size > 1)) {
                        if (!isReplay) onConnected(key)
                        return
                    }
                    DebugFileLogger.w(TAG, "connect($key): no data within ${DATA_TIMEOUT_MILLIS}ms (attempt $attempt/$maxAttempts) - retrying")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    DebugFileLogger.w(TAG, "connect($key) attempt $attempt/$maxAttempts failed: ${e.message}")
                }
            }
            releaseTransport("No data after $attempt attempts")
            DebugFileLogger.e(TAG, "connect($keys): giving up after $attempt attempts with no data")
        } finally {
            connectionLock.unlock()
        }
    }

    /** One try at one adapter; true once its car answers. [bounded]: others are waiting for their turn. */
    private suspend fun tryConnect(key: String, bounded: Boolean): Boolean {
        connectionForwardingJob?.cancel()
        transport?.disconnect()
        transport = null
        driver = null
        _connectionState.value = ObdConnectionState.Connecting
        _adapterKey.value = key
        _carCheck.value = null
        _vin.value = null

        val newTransport = transportFactory.create(key)
        transport = newTransport
        val address = AdapterKey.address(key)
        if (bounded) {
            withTimeoutOrNull(CONNECT_TIMEOUT_MILLIS) { newTransport.connect(address); true }
                ?: throw ObdTransportException("not in range")
        } else {
            newTransport.connect(address)
        }
        // Only now is it certain which car this is: one that is merely being looked for must not
        // cost the current one its trip or its dashboard.
        if (carKey != key) startCar(key)
        // Puts this adapter's preset, profile and dashboard in place - before anything is asked.
        onConnecting(key)
        connectionForwardingJob = scope.launch {
            newTransport.connectionState.collect { _connectionState.value = it }
        }
        val newDriver = Elm327Driver(newTransport).also(::applyEcuLinks)
        newDriver.initialize()
        if (newDriver.autoProtocol) {
            _carCheck.value = CarCheck.run(newDriver)
            DebugFileLogger.i(TAG, "Car check: ${_carCheck.value}")
        }
        driver = newDriver.also(::applyEcuLinks) // the profile may have changed meanwhile
        ensurePolling()

        checkingData = true
        val hasData = try {
            withTimeoutOrNull(DATA_TIMEOUT_MILLIS) { _obdValues.first { it.isNotEmpty() } } != null
        } finally {
            checkingData = false
        }
        // Only a car that is awake can say who it is.
        if (hasData) readVin()
        return hasData
    }

    /** Read on every connection, as the adapter may have been moved to another car. */
    private suspend fun readVin() {
        val headers = activePreset?.queryGroups.orEmpty().mapNotNull { it.header?.takeIf(String::isNotBlank) }
        val vin = try {
            runDiagnosticRoutine { Vin.read(it, headers) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        _vin.value = vin.orEmpty()
        DebugFileLogger.i(TAG, if (vin != null) "The car reports a VIN" else "The car doesn't report a VIN")
    }

    /** Another adapter means another car: nothing measured on the last one may carry over. */
    private suspend fun startCar(key: String) {
        carKey = key
        resetCarState()
        fuelReadAt = null
        rpmReadAt = null
        fuelMeasured = false
        fuelUsedCounter.start(key)
        _fuelReadings.value = FuelReadings(cumulativeLiters = fuelUsedCounter.total)
        lock.withLock {
            lastKnownRaw.clear()
            forgetPolls()
            setObdValues(emptyMap())
        }
    }

    private fun resetCarState() {
        dtcScanJob?.cancel()
        dtcScanJob = null
        _dtcScanState.value = DtcScanState.Idle
        resetTripEfficiency()
    }

    private suspend fun releaseTransport(error: String) {
        connectionForwardingJob?.cancel()
        transport?.disconnect()
        transport = null
        driver = null
        _connectionState.value = ObdConnectionState.Error(error)
    }

    /** Restarts TRIP / TRIP AVG from the next readings (a Trip Companion trip just started). */
    fun resetTripEfficiency() {
        efficiencyTracker.reset()
        fuelEconomyTracker.reset()
    }

    suspend fun disconnect() {
        connectJob?.cancelAndJoin()
        connectJob = null
        resetCarState()
        pollJob?.cancel()
        pollJob = null
        connectionForwardingJob?.cancel()
        connectionForwardingJob = null
        transport?.disconnect()
        transport = null
        driver = null
        _connectionState.value = ObdConnectionState.Disconnected
        _carCheck.value = null
        _vin.value = null
        lock.withLock {
            lastKnownRaw.clear()
            forgetPolls()
            setObdValues(emptyMap())
        }
    }

    private fun forgetPolls() {
        nextPollAt.clear()
        answeredGroups.clear()
        failuresInARow.clear()
    }

    suspend fun setActivePreset(preset: Preset) = lock.withLock {
        activePreset = preset
        _activePresetState.value = preset
        lastKnownRaw.clear()
        forgetPolls()
        setObdValues(emptyMap())
    }

    fun subscribe(category: PidCategory) {
        synchronized(subscribersLock) { subscriberCounts[category] = (subscriberCounts[category] ?: 0) + 1 }
        ensurePolling()
    }

    fun unsubscribe(category: PidCategory) = synchronized(subscribersLock) {
        val count = (subscriberCounts[category] ?: 0) - 1
        if (count <= 0) subscriberCounts.remove(category) else subscriberCounts[category] = count
        Unit
    }

    fun subscribeNames(names: Set<String>) {
        synchronized(subscribersLock) {
            names.forEach { nameSubscriberCounts[it] = (nameSubscriberCounts[it] ?: 0) + 1 }
        }
        ensurePolling()
    }

    fun unsubscribeNames(names: Set<String>) = synchronized(subscribersLock) {
        names.forEach { name ->
            val count = (nameSubscriberCounts[name] ?: 0) - 1
            if (count <= 0) nameSubscriberCounts.remove(name) else nameSubscriberCounts[name] = count
        }
    }

    fun subscribeSlowNames(names: Set<String>) {
        synchronized(subscribersLock) {
            names.forEach { slowNameSubscriberCounts[it] = (slowNameSubscriberCounts[it] ?: 0) + 1 }
        }
        ensurePolling()
    }

    fun unsubscribeSlowNames(names: Set<String>) = synchronized(subscribersLock) {
        names.forEach { name ->
            val count = (slowNameSubscriberCounts[name] ?: 0) - 1
            if (count <= 0) slowNameSubscriberCounts.remove(name) else slowNameSubscriberCounts[name] = count
        }
    }

    fun subscribeMediumNames(names: Set<String>) {
        synchronized(subscribersLock) {
            names.forEach { mediumNameSubscriberCounts[it] = (mediumNameSubscriberCounts[it] ?: 0) + 1 }
        }
        ensurePolling()
    }

    fun unsubscribeMediumNames(names: Set<String>) = synchronized(subscribersLock) {
        names.forEach { name ->
            val count = (mediumNameSubscriberCounts[name] ?: 0) - 1
            if (count <= 0) mediumNameSubscriberCounts.remove(name) else mediumNameSubscriberCounts[name] = count
        }
    }

    private fun ensurePolling() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch { pollLoop() }
    }

    /**
     * Determines safe minimum polling intervals per ECU header and PID.
     * Slow body ECUs (TPMS, Climate FATC, Cluster CLU) are strictly rate-limited
     * regardless of requested subscription tier to protect them from bus flooding,
     * which previously caused the car's own instrument cluster to lose readings.
     */
    fun minimumSafeInterval(header: String?, modeAndPid: String): Long {
        val h = header?.uppercase() ?: ""
        val pid = modeAndPid.removePrefix("0x").removePrefix("0X").uppercase()
        // Per-car limits (e.g. the IONIQ 5's slow TPMS/cluster ECUs) come from the vehicle profile.
        val ecu = _vehicleProfile.value.ecu(h)
        ecu?.pidIntervalsMs?.get(pid)?.let { return it }
        ecu?.minIntervalMs?.let { return it }
        return when {
            // Standard OBD-II Mode 01
            h.isEmpty() -> when {
                pid.startsWith("010D") -> 100L // Speed
                pid.startsWith("01A6") -> 30_000L // Odometer
                pid in DYNAMIC_MODE_01_PIDS -> 250L
                else -> 1_000L
            }
            else -> 500L
        }
    }

    /**
     * With no screen or companion app asking for anything, still polls the state of charge while
     * [connect] checks for data and while we're in the car. Without it a background connection
     * gets no data, so a good adapter looks dead, and a later drop goes unnoticed. Nothing once
     * Android Auto is gone, so a parked car isn't kept awake.
     */
    private fun keepAliveGroups(preset: Preset): Map<QueryGroup, Long> {
        if (!checkingData && !carConnected) return emptyMap()
        val profile = _vehicleProfile.value
        val role = if (profile.isIce) profile.roles.rpm + profile.roles.speed else profile.roles.soc
        val name = EvTelemetryBroadcastService.resolveRow(preset.rows.map { it.name }, role)
        val groups = name?.let { getActiveQueryGroups(preset, emptySet(), emptySet(), emptySet(), setOf(it)) }.orEmpty()
        return groups.ifEmpty {
            preset.queryGroups.firstOrNull()
                ?.let { mapOf(it to maxOf(SLOW_POLL_INTERVAL_MILLIS, minimumSafeInterval(it.header, it.modeAndPid))) }
                .orEmpty()
        }
    }

    /** Maps all active subscriptions to their query groups and effective poll intervals in ms. */
    private fun getActiveQueryGroups(
        preset: Preset,
        categories: Set<PidCategory>,
        fastNames: Set<String>,
        mediumNames: Set<String>,
        slowNames: Set<String>,
    ): Map<QueryGroup, Long> {
        val categoryNames = categories.flatMap { cat -> preset.rowsInCategory(cat).map { it.name } }.toSet()

        // A calc row subscribed at a tier needs its raw dependencies queried at that same tier -
        // matched by the calc row's own name, not by whether a dependency's name happens to
        // already be separately subscribed (which would silently skip any raw PID that isn't -
        // e.g. a tile subscribing only to a calculated/derived name, with no direct subscription
        // to the raw rows it depends on, would otherwise never actually query them).
        fun expand(names: Set<String>): Set<String> =
            names + preset.calculatedRows.filter { it.name in names }.flatMap { it.formula.referencedPidNames }

        val fullFastNames = expand(fastNames + categoryNames)
        val fullMediumNames = expand(mediumNames)
        val fullSlowNames = expand(slowNames)
        if (fullFastNames.isEmpty() && fullMediumNames.isEmpty() && fullSlowNames.isEmpty()) return emptyMap()

        val activeMap = mutableMapOf<QueryGroup, Long>()
        for (group in preset.queryGroups) {
            val groupNames = group.rows.map { it.name }
            val isFast = groupNames.any { it in fullFastNames }
            val isMedium = !isFast && groupNames.any { it in fullMediumNames }
            val isSlow = !isFast && !isMedium && groupNames.any { it in fullSlowNames }

            if (!isFast && !isMedium && !isSlow) continue

            val requested = when {
                isFast -> FAST_POLL_INTERVAL_MILLIS
                isMedium -> MEDIUM_POLL_INTERVAL_MILLIS
                else -> SLOW_POLL_INTERVAL_MILLIS
            }
            val minSafe = minimumSafeInterval(group.header, group.modeAndPid)
            activeMap[group] = maxOf(requested, minSafe)
        }
        return activeMap
    }

    /**
     * A gas preset lists every standard PID and each car supports only some, so one that has never
     * answered is asked less and less often. One that has answered keeps the short retry.
     */
    private fun failureBackoffMillis(group: QueryGroup): Long {
        if (!_vehicleProfile.value.isIce || group in answeredGroups) return FAILURE_BACKOFF_MILLIS
        if (isUnsupported(group)) return MAX_UNSUPPORTED_BACKOFF_MILLIS
        val failures = failuresInARow.merge(group, 1, Int::plus) ?: 1
        return (FAILURE_BACKOFF_MILLIS shl (failures - 1).coerceAtMost(10)).coerceAtMost(MAX_UNSUPPORTED_BACKOFF_MILLIS)
    }

    /** The car's own list leaves this PID out. It is still tried now and then, in case a module was asleep. */
    private fun isUnsupported(group: QueryGroup): Boolean {
        if (!_vehicleProfile.value.isIce) return false
        val check = _carCheck.value ?: return false
        val command = group.modeAndPid.removePrefix("0x").removePrefix("0X")
        if (!group.header.isNullOrBlank() || command.length != 4 || !command.startsWith("01")) return false
        return command.drop(2).toIntOrNull(16)?.let(check::lacks) == true
    }

    /**
     * What trip economy needs keeps being polled whatever page is showing, or the trip would only
     * count the time spent looking at it. Air flow is only needed until the car's own fuel rate answers.
     */
    private fun fuelEconomyNames(preset: Preset, subscribed: Set<String>): Set<String> {
        val profile = _vehicleProfile.value
        if (!profile.isIce || (subscribed.isEmpty() && !carConnected)) return emptySet()
        val rowNames = preset.rows.map { it.name }
        fun row(role: List<String>) = EvTelemetryBroadcastService.resolveRow(rowNames, role)
        val fuelRate = row(profile.roles.fuelRate)
        val measured = answeredGroups.any { group -> group.rows.any { it.name == fuelRate } }
        val estimate = if (measured) emptyList() else {
            listOfNotNull(row(profile.roles.maf), row(profile.roles.lambda).takeIf { profile.fuelType == VehicleProfile.FuelType.DIESEL })
        }
        return (listOfNotNull(row(profile.roles.speed), row(profile.roles.rpm), fuelRate) + estimate).toSet()
    }

    private suspend fun pollLoop() {
        var consecutiveFailedCycles = 0
        while (true) {
            if (isDiagnosticRunning) {
                delay(80L)
                continue
            }
            val preset = activePreset
            val currentDriver = driver
            val categories: Set<PidCategory>
            val names: Set<String>
            val mediumNames: Set<String>
            val slowNames: Set<String>
            synchronized(subscribersLock) {
                categories = subscriberCounts.keys.toSet()
                names = nameSubscriberCounts.keys.toSet()
                mediumNames = mediumNameSubscriberCounts.keys.toSet()
                slowNames = slowNameSubscriberCounts.keys.toSet()
            }
            if (preset == null || currentDriver == null) {
                delay(pollIntervalMillis)
                continue
            }

            val activeGroups = getActiveQueryGroups(preset, categories, names, mediumNames + fuelEconomyNames(preset, names + mediumNames + slowNames), slowNames)
                .ifEmpty { keepAliveGroups(preset) }
            if (activeGroups.isEmpty()) {
                delay(pollIntervalMillis)
                continue
            }

            val now = timeProvider()
            val dueGroups = activeGroups.filter { (group, _) ->
                now >= nextPollAt.getOrPut(group) { if (isUnsupported(group)) now + MAX_UNSUPPORTED_BACKOFF_MILLIS else 0L }
            }.keys

            if (dueGroups.isEmpty()) {
                val nextDueTime = activeGroups.keys.minOfOrNull { nextPollAt[it] ?: 0L } ?: (now + 50L)
                val sleepMs = (nextDueTime - now).coerceIn(10L, 200L)
                delay(sleepMs)
                continue
            }

            // Sticky header sorting: prioritize groups matching the current header to avoid ATSH switching,
            // then cluster the rest by header.
            val currentHeader = currentDriver.currentHeader ?: ""
            val sortedDueGroups = dueGroups.sortedWith(
                compareBy(
                    { if ((it.header ?: "") == currentHeader) 0 else 1 },
                    { it.header ?: "" },
                ),
            )

            val cycleStartMillis = timeProvider()
            var anySuccess = false
            val polledNames = mutableSetOf<String>()
            for (group in sortedDueGroups) {
                try {
                    // Same mutex as runDiagnosticRoutine: the isDiagnosticRunning check above is
                    // only per-cycle, so without this a scan/clear started mid-cycle would
                    // interleave ELM327 commands (and ATSH header state) with this request.
                    val bytes = diagnosticMutex.withLock { currentDriver.requestPid(group.modeAndPid, group.header) }
                    val decoded = PresetEvaluator.decodeGroup(group, bytes) { row, e ->
                        DebugFileLogger.w(TAG, "Failed to decode '${row.name}': ${e.message}")
                    }
                    val hex = bytes.joinToString("") { "%02X".format(it) }
                    DebugFileLogger.i(TAG, "DATA [${group.header} ${group.modeAndPid}]: $hex -> ${decoded.entries.joinToString { "${it.key}=${it.value}" }}")
                    lock.withLock {
                        if (isStaleTpms(group.modeAndPid, bytes)) lastKnownRaw.keys.removeAll(decoded.keys)
                        else lastKnownRaw.putAll(decoded)
                    }
                    val interval = activeGroups[group] ?: FAST_POLL_INTERVAL_MILLIS
                    nextPollAt[group] = timeProvider() + interval
                    failuresInARow.remove(group)
                    answeredGroups += group
                    polledNames += decoded.keys
                    anySuccess = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    DebugFileLogger.w(TAG, "Query failed for header=${group.header} pid=${group.modeAndPid}: ${e.message}")
                    currentDriver.resetHeaderTracking()
                    // Back off failing group temporarily so it doesn't repeatedly stall the loop
                    nextPollAt[group] = timeProvider() + failureBackoffMillis(group)
                }
            }

            if (anySuccess) {
                consecutiveFailedCycles = 0
                val sensorRaw = externalRaw()
                val (rawSnapshot, calculated) = lock.withLock {
                    // OBD readings win a name clash. The sensor inputs themselves are removed again
                    // so the vehicle-role lookups below (speed, power...) never pick up a sensor.
                    val calc = PresetEvaluator.evaluateCalculated(preset.calculatedRows, sensorRaw + lastKnownRaw) -
                        (sensorRaw.keys - lastKnownRaw.keys)
                    lastKnownRaw.toMap() to calc
                }

                val rowsByName = preset.rows.associateBy { it.name }
                val updatedNow = timeProvider()
                val merged = (rawSnapshot + calculated).mapNotNull { (name, value) ->
                    val row = rowsByName[name] ?: return@mapNotNull null
                    name to DecodedValue(name, row.shortName.ifBlank { row.name }, row.category, value, row.unit, updatedNow)
                }.toMap().toMutableMap()

                // Synthesize efficiency metrics
                // Which PIDs play these roles (and their sign) comes from the vehicle profile.
                val profile = _vehicleProfile.value
                val all = rawSnapshot + calculated // formula rows like Battery Power are in calculated
                fun inMiles(entry: Map.Entry<String, Double>?): Double? {
                    val unit = entry?.let { rowsByName[it.key]?.unit?.replace("/", "")?.lowercase() }
                    return entry?.value?.let { if (unit == "km" || unit == "kmh" || unit == "kph") it * 0.621371 else it }
                }
                val speedMph = inMiles(findSnapshotEntry(all, profile.roles.speed))
                merged += if (profile.isIce) {
                    fuelEconomyValues(profile, all, speedMph, polledNames, updatedNow)
                } else {
                    // Only a reading from this cycle: the tracker checks a jump against the next reading, and
                    // the held value seen again by a faster PID's cycle would confirm itself.
                    val odoMiles = inMiles(
                        findSnapshotEntry(all, profile.roles.odometer)?.takeIf { it.key !in rawSnapshot || it.key in polledNames },
                    )
                    tripEfficiencyValues(profile, all, speedMph, odoMiles, updatedNow)
                }

                // Synthesize DTC metrics
                val dtcState = _dtcScanState.value
                val dtcCount = if (dtcState is DtcScanState.Completed) dtcState.result.codeCount.toDouble() else 0.0
                val dtcClean = if (dtcState is DtcScanState.Completed && dtcState.result.isClean) 1.0 else 0.0
                val dtcCountDv = DecodedValue("DTC Code Count", "CODES", PidCategory.CALCULATED, dtcCount, "", updatedNow)
                merged["DTC Code Count"] = dtcCountDv
                merged["004_CALC DTC Code Count"] = dtcCountDv

                val dtcCleanDv = DecodedValue("DTC Scanned Clean", "CLEAN", PidCategory.CALCULATED, dtcClean, "", updatedNow)
                merged["DTC Scanned Clean"] = dtcCleanDv
                merged["004_CALC DTC Scanned Clean"] = dtcCleanDv

                setObdValues(merged)
                DebugFileLogger.i(TAG, "poll cycle: ${sortedDueGroups.size} groups in ${timeProvider() - cycleStartMillis}ms")
            } else if (!_vehicleProfile.value.isIce || answeredGroups.isEmpty() || sortedDueGroups.any { it in answeredGroups }) {
                // (On ICE, a cycle of nothing but PIDs this car never supported says nothing about the link.)
                consecutiveFailedCycles++
                val key = _adapterKey.value
                if (consecutiveFailedCycles >= RECONNECT_AFTER_FAILED_CYCLES && connectJob?.isActive != true && key != null) {
                    DebugFileLogger.w(TAG, "$consecutiveFailedCycles consecutive fully-failed poll cycles - reconnecting to $key")
                    consecutiveFailedCycles = 0
                    connectAsync(listOf(key) + (candidateKeys - key), firstOneFirst = true)
                }
            }

            val nowAfter = timeProvider()
            val nextDueTime = activeGroups.keys.minOfOrNull { nextPollAt[it] ?: 0L } ?: (nowAfter + 50L)
            val sleepMs = (nextDueTime - nowAfter).coerceIn(10L, 100L)
            delay(sleepMs)
        }
    }

    /** App-computed values under their plain name and the "004_CALC" one Torque presets use. */
    private fun calculatedValues(now: Long, vararg values: Triple<String, String, Pair<Double, String>?>): Map<String, DecodedValue> =
        values.flatMap { (name, shortName, reading) ->
            if (reading == null) return@flatMap emptyList()
            val dv = DecodedValue(name, shortName, PidCategory.CALCULATED, reading.first, reading.second, now)
            listOf(name to dv, "004_CALC $name" to dv)
        }.toMap()

    private fun tripEfficiencyValues(
        profile: VehicleProfile,
        all: Map<String, Double>,
        speedMph: Double?,
        odometerMiles: Double?,
        now: Long,
    ): Map<String, DecodedValue> {
        val powerKw = findSnapshotValue(all, profile.roles.packPower)
            ?.let { if (profile.packCurrentPositiveIsDischarge) it else -it }
        val discharged = findSnapshotValue(all, profile.roles.energyDischarged)
        val charged = findSnapshotValue(all, profile.roles.energyCharged)
        val eff = efficiencyTracker.update(speedMph, powerKw, discharged, charged, odometerMiles, now)
        return calculatedValues(
            now,
            Triple("Trip Efficiency", "TRIP AVG", eff.tripAverageMiPerKwh?.let { it to "mi/kWh" }),
            Triple("Instant Efficiency", "INSTANT", eff.instantMiPerKwh?.let { it to "mi/kWh" } ?: (-1.0 to "REGEN").takeIf { eff.isRegen }),
            Triple("Trip Distance", "TRIP", eff.tripDistanceMiles?.let { it to "mi" }),
            Triple("Trip Energy", "NET kWh", eff.tripNetKwh?.let { it to "kWh" }),
        )
    }

    private fun fuelEconomyValues(
        profile: VehicleProfile,
        all: Map<String, Double>,
        speedMph: Double?,
        polledNames: Set<String>,
        now: Long,
    ): Map<String, DecodedValue> {
        val sources = listOfNotNull(findSnapshotEntry(all, profile.roles.fuelRate), findSnapshotEntry(all, profile.roles.maf))
        if (sources.any { it.key in polledNames }) fuelReadAt = now
        val rpm = findSnapshotEntry(all, profile.roles.rpm)
        if (rpm != null && rpm.key in polledNames) rpmReadAt = now
        fun isFresh(readAt: Long?) = readAt != null && now - readAt <= FuelUsedCounter.MAX_GAP_MS
        val engineOff = rpm?.takeIf { isFresh(rpmReadAt) }?.let { it.value < ENGINE_RUNNING_RPM }
        val measured = if (!isFresh(fuelReadAt)) null else FuelEconomyTracker.litersPerHour(
            fuelRate = findSnapshotValue(all, profile.roles.fuelRate),
            mafGramsPerSecond = findSnapshotValue(all, profile.roles.maf),
            lambda = findSnapshotValue(all, profile.roles.lambda),
            fuel = profile.fuelType,
        )
        if (measured != null) fuelMeasured = true
        // An engine that is off burns nothing - but a car that never reports fuel stays unknown.
        val burn = if (engineOff == true && fuelMeasured) 0.0 else measured
        val trip = fuelEconomyTracker.update(speedMph, measured, now, engineOff)
        fuelUsedCounter.update(burn, now)
        _fuelReadings.value = FuelReadings(burn, trip.smoothedLPer100Km.takeIf { burn != null }, trip.tripLPer100Km, fuelUsedCounter.total)
        return calculatedValues(
            now,
            Triple("Instant Fuel Economy", "INSTANT", trip.instantMpg?.takeIf { burn != null }?.let { it to "mpg" }),
            Triple("Trip Fuel Economy", "TRIP AVG", trip.tripMpg?.let { it to "mpg" }),
            Triple("Trip Distance", "TRIP", trip.tripMiles to "mi"),
            Triple("Trip Fuel Used", "FUEL", trip.tripLiters?.let { it to "L" }),
            Triple("Engine Off Distance", "EV DIST", trip.engineOffMiles?.let { it to "mi" }),
            Triple("Engine Off Share", "EV SHARE", trip.engineOffPercent?.let { it to "%" }),
        )
    }

    private fun findSnapshotValue(snapshot: Map<String, Double>, candidates: List<String>): Double? =
        findSnapshotEntry(snapshot, candidates)?.value

    private fun findSnapshotEntry(snapshot: Map<String, Double>, candidates: List<String>): Map.Entry<String, Double>? =
        candidates.firstNotNullOfOrNull { name -> snapshot.entries.firstOrNull { it.key == name } }
            ?: candidates.firstNotNullOfOrNull { name -> snapshot.entries.firstOrNull { it.key.contains(name, ignoreCase = true) } }

    companion object {
        private const val TAG = "PollingEngine"
        private const val MAX_CONNECT_ATTEMPTS = 5
        private const val DATA_TIMEOUT_MILLIS = 8000L
        /** Longer than a phone takes to find out a Bluetooth device isn't there (about 5 s). */
        private const val CONNECT_TIMEOUT_MILLIS = 12_000L
        private const val IN_CAR_RETRY_MILLIS = 30_000L
        const val FAST_POLL_INTERVAL_MILLIS = 150L
        const val MEDIUM_POLL_INTERVAL_MILLIS = 2000L
        const val SLOW_POLL_INTERVAL_MILLIS = 8000L
        private const val FAILURE_BACKOFF_MILLIS = 2_500L
        private const val MAX_UNSUPPORTED_BACKOFF_MILLIS = 5 * 60_000L
        /** Load, manifold pressure, RPM, mass air flow, throttle, fuel rate: worth more than one reading a second. */
        private val DYNAMIC_MODE_01_PIDS = setOf("0104", "010B", "010C", "0110", "0111", "015E")
        /** Far below any idle speed. */
        private const val ENGINE_RUNNING_RPM = 50.0
        private const val RECONNECT_AFTER_FAILED_CYCLES = 5

        /**
         * Hyundai/Kia TPMS (22C00B) replays the previous trip's cached pressures/temps until the
         * wheels roll; byte y (24) reads FF until the sensors report. Seen once (2026-11-09 log).
         * ponytail: hardcoded to this PID, move to the vehicle profile if another car needs one.
         */
        internal fun isStaleTpms(modeAndPid: String, bytes: ByteArray): Boolean =
            modeAndPid.removePrefix("0x").equals("22C00B", ignoreCase = true) &&
                bytes.size > 24 && bytes[24] == 0xFF.toByte()
    }
}
