package com.evcompanion.core.sensors

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import com.evcompanion.core.debug.DebugFileLogger
import com.evcompanion.core.polling.DecodedValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Runs every claimed sensor: a [GattSensorLink] for GATT devices, one shared filtered scan for
 * advertisement-only ones. Each device's readings go to [publish] under its own source key (its
 * address), so devices never wipe each other's values. Runs alongside the OBD connection - see
 * ObdPollingService - and while replaying a log, recorded packets come in via [replayPacket]
 * instead of from the radio.
 *
 * Every packet is logged as a `SENSOR RX` line (rate-limited; unparsed ones get extra room), so
 * a tester's log is enough to write or fix a driver without the hardware, and replays through it.
 */
@SuppressLint("MissingPermission") // callers check BLUETOOTH_SCAN/CONNECT; SecurityException is still caught
class SensorHub(
    private val context: Context,
    private val repository: SensorRepository,
    private val publish: (source: String, values: Map<String, DecodedValue>) -> Unit,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class Status(
        val state: SensorState = SensorState.OFF,
        val lastPacketMillis: Long? = null,
        val packets: Int = 0,
        val unparsed: Int = 0,
    )

    val claims: StateFlow<List<ClaimedSensor>> = repository.claims.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val _status = MutableStateFlow<Map<String, Status>>(emptyMap())
    /** Per claimed address - shown on the Connect screen and in feedback bundles. */
    val status: StateFlow<Map<String, Status>> = _status.asStateFlow()

    private val links = ConcurrentHashMap<String, GattSensorLink>()
    private var startJob: Job? = null
    private val claimsMutex = Mutex() // claim/forget are read-modify-write on the stored list
    private val advertTargets = mutableMapOf<String, ClaimedSensor>()
    private var advertScan: ScanCallback? = null
    private var staleJob: Job? = null
    private val lastLogged = ConcurrentHashMap<String, Long>()
    private val unparsedLogged = ConcurrentHashMap<String, Int>()
    private val replaySources = ConcurrentHashMap.newKeySet<String>()

    /** Starts every claimed sensor. Called when the OBD service starts (not for a replay). */
    @Synchronized
    fun start() {
        startJob?.cancel()
        startJob = scope.launch {
            val claims = repository.claims.first()
            synchronized(this@SensorHub) {
                if (!isActive) return@launch // stop() got in first
                claims.forEach(::startDevice)
                startStaleWatch()
            }
        }
    }

    @Synchronized
    fun stop() {
        startJob?.cancel()
        startJob = null
        clearReplay()
        val addresses = links.keys + advertTargets.keys + claims.value.map { it.address }
        links.values.forEach { it.stop() }
        links.clear()
        advertTargets.clear()
        stopAdvertScan()
        staleJob?.cancel()
        staleJob = null
        addresses.forEach { publish(it, emptyMap()) }
        _status.value = emptyMap()
    }

    /** Claims [address] as a [driverId] device (replacing any earlier claim of it) and starts it now, for immediate feedback. */
    suspend fun claim(rawAddress: String, driverId: String) = claimsMutex.withLock {
        val driver = SensorDrivers.byId(driverId) ?: return@withLock
        val address = rawAddress.uppercase() // ScanFilter and scan results use upper case
        val current = repository.claims.first()
        stopDevice(address)
        val others = current.filter { it.address != address }
        val label = uniqueLabel(driver.label, others.map { it.label }.toSet())
        val claim = ClaimedSensor(address, driverId, label)
        repository.save(others + claim)
        DebugFileLogger.i(TAG, "claimed ${shortAddress(address)} as ${driver.id} label=$label")
        startDevice(claim)
        startStaleWatch()
    }

    suspend fun forget(address: String) = claimsMutex.withLock {
        stopDevice(address)
        repository.save(repository.claims.first().filter { it.address != address })
    }

    @Synchronized
    private fun startDevice(claim: ClaimedSensor) {
        val driver = SensorDrivers.byId(claim.driverId) ?: return
        val spec = driver.gatt
        if (spec == null) {
            advertTargets[claim.address] = claim
            setState(claim.address, SensorState.SEARCHING)
            restartAdvertScan()
            return
        }
        links.remove(claim.address)?.stop()
        lateinit var link: GattSensorLink
        fun current() = links[claim.address] === link
        link = GattSensorLink(
            context, claim.address, spec, "${driver.id} ${claim.label} ${shortAddress(claim.address)}",
            onState = { state ->
                if (current()) {
                    setState(claim.address, state)
                    if (state != SensorState.CONNECTED) publish(claim.address, emptyMap())
                }
            },
            onPacket = { if (current()) handlePacket(claim, driver, it) },
        )
        links[claim.address] = link
        link.start()
    }

    @Synchronized
    private fun stopDevice(address: String) {
        links.remove(address)?.stop()
        if (advertTargets.remove(address) != null) restartAdvertScan()
        publish(address, emptyMap())
        _status.update { it - address }
    }

    private fun handlePacket(claim: ClaimedSensor, driver: SensorDriver, packet: ByteArray) {
        val readings = runCatching { driver.decode(packet) }.getOrNull()
        val now = clock()
        _status.update { all ->
            val old = all[claim.address] ?: Status()
            all + (claim.address to old.copy(
                state = if (readings != null) SensorState.RECEIVING else old.state.coerceAtLeast(SensorState.CONNECTED),
                lastPacketMillis = now,
                packets = old.packets + 1,
                unparsed = old.unparsed + if (readings == null) 1 else 0,
            ))
        }
        logPacket(claim, driver, packet, readings, now)
        if (readings != null) publish(claim.address, toValues(claim.label, readings, now))
    }

    private fun logPacket(claim: ClaimedSensor, driver: SensorDriver, packet: ByteArray, readings: List<SensorReading>?, now: Long) {
        val last = lastLogged[claim.address]
        val unparsedSoFar = unparsedLogged[claim.address] ?: 0
        val due = last == null || now - last >= LOG_INTERVAL_MILLIS
        val extraUnparsed = readings == null && unparsedSoFar < MAX_EXTRA_UNPARSED_LOGS
        if (!due && !extraUnparsed) return
        lastLogged[claim.address] = now
        if (readings == null) unparsedLogged[claim.address] = unparsedSoFar + 1
        DebugFileLogger.i(TAG, rxLine(driver.id, claim.label, claim.address, packet, readings))
    }

    // --- Replay -----------------------------------------------------------------------------

    /** A recorded `SENSOR RX` packet from a replayed log, decoded by the same driver as live. */
    fun replayPacket(driverId: String, label: String, packet: ByteArray) {
        // A corrupt logged line must not kill the replay - same protection as the live path.
        val readings = runCatching { SensorDrivers.byId(driverId)?.decode(packet) }.getOrNull() ?: return
        val source = "replay:$label"
        replaySources += source
        publish(source, toValues(label, readings, clock()))
    }

    fun clearReplay() {
        replaySources.forEach { publish(it, emptyMap()) }
        replaySources.clear()
    }

    // --- Advertisement scanning ---------------------------------------------------------------

    private val advertCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val claim = synchronized(this@SensorHub) { advertTargets[result.device.address] } ?: return
            val driver = SensorDrivers.byId(claim.driverId) ?: return
            val bytes = result.scanRecord?.bytes ?: return
            handlePacket(claim, driver, Advertisement(null, claim.address, result.rssi, bytes).raw)
        }

        override fun onScanFailed(errorCode: Int) {
            DebugFileLogger.w(TAG, "sensor scan failed: error $errorCode")
        }
    }

    /** One scan, filtered to the claimed addresses - filters also keep it running with the screen off. */
    private fun restartAdvertScan() {
        stopAdvertScan()
        if (advertTargets.isEmpty()) return
        val scanner = runCatching {
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.bluetoothLeScanner
        }.getOrNull() ?: return
        // ponytail: restarts on every advert claim change; Android throttles >5 starts per 30 s
        // (onScanFailed logs it). Debounce here if users ever claim many devices in a row.
        try {
            val filters = advertTargets.keys.map { ScanFilter.Builder().setDeviceAddress(it).build() }
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build()
            scanner.startScan(filters, settings, advertCallback)
            advertScan = advertCallback
            DebugFileLogger.i(TAG, "sensor scan started for ${advertTargets.values.joinToString { it.label }}")
        } catch (e: SecurityException) {
            DebugFileLogger.w(TAG, "no BLUETOOTH_SCAN permission for sensor scan: ${e.message}")
        } catch (e: IllegalArgumentException) {
            DebugFileLogger.w(TAG, "sensor scan not started, bad address: ${e.message}")
        }
    }

    private fun stopAdvertScan() {
        val callback = advertScan ?: return
        advertScan = null
        runCatching {
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.bluetoothLeScanner?.stopScan(callback)
        }
    }

    // --- Staleness ------------------------------------------------------------------------------

    /** A sensor that goes quiet blanks its tiles rather than freezing on its last value. */
    @Synchronized
    private fun startStaleWatch() {
        if (staleJob?.isActive == true) return
        staleJob = scope.launch {
            while (isActive) {
                delay(STALE_CHECK_MILLIS)
                val now = clock()
                _status.value.forEach { (address, status) ->
                    val last = status.lastPacketMillis ?: return@forEach
                    if (status.state == SensorState.RECEIVING && now - last > STALE_AFTER_MILLIS) {
                        DebugFileLogger.w(TAG, "${shortAddress(address)} silent for ${(now - last) / 1000}s - clearing its values")
                        publish(address, emptyMap())
                        setState(address, if (links.containsKey(address)) SensorState.CONNECTED else SensorState.SEARCHING)
                    }
                }
            }
        }
    }

    private fun setState(address: String, state: SensorState) =
        _status.update { it + (address to (it[address] ?: Status()).copy(state = state)) }

    companion object {
        private const val TAG = "SensorHub"
        private const val LOG_INTERVAL_MILLIS = 1_000L
        private const val MAX_EXTRA_UNPARSED_LOGS = 50
        private const val STALE_CHECK_MILLIS = 10_000L
        private const val STALE_AFTER_MILLIS = 60_000L

        fun toValues(label: String, readings: List<SensorReading>, now: Long): Map<String, DecodedValue> =
            readings.associate { r ->
                val name = "$label ${r.quantity}"
                name to DecodedValue(name, "$label ${r.short}", r.category, r.value, r.unit, now)
            }

        /** "BM6", then "BM6-2", "BM6-3"... - no spaces, so a `SENSOR RX` line splits on whitespace. */
        fun uniqueLabel(base: String, taken: Set<String>): String =
            generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base-$it" }.first { it !in taken }

        /** Last three octets only - enough to tell devices apart in a shared log. */
        fun shortAddress(address: String): String = "..:" + address.split(":").takeLast(3).joinToString(":")

        /** `SENSOR RX <driver> <label> <addr> <hex> -> <readings|UNPARSED>`; parsed back by ReplayObdTransport. */
        fun rxLine(driverId: String, label: String, address: String, packet: ByteArray, readings: List<SensorReading>?): String {
            val decoded = readings?.joinToString { "${it.quantity}=${"%.3f".format(it.value)}" } ?: "UNPARSED"
            return "$RX_MARKER$driverId $label ${shortAddress(address)} ${packet.toHex()} -> $decoded"
        }

        const val RX_MARKER = "SENSOR RX "
    }
}
