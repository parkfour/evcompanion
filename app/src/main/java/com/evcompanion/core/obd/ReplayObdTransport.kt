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
import com.evcompanion.core.sensors.SensorHub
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
 * drive at a desk, with no adapter or car needed.
 *
 * One replay clock, started at [connect] and running [speed] times real time, drives everything,
 * so OBD values, GPS position and sensor readings stay in step the way they were recorded:
 * - each OBD command is answered with the response recorded most recently before the clock's
 *   log time (logs without timestamps fall back to cycling through responses in order);
 * - "LOC:" GPS fixes go to [onLocationUpdated] at their recorded times;
 * - "SENSOR RX" packets go to [onSensorPacket] at their recorded times.
 * At the end of the log the clock loops back to the start, so a continuously-polling
 * PollingEngine never dead-ends on a finite capture. Log times are only HH:mm:ss.SSS, so a drive
 * crossing midnight is detected by the time jumping backwards.
 */
class ReplayObdTransport(
    logLines: List<String>,
    private val speed: Double = 1.0,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val clock: () -> Long = System::currentTimeMillis,
) : ObdTransport {

    private val _connectionState = MutableStateFlow<ObdConnectionState>(ObdConnectionState.Disconnected)
    override val connectionState: StateFlow<ObdConnectionState> = _connectionState.asStateFlow()

    private val times: List<Long?> = normalizedTimestamps(logLines)
    private val responses: Map<String, List<Recorded>> = parseLog(logLines, times)
    /** Commands whose every response has a time (and so can follow the clock); times only ever increase. */
    private val timedCommands: Set<String> = responses.filterValues { list -> list.all { it.time != null } }.keys
    private val nextIndex = mutableMapOf<String, Int>()
    private val sensorEvents: List<SensorEvent> = parseSensorEvents(logLines, times)
    private val logStart: Long? = times.firstOrNull { it != null }
    private val logEnd: Long? = times.lastOrNull { it != null }

    val recordedLocations: List<ReplayLocationPoint> = parseLocations(logLines)
    val isUsingRecordedLocations: Boolean get() = recordedLocations.isNotEmpty()
    private val timedLocations = recordedLocations.filter { it.timestampMillis != null }

    private val _simulatedLocation = MutableStateFlow<ReplayLocationPoint?>(null)
    val simulatedLocation: StateFlow<ReplayLocationPoint?> = _simulatedLocation.asStateFlow()

    var onLocationUpdated: ((Location) -> Unit)? = null
    var onDisconnected: (() -> Unit)? = null
    /** (driverId, label, packet) for each recorded sensor packet as the clock reaches it. */
    var onSensorPacket: ((String, String, ByteArray) -> Unit)? = null

    private var startedAt: Long? = null
    private var playbackJob: Job? = null
    private var lastPlaybackTime: Long? = null
    private var lastLocationIndex = -1

    override suspend fun connect(deviceAddress: String) {
        startedAt = clock()
        _connectionState.value = ObdConnectionState.Connected
        startPlayback()
    }

    override suspend fun disconnect() {
        stopPlayback()
        _connectionState.value = ObdConnectionState.Disconnected
    }

    // Playback state is touched by the playback coroutine, sendRaw and connect/disconnect.
    private val stateLock = Any()

    /** The log time the replay clock is at, looping over the log's span; null if the log has no timestamps. */
    fun logNow(): Long? = synchronized(stateLock) {
        val start = logStart ?: return null
        val end = logEnd ?: return null
        val began = startedAt ?: clock().also { startedAt = it }
        val elapsed = ((clock() - began) * speed).toLong()
        return start + elapsed % (end - start + 1)
    }

    fun startPlayback() {
        cancelPlayback()
        if (timedLocations.isEmpty() && sensorEvents.isEmpty()) return
        playbackJob = scope.launch {
            while (isActive) {
                advancePlayback()
                delay(PLAYBACK_TICK_MILLIS)
            }
        }
    }

    /** One playback step: moves GPS and fires sensor packets up to [logNow]. Public for tests. */
    fun advancePlayback() {
        val (location, packets) = synchronized(stateLock) {
            val now = logNow() ?: return
            val previous = lastPlaybackTime
            val wrapped = previous != null && now < previous
            lastPlaybackTime = now

            val locationIndex = timedLocations.indexOfLast { (it.timestampMillis ?: Long.MAX_VALUE) <= now }
            val location = timedLocations.getOrNull(locationIndex)?.takeIf { locationIndex != lastLocationIndex }
            lastLocationIndex = locationIndex

            val from = if (previous == null || wrapped) Long.MIN_VALUE else previous
            location to sensorEvents.filter { it.time > from && it.time <= now }
        }
        location?.let(::stepLocation) // callbacks outside the lock
        val sink = onSensorPacket ?: return
        packets.forEach { runCatching { sink(it.driverId, it.label, it.packet) } }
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

    fun stopPlayback() {
        cancelPlayback()
        onDisconnected?.invoke()
    }

    private fun cancelPlayback() = synchronized(stateLock) {
        playbackJob?.cancel()
        playbackJob = null
        lastPlaybackTime = null
        lastLocationIndex = -1
    }

    override suspend fun sendRaw(command: String): String {
        val key = command.uppercase()
        val recorded = responses[key]
        if (recorded.isNullOrEmpty()) {
            return if (key.startsWith("AT")) "OK" else "NO DATA"
        }
        val now = logNow()
        if (now == null || key !in timedCommands) {
            val index = synchronized(nextIndex) { nextIndex.getOrDefault(key, 0).also { nextIndex[key] = (it + 1) % recorded.size } }
            return recorded[index].response
        }
        // Latest response sent at or before `now`; before the first one, the first one.
        val found = recorded.binarySearchBy(now) { it.time }
        val index = if (found >= 0) found else (-found - 2).coerceAtLeast(0)
        return recorded[index].response
    }

    /** [time] is when the command was sent (log time, ms). */
    private class Recorded(val time: Long?, val response: String)

    private class SensorEvent(val time: Long, val driverId: String, val label: String, val packet: ByteArray)

    companion object {
        const val ADDRESS_PREFIX = "replay:"
        private const val PLAYBACK_TICK_MILLIS = 100L
        private const val DAY_MILLIS = 24 * 3_600_000L
        private val speedPrefix = Regex("""^(\d+(?:\.\d+)?)x:""")

        /** "replay:<path>" or "replay:4x:<path>" - the address the Connect screen's Replay button uses. */
        fun address(path: String, speed: Double = 1.0): String =
            if (speed == 1.0) "$ADDRESS_PREFIX$path" else "$ADDRESS_PREFIX${speed.toString().removeSuffix(".0")}x:$path"

        /** (path, speed) from an [address]. */
        fun parseAddress(address: String): Pair<String, Double> {
            val rest = address.removePrefix(ADDRESS_PREFIX)
            val match = speedPrefix.find(rest) ?: return rest to 1.0
            return rest.substring(match.range.last + 1) to match.groupValues[1].toDouble()
        }

        fun fromFile(file: File, speed: Double = 1.0): ReplayObdTransport = ReplayObdTransport(file.readLines(), speed)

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

        /** Each line's time of day, plus a day whenever it jumps back by more than 12 h (midnight). */
        fun normalizedTimestamps(lines: List<String>): List<Long?> {
            var dayOffset = 0L
            var previous: Long? = null
            return lines.map { line ->
                val t = parseTimestamp(line) ?: return@map null
                val prev = previous
                if (prev != null && t + dayOffset < prev - DAY_MILLIS / 2) dayOffset += DAY_MILLIS
                (t + dayOffset).also { previous = it }
            }
        }

        fun parseLocations(lines: List<String>): List<ReplayLocationPoint> {
            val times = normalizedTimestamps(lines)
            val points = mutableListOf<ReplayLocationPoint>()
            for ((i, line) in lines.withIndex()) {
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
                    points.add(ReplayLocationPoint(times[i], lat, lon, alt, speed, bearing, accuracy))
                }
            }
            return points
        }

        private fun parseLog(lines: List<String>, times: List<Long?>): Map<String, List<Recorded>> {
            val result = mutableMapOf<String, MutableList<Recorded>>()
            var pendingCommand: String? = null
            var pendingTime: Long? = null
            for ((i, line) in lines.withIndex()) {
                val txIdx = line.indexOf("TX: ")
                val rxIdx = line.indexOf("RX: ")
                when {
                    txIdx >= 0 -> {
                        pendingCommand = line.substring(txIdx + 4).trim().uppercase()
                        pendingTime = times[i]
                    }
                    rxIdx >= 0 -> {
                        val command = pendingCommand ?: continue
                        val response = line.substring(rxIdx + 4).unescapeLoggedLine()
                        result.getOrPut(command) { mutableListOf() }.add(Recorded(pendingTime, response))
                        pendingCommand = null
                    }
                }
            }
            return result
        }

        /** `... SENSOR RX <driver> <label> <addr> <hex> -> ...` lines (see SensorHub.rxLine). */
        private fun parseSensorEvents(lines: List<String>, times: List<Long?>): List<SensorEvent> =
            lines.withIndex().mapNotNull { (i, line) ->
                val time = times[i] ?: return@mapNotNull null
                val at = line.indexOf(SensorHub.RX_MARKER)
                if (at < 0) return@mapNotNull null
                val parts = line.substring(at + SensorHub.RX_MARKER.length).trim().split(" ")
                if (parts.size < 4) return@mapNotNull null
                val packet = runCatching { parts[3].chunked(2).map { it.toInt(16).toByte() }.toByteArray() }.getOrNull()
                    ?: return@mapNotNull null
                SensorEvent(time, parts[0], parts[1], packet)
            }
    }
}
