package com.evcompanion.core.obd

import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/** A recorded GPS position point parsed from a debug capture file or synthesized for replay. */
data class ReplayLocationPoint(
    val timestampMillis: Long? = null,
    val latitude: Double,
    val longitude: Double,
    val altitude: Double = 0.0,
    val speed: Float = 0f,
    val bearing: Float = 0f,
    val accuracy: Float = 5f,
) {
    fun toAndroidLocation(): Location = Location(LocationManager.GPS_PROVIDER).apply {
        latitude = this@ReplayLocationPoint.latitude
        longitude = this@ReplayLocationPoint.longitude
        altitude = this@ReplayLocationPoint.altitude
        speed = this@ReplayLocationPoint.speed
        bearing = this@ReplayLocationPoint.bearing
        accuracy = this@ReplayLocationPoint.accuracy
        time = System.currentTimeMillis()
        try {
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        } catch (_: Throwable) {
            // Unstubbed in pure JVM unit tests
        }
    }
}

/**
 * Replays a previously captured obd_debug_*.txt log (see DebugFileLogger) instead of talking to
 * real hardware - lets the whole app (dashboard, graphs, every screen) run against a real past
 * drive at a desk, with no adapter or car needed. Each command is answered with that command's
 * recorded responses in the order they originally occurred, cycling back to the first once
 * exhausted so a continuously-polling PollingEngine never dead-ends on a finite capture.
 *
 * In addition to OBD telemetry, parses recorded GPS locations ("LOC: lat,lon...") and replays
 * vehicle movement in real-time, feeding location updates to [VehicleLocationProvider].
 */
class ReplayObdTransport(
    logLines: List<String>,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) : ObdTransport {

    private val _connectionState = MutableStateFlow<ObdConnectionState>(ObdConnectionState.Disconnected)
    override val connectionState: StateFlow<ObdConnectionState> = _connectionState.asStateFlow()

    private val responses: Map<String, List<String>> = parseLog(logLines)
    private val nextIndex = mutableMapOf<String, Int>()

    val recordedLocations: List<ReplayLocationPoint> = parseLocations(logLines)
    val isUsingRecordedLocations: Boolean get() = recordedLocations.isNotEmpty()

    private val _simulatedLocation = MutableStateFlow<ReplayLocationPoint?>(null)
    val simulatedLocation: StateFlow<ReplayLocationPoint?> = _simulatedLocation.asStateFlow()

    var onLocationUpdated: ((Location) -> Unit)? = null
    var onDisconnected: (() -> Unit)? = null

    private var playbackJob: Job? = null

    override suspend fun connect(deviceAddress: String) {
        _connectionState.value = ObdConnectionState.Connected
        startLocationPlayback()
    }

    override suspend fun disconnect() {
        stopLocationPlayback()
        _connectionState.value = ObdConnectionState.Disconnected
    }

    fun startLocationPlayback() {
        stopLocationPlayback()
        // Old captures have no LOC lines: leave the real phone location alone rather than inventing a route.
        val points = recordedLocations
        if (points.isEmpty()) return

        playbackJob = scope.launch {
            var index = 0
            while (isActive) {
                val current = points[index]
                val nextIdx = (index + 1) % points.size
                val next = points[nextIdx]
                val delayMs = if (current.timestampMillis != null && next.timestampMillis != null) {
                    val d = next.timestampMillis - current.timestampMillis
                    if (d in 100..15_000) d else 1000L
                } else {
                    1000L
                }

                stepLocation(current)

                index = nextIdx
                delay(delayMs)
            }
        }
    }

    fun stepLocation(point: ReplayLocationPoint) {
        _simulatedLocation.value = point
        try {
            val loc = point.toAndroidLocation()
            onLocationUpdated?.invoke(loc)
        } catch (_: Throwable) {
            // Ignore in pure unit test environments without Android framework implementations
        }
    }

    fun stopLocationPlayback() {
        playbackJob?.cancel()
        playbackJob = null
        onDisconnected?.invoke()
    }

    override suspend fun sendRaw(command: String): String {
        val key = command.uppercase()
        val recorded = responses[key]
        if (recorded.isNullOrEmpty()) {
            return if (key.startsWith("AT")) "OK" else "NO DATA"
        }
        val index = nextIndex.getOrDefault(key, 0)
        nextIndex[key] = (index + 1) % recorded.size
        return recorded[index]
    }

    companion object {
        const val ADDRESS_PREFIX = "replay:"

        fun fromFile(file: File): ReplayObdTransport = ReplayObdTransport(file.readLines())

        /** Reverses the TX/RX escaping DebugFileLogger applies when writing a log line. */
        private fun String.unescapeLoggedLine(): String = replace("\\r", "\r").replace("\\n", "\n")

        private val timeRegex = Regex("""^(\d{2}):(\d{2}):(\d{2})\.(\d{3})""")

        fun parseTimestamp(line: String): Long? {
            val match = timeRegex.find(line.trim()) ?: return null
            val h = match.groupValues[1].toLong()
            val m = match.groupValues[2].toLong()
            val s = match.groupValues[3].toLong()
            val ms = match.groupValues[4].toLong()
            return h * 3_600_000L + m * 60_000L + s * 1000L + ms
        }

        fun parseLocations(lines: List<String>): List<ReplayLocationPoint> {
            val points = mutableListOf<ReplayLocationPoint>()
            for (line in lines) {
                val locIdx = line.indexOf("LOC: ")
                if (locIdx < 0) continue
                val payload = line.substring(locIdx + 5).trim()
                val parts = payload.split(",").map { it.trim() }
                if (parts.size >= 2) {
                    val lat = parts[0].toDoubleOrNull() ?: continue
                    val lon = parts[1].toDoubleOrNull() ?: continue
                    val alt = parts.getOrNull(2)?.toDoubleOrNull() ?: 0.0
                    val speed = parts.getOrNull(3)?.toFloatOrNull() ?: 0f
                    val bearing = parts.getOrNull(4)?.toFloatOrNull() ?: 0f
                    val accuracy = parts.getOrNull(5)?.toFloatOrNull() ?: 5f
                    val ts = parseTimestamp(line)
                    points.add(ReplayLocationPoint(ts, lat, lon, alt, speed, bearing, accuracy))
                }
            }
            return points
        }

        private fun parseLog(lines: List<String>): Map<String, List<String>> {
            val result = mutableMapOf<String, MutableList<String>>()
            var pendingCommand: String? = null
            for (line in lines) {
                val txIdx = line.indexOf("TX: ")
                val rxIdx = line.indexOf("RX: ")
                when {
                    txIdx >= 0 -> pendingCommand = line.substring(txIdx + 4).trim().uppercase()
                    rxIdx >= 0 -> {
                        val command = pendingCommand ?: continue
                        val response = line.substring(rxIdx + 4).unescapeLoggedLine()
                        result.getOrPut(command) { mutableListOf() }.add(response)
                        pendingCommand = null
                    }
                }
            }
            return result
        }
    }
}
