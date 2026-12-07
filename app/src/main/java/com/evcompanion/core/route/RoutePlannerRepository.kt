package com.evcompanion.core.route

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import com.evcompanion.core.debug.DebugFileLogger
import com.evcompanion.core.polling.DecodedValue
import com.evcompanion.core.polling.PollingEngine
import com.evcompanion.core.preset.PidCategory
import com.parkfour.evrouteplanner.ipc.IRouteTripCallback
import com.parkfour.evrouteplanner.ipc.IRouteTripService
import com.parkfour.evrouteplanner.ipc.RouteTripPacket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Binds EV Route Planner's RouteTripBroadcastService (same binding pattern as the planner's
 * CompanionIpcSource) and publishes the trip as virtual PIDs into [PollingEngine].
 */
class RoutePlannerRepository(
    private val context: Context,
    private val pollingEngine: PollingEngine,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    autoStart: Boolean = true,
    private val onTripStarted: () -> Unit = pollingEngine::resetTripEfficiency,
) {
    companion object {
        private const val TAG = "RoutePlannerRepo"
        /** PollingEngine source key - also excluded from the telemetry packet's sensor values. */
        const val SOURCE = "route_planner"
        val CANDIDATE_PACKAGES = listOf("com.parkfour.evrouteplanner", "com.parkfour.evrouteplanner.debug")
        /** The planner pushes every 2.5 s; past this the trip is dropped rather than shown frozen. */
        const val STALE_THRESHOLD_MS = 15_000L
        private const val RECONNECT_DELAY_MS = 5_000L

        const val DISTANCE_TO_DESTINATION = "Distance to Destination"
        const val PROJECTED_ARRIVAL_SOC = "Projected Arrival SoC"
        const val PLANNED_ARRIVAL_SOC = "Planned Arrival SoC"
        const val EXPECTED_EFFICIENCY = "Expected Efficiency"
        const val ACTUAL_EFFICIENCY = "Actual Efficiency"
        const val SINCE_HOME_DISTANCE = "Since Home Distance"
        const val SINCE_HOME_NET_ENERGY = "Since Home Net Energy"
        const val SINCE_HOME_EFFICIENCY = "Since Home Efficiency"
        val PID_NAMES = setOf(
            DISTANCE_TO_DESTINATION, PROJECTED_ARRIVAL_SOC, PLANNED_ARRIVAL_SOC, EXPECTED_EFFICIENCY,
            ACTUAL_EFFICIENCY, SINCE_HOME_DISTANCE, SINCE_HOME_NET_ENERGY, SINCE_HOME_EFFICIENCY,
        )

        /** How long after arrival the dashboard shows the completed route instead of trip stats. */
        const val COMPLETED_TRIP_SHOW_MS = 3 * 60 * 60 * 1000L

        fun bindAction(pkg: String) = "$pkg.action.BIND_ROUTE_PLAN"

        /**
         * True when [packet] reports a route that ended within [COMPLETED_TRIP_SHOW_MS] of [nowMs]
         * and no trip is active. v1 planners send no last-trip fields (they read as zeros), so a
         * v1 packet is never "just arrived".
         */
        fun hasRecentCompletedTrip(packet: RouteTripPacket?, nowMs: Long): Boolean {
            if (packet == null || packet.hasActiveTrip || packet.packetVersion < 2) return false
            val ended = packet.lastTripEndedEpochMs
            return ended > 0 && nowMs - ended in 0..COMPLETED_TRIP_SHOW_MS
        }
    }

    private val _tripPacket = MutableStateFlow<RouteTripPacket?>(null)
    /** Latest fresh packet; null when the planner isn't bound or has gone stale. */
    val tripPacket: StateFlow<RouteTripPacket?> = _tripPacket.asStateFlow()

    private val _isBound = MutableStateFlow(false)
    val isBound: StateFlow<Boolean> = _isBound.asStateFlow()

    @Volatile private var tripService: IRouteTripService? = null
    /** True from a successful bindService() until unbindService(), including before onServiceConnected. */
    private var bindRequested = false
    private var reconnectJob: Job? = null
    private var stalenessMonitorJob: Job? = null

    internal fun onPacketReceived(packet: RouteTripPacket) {
        // Only a seen idle -> active change is a trip start; a first packet after a (re)bind or a
        // stale drop may be a trip already under way, which must keep its TRIP numbers.
        if (packet.hasActiveTrip && _tripPacket.value?.hasActiveTrip == false) {
            DebugFileLogger.i(TAG, "Route Planner trip started; resetting trip efficiency")
            onTripStarted()
        }
        _tripPacket.value = packet
        pollingEngine.setExternalValues(SOURCE, engineValues(packet))
    }

    private fun clearTrip() {
        _tripPacket.value = null
        pollingEngine.setExternalValues(SOURCE, emptyMap())
    }

    private val callback = object : IRouteTripCallback.Stub() {
        override fun onTripUpdated(packet: RouteTripPacket?) {
            if (packet != null) onPacketReceived(packet)
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            DebugFileLogger.i(TAG, "Route Planner bound: ${name?.flattenToShortString()}")
            try {
                val proxy = IRouteTripService.Stub.asInterface(service)
                tripService = proxy
                _isBound.value = true
                proxy.registerCallback(callback) // pushes the current trip immediately
                startStalenessMonitor()
            } catch (e: RemoteException) {
                DebugFileLogger.e(TAG, "Failed to initialize Route Planner IPC: ${e.message}")
                handleBindingLost()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            // Planner process died; the binding stays and Android rebinds automatically.
            DebugFileLogger.w(TAG, "Route Planner disconnected: ${name?.flattenToShortString()}")
            tripService = null
            _isBound.value = false
            clearTrip()
        }

        override fun onBindingDied(name: ComponentName?) {
            DebugFileLogger.w(TAG, "Route Planner binding died: ${name?.flattenToShortString()}")
            handleBindingLost()
        }

        override fun onNullBinding(name: ComponentName?) {
            DebugFileLogger.w(TAG, "Route Planner returned null binding: ${name?.flattenToShortString()}")
            handleBindingLost()
        }
    }

    init {
        if (autoStart) connect()
    }

    @Synchronized
    fun connect() {
        if (bindRequested) return
        for (pkg in CANDIDATE_PACKAGES) {
            val intent = Intent(bindAction(pkg)).apply { setPackage(pkg) }
            val bound = try {
                context.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
            } catch (e: SecurityException) {
                DebugFileLogger.w(TAG, "Binding to $pkg rejected (signature mismatch): ${e.message}")
                false
            }
            if (bound) {
                bindRequested = true
                return
            }
            // A failed bindService() can still register the connection; release it.
            try { context.unbindService(serviceConnection) } catch (_: IllegalArgumentException) {}
        }
        // Not installed, or signed with a different key: retrying can't help until a planner
        // package is installed or updated, so wait for that instead of polling.
        DebugFileLogger.i(TAG, "No Route Planner to bind; waiting for one to be installed")
        watchForPlannerInstall()
    }

    private var packageReceiver: BroadcastReceiver? = null

    private fun watchForPlannerInstall() {
        if (packageReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) = onPackageChanged(intent.data?.schemeSpecificPart)
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        // Protected system broadcasts - no exported flag needed.
        context.registerReceiver(receiver, filter)
        packageReceiver = receiver
    }

    internal fun onPackageChanged(pkg: String?) {
        if (pkg in CANDIDATE_PACKAGES) connect()
    }

    fun disconnect() {
        reconnectJob?.cancel()
        stalenessMonitorJob?.cancel()
        packageReceiver?.let { r -> try { context.unregisterReceiver(r) } catch (_: IllegalArgumentException) {} }
        packageReceiver = null
        unbindSafe()
    }

    /** Asks the bound planner to post its in-car "open trip" alert; false if none is bound. */
    fun requestOpenTrip(): Boolean {
        val service = tripService ?: return false
        return try {
            service.requestOpenTrip()
            true
        } catch (e: RemoteException) {
            DebugFileLogger.w(TAG, "requestOpenTrip failed: ${e.message}")
            false
        }
    }

    private fun handleBindingLost() {
        unbindSafe()
        scheduleReconnect()
    }

    @Synchronized
    private fun unbindSafe() {
        try { tripService?.unregisterCallback(callback) } catch (_: RemoteException) {}
        if (bindRequested) {
            try { context.unbindService(serviceConnection) } catch (_: IllegalArgumentException) {}
        }
        bindRequested = false
        tripService = null
        _isBound.value = false
        clearTrip()
    }

    private fun scheduleReconnect() {
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            delay(RECONNECT_DELAY_MS)
            connect()
        }
    }

    private fun startStalenessMonitor() {
        stalenessMonitorJob?.cancel()
        stalenessMonitorJob = scope.launch {
            while (isActive && _isBound.value) {
                delay(5_000L)
                checkStale(System.currentTimeMillis())
            }
        }
    }

    /** Pulls a fresh snapshot if pushes stopped; drops the trip if none comes. */
    internal fun checkStale(nowMs: Long) {
        val packet = _tripPacket.value ?: return
        if (nowMs - packet.timestampMs <= STALE_THRESHOLD_MS) return
        val fresh = try { tripService?.latestTrip } catch (_: Exception) { null }
        if (fresh != null && nowMs - fresh.timestampMs <= STALE_THRESHOLD_MS) onPacketReceived(fresh) else clearTrip()
    }

    private fun engineValues(packet: RouteTripPacket): Map<String, DecodedValue> {
        val now = packet.timestampMs.takeIf { it > 0 } ?: System.currentTimeMillis()
        val map = mutableMapOf<String, DecodedValue>()
        fun put(name: String, value: Double, unit: String) {
            if (!value.isNaN()) map[name] = DecodedValue(name, name, PidCategory.CALCULATED, value, unit, now)
        }
        if (packet.hasActiveTrip) {
            put(EXPECTED_EFFICIENCY, packet.expectedEfficiencyWhPerKm.toDouble(), "Wh/km")
            put(ACTUAL_EFFICIENCY, packet.actualEfficiencyWhPerKm.toDouble(), "Wh/km")
            put(PROJECTED_ARRIVAL_SOC, packet.projectedArrivalSocPercent.toDouble(), "%")
            put(PLANNED_ARRIVAL_SOC, packet.plannedArrivalSocPercent.toDouble(), "%")
            put(DISTANCE_TO_DESTINATION, packet.distanceToDestinationMeters / 1000.0, "km")
        }
        put(SINCE_HOME_DISTANCE, packet.tripStatsDistanceKm, "km")
        put(SINCE_HOME_NET_ENERGY, packet.tripStatsNetKwh, "kWh")
        put(SINCE_HOME_EFFICIENCY, packet.tripStatsEfficiencyWhPerKm, "Wh/km")
        return map
    }
}
