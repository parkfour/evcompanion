package com.evcompanion.core.poi

import com.evcompanion.core.debug.DebugFileLogger
import com.evcompanion.core.poi.EvChargerRepository.Companion.calculateDistanceMiles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * Fuel stations around the car, nearest first. Asks again only after a couple of miles and keeps
 * the last answer on disk: Overpass is a free shared service, and stations rarely move.
 *
 * @param locations (latitude, longitude); null while unknown or while the car isn't a combustion one.
 */
internal class GasStationRepository(
    locations: Flow<Pair<Double, Double>?>,
    private val cacheFile: File,
    private val scope: CoroutineScope,
    private val client: OverpassClient = OverpassClient(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** One answer, and where and when it was asked for. */
    private class Area(val latitude: Double, val longitude: Double, val fetchedAt: Long, val stations: List<GasStation>)

    private val area = MutableStateFlow<Area?>(null)
    private val _nearby = MutableStateFlow<List<GasStation>>(emptyList())
    val nearby: StateFlow<List<GasStation>> = _nearby.asStateFlow()

    private val _lookupFailed = MutableStateFlow(false)
    /** The last lookup got no answer, so an empty [nearby] doesn't mean there are none. */
    val lookupFailed: StateFlow<Boolean> = _lookupFailed.asStateFlow()

    private var fetchJob: Job? = null
    private var failures = 0
    private var retryAt = 0L

    init {
        scope.launch(Dispatchers.IO) {
            area.value = readCache()
            combine(locations.filterNotNull(), area, ::Pair).collect { (here, known) ->
                val (lat, lon) = here
                val usable = known?.takeIf { calculateDistanceMiles(it.latitude, it.longitude, lat, lon) <= MAX_USABLE_MILES }
                _nearby.value = usable?.stations.orEmpty()
                    .map { it.copy(distanceMiles = calculateDistanceMiles(lat, lon, it.latitude, it.longitude)) }
                    .sortedBy { it.distanceMiles }
                val fresh = known != null && now() - known.fetchedAt < MAX_AGE_MILLIS &&
                    calculateDistanceMiles(known.latitude, known.longitude, lat, lon) <= REFETCH_MILES
                if (!fresh) fetch(lat, lon)
            }
        }
    }

    private fun fetch(lat: Double, lon: Double) {
        if (fetchJob?.isActive == true || now() < retryAt) return
        fetchJob = scope.launch(Dispatchers.IO) {
            try {
                val body = client.fetch(lat, lon)
                val found = Area(lat, lon, now(), OverpassClient.parse(body))
                failures = 0
                _lookupFailed.value = false
                area.value = found
                DebugFileLogger.i(TAG, "${found.stations.size} gas stations")
                writeCache(found, body)
            } catch (e: IOException) {
                failures++
                _lookupFailed.value = true
                val wait = (FIRST_RETRY_MILLIS shl (failures - 1).coerceAtMost(4)).coerceAtMost(MAX_RETRY_MILLIS)
                retryAt = now() + wait
                DebugFileLogger.w(TAG, "Gas station lookup failed (${e.message}), next try in ${wait / 1000}s")
            }
        }
    }

    private fun readCache(): Area? = try {
        if (!cacheFile.exists()) null else JSONObject(cacheFile.readText()).let {
            Area(it.getDouble("lat"), it.getDouble("lon"), it.getLong("at"), OverpassClient.parse(it.getString("body")))
        }
    } catch (e: IOException) {
        DebugFileLogger.w(TAG, "Unreadable gas station cache: ${e.message}")
        null
    } catch (e: JSONException) {
        DebugFileLogger.w(TAG, "Damaged gas station cache: ${e.message}")
        null
    }

    private fun writeCache(area: Area, body: String) {
        try {
            cacheFile.writeText(
                JSONObject().put("lat", area.latitude).put("lon", area.longitude).put("at", area.fetchedAt).put("body", body).toString(),
            )
        } catch (e: IOException) {
            DebugFileLogger.w(TAG, "Couldn't save the gas stations: ${e.message}")
        }
    }

    private companion object {
        const val TAG = "GasStationRepo"
        const val REFETCH_MILES = 2.0
        /** Beyond the nearest search radius (5 mi) an old answer lists nothing useful. */
        const val MAX_USABLE_MILES = 20.0
        const val MAX_AGE_MILLIS = 7 * 24 * 60 * 60 * 1000L
        const val FIRST_RETRY_MILLIS = 60_000L
        const val MAX_RETRY_MILLIS = 15 * 60_000L
    }
}
