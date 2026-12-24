package com.evcompanion.core.poi

import com.evcompanion.BuildConfig
import com.evcompanion.core.debug.DebugFileLogger
import com.evcompanion.core.poi.GasStation.Fuel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/**
 * Finds fuel stations through Overpass, OpenStreetMap's public query servers. They are free,
 * shared and often busy, so each server is tried in turn, starting with the last one that worked.
 */
internal class OverpassClient(private val post: (url: String, query: String) -> String = ::httpPost) {

    private var preferred = 0

    /** The raw response covering [latitude], [longitude]. Throws [IOException] when no server answers. */
    suspend fun fetch(latitude: Double, longitude: Double): String {
        val near = request(query(latitude, longitude, NEAR_RADIUS_METERS))
        // Rural: look further. Not from the start, because a city would return thousands.
        return if (parse(near).size >= ENOUGH_STATIONS) near else request(query(latitude, longitude, FAR_RADIUS_METERS))
    }

    private suspend fun request(query: String): String {
        var lastError: IOException? = null
        for (i in SERVERS.indices) {
            currentCoroutineContext().ensureActive()
            val index = (preferred + i) % SERVERS.size
            try {
                val body = post(SERVERS[index], query)
                parse(body) // a busy server can answer 200 with an error page or an error remark
                preferred = index
                return body
            } catch (e: IOException) {
                DebugFileLogger.w("Overpass", "${SERVERS[index]} failed: ${e.message}")
                lastError = e
            }
        }
        throw IOException("No Overpass server answered: ${lastError?.message}", lastError)
    }

    companion object {
        internal val SERVERS = listOf(
            "https://overpass-api.de/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter",
            "https://overpass.private.coffee/api/interpreter",
        )
        private const val NEAR_RADIUS_METERS = 8_000
        private const val FAR_RADIUS_METERS = 40_000
        private const val ENOUGH_STATIONS = 3
        private const val MAX_RESPONSE_CHARS = 4_000_000
        private val GASOLINE_TAG = Regex("fuel:(octane_\\d+|e5|e10|e85|1_25|1_50|gasoline)")
        private val DIESEL_TAG = Regex("fuel:(diesel|HGV_diesel|GTL_diesel|taxfree_diesel)", RegexOption.IGNORE_CASE)

        /** Three decimals is about 100 m: close enough for a search, without sending an exact position. */
        internal fun query(latitude: Double, longitude: Double, radiusMeters: Int): String =
            "[out:json][timeout:15];nwr[\"amenity\"=\"fuel\"](around:$radiusMeters,%.3f,%.3f);out center;"
                .format(Locale.US, latitude, longitude)

        /** Overpass JSON to stations; unusable entries are skipped. Throws [IOException] if it isn't a result. */
        @Throws(IOException::class)
        internal fun parse(body: String): List<GasStation> {
            val json = try {
                JSONObject(body)
            } catch (e: JSONException) {
                throw IOException("not JSON", e)
            }
            val elements = json.optJSONArray("elements") ?: throw IOException("no elements")
            val remark = json.optString("remark")
            if (remark.contains("error", ignoreCase = true)) throw IOException(remark.take(120))
            return (0 until elements.length()).mapNotNull { i -> elements.optJSONObject(i)?.let(::station) }
        }

        private fun station(element: JSONObject): GasStation? {
            val tags = element.optJSONObject("tags") ?: return null
            if (tags.optString("access") in setOf("private", "no")) return null
            val at = element.optJSONObject("center") ?: element // ways and relations carry a center
            val lat = at.optDouble("lat")
            val lon = at.optDouble("lon")
            if (lat.isNaN() || lon.isNaN()) return null
            fun text(vararg keys: String) = keys.firstNotNullOfOrNull { k -> tags.optString(k).trim().ifEmpty { null } }

            val fuelTags = tags.keys().asSequence().filter { it.startsWith("fuel:") }.toList()
            fun fuelsTagged(vararg values: String) = fuelTags.filter { tags.optString(it) in values }.map(::fuelOf).toSet()
            val sold = fuelsTagged("yes")
            return GasStation(
                id = "${element.optString("type")}/${element.optString("id")}",
                name = text("brand", "name", "operator") ?: "Gas station",
                address = listOfNotNull(
                    listOfNotNull(text("addr:housenumber"), text("addr:street")).joinToString(" ").ifEmpty { null },
                    text("addr:city"),
                ).joinToString(", "),
                latitude = lat,
                longitude = lon,
                fuels = sold,
                notSold = fuelsTagged("no") - sold,
            )
        }

        private fun fuelOf(tag: String): Fuel = when {
            GASOLINE_TAG.matches(tag) -> Fuel.GASOLINE
            DIESEL_TAG.matches(tag) -> Fuel.DIESEL
            else -> Fuel.OTHER
        }

        private fun httpPost(url: String, query: String): String {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 20_000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                setRequestProperty("User-Agent", "CarCompanion/${BuildConfig.VERSION_NAME} (Android Auto)")
            }
            try {
                conn.outputStream.use { it.write("data=${URLEncoder.encode(query, "UTF-8")}".toByteArray()) }
                if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode}")
                return conn.inputStream.bufferedReader().use { reader ->
                    val text = StringBuilder()
                    val buffer = CharArray(16_384)
                    while (true) {
                        val n = reader.read(buffer)
                        if (n < 0) break
                        text.append(buffer, 0, n)
                        if (text.length > MAX_RESPONSE_CHARS) throw IOException("response too large")
                    }
                    text.toString()
                }
            } finally {
                conn.disconnect()
            }
        }
    }
}
