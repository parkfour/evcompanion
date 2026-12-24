package com.evcompanion.core.poi

import com.evcompanion.core.poi.GasStation.Fuel
import com.evcompanion.core.vehicle.VehicleProfile.FuelType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class GasStationTest {

    private val response = """{"version":0.6,"elements":[
      {"type":"node","id":1,"lat":30.20,"lon":-85.60,"tags":{"amenity":"fuel","brand":"Shell","name":"Shell #12",
        "addr:housenumber":"12","addr:street":"Main St","addr:city":"Lynn Haven","fuel:octane_87":"yes","fuel:diesel":"yes"}},
      {"type":"way","id":2,"center":{"lat":30.21,"lon":-85.60},"tags":{"amenity":"fuel","name":"Corner Gas","fuel:diesel":"no"}},
      {"type":"node","id":3,"lat":30.22,"lon":-85.60,"tags":{"amenity":"fuel"}},
      {"type":"node","id":4,"lat":30.20,"lon":-85.61,"tags":{"amenity":"fuel","access":"private"}},
      {"type":"node","id":5,"lat":30.23,"lon":-85.60,"tags":{"amenity":"fuel","name":"Propane Depot","fuel:lpg":"yes"}},
      {"type":"way","id":6,"tags":{"amenity":"fuel","name":"No position"}}
    ]}"""

    @Test
    fun `parses nodes and ways, skipping private and unplaced ones`() {
        val stations = OverpassClient.parse(response)
        assertEquals(listOf("Shell", "Corner Gas", "Gas station", "Propane Depot"), stations.map { it.name })
        assertEquals("12 Main St, Lynn Haven", stations[0].address)
        assertEquals(setOf(Fuel.GASOLINE, Fuel.DIESEL), stations[0].fuels)
        assertEquals(30.21, stations[1].latitude, 0.0)
    }

    @Test
    fun `only stations known not to sell the fuel are ruled out`() {
        val (shell, noDiesel, untagged, propane) = OverpassClient.parse(response)
        assertTrue(shell.surelyServes(FuelType.DIESEL))
        assertFalse(noDiesel.mayServe(FuelType.DIESEL))
        assertTrue(noDiesel.mayServe(FuelType.GASOLINE))
        assertTrue(untagged.mayServe(FuelType.DIESEL))
        assertFalse(untagged.surelyServes(FuelType.DIESEL))
        assertFalse(propane.mayServe(FuelType.GASOLINE))
    }

    @Test
    fun `an error page or error remark is a failure, not an empty area`() {
        assertThrows(IOException::class.java) { OverpassClient.parse("<html>busy</html>") }
        assertThrows(IOException::class.java) {
            OverpassClient.parse("""{"elements":[],"remark":"runtime error: Query timed out"}""")
        }
        assertTrue(OverpassClient.parse("""{"elements":[]}""").isEmpty())
    }

    @Test
    fun `falls back to the next server and then stays with it`() = runBlocking {
        val asked = mutableListOf<String>()
        val client = OverpassClient { url, _ ->
            asked += url
            if (url == OverpassClient.SERVERS[0]) throw IOException("HTTP 504")
            if (url == OverpassClient.SERVERS[1]) "<html>rate limited</html>" else response
        }
        client.fetch(30.2, -85.6)
        client.fetch(30.2, -85.6)
        assertEquals(OverpassClient.SERVERS + OverpassClient.SERVERS[2], asked)
    }

    @Test
    fun `every server down is an error`() {
        val client = OverpassClient { _, _ -> throw IOException("HTTP 429") }
        assertThrows(IOException::class.java) { runBlocking { client.fetch(30.2, -85.6) } }
    }

    @Test
    fun `looks further where stations are sparse, and sends a rounded position`() = runBlocking {
        val queries = mutableListOf<String>()
        val client = OverpassClient { _, query ->
            queries += query
            if (queries.size == 1) """{"elements":[]}""" else response
        }
        client.fetch(30.123456, -85.654321)
        assertEquals(2, queries.size)
        assertTrue(queries[0], queries[0].contains("(around:8000,30.123,-85.654)"))
        assertTrue(queries[1], queries[1].contains("(around:40000,30.123,-85.654)"))
    }

    @Test
    fun `lists nearest first, follows the car, and reuses the saved answer`() = runBlocking {
        val cache = File.createTempFile("stations", ".json").apply { delete() }
        val lookups = AtomicInteger()
        val client = OverpassClient { _, _ -> lookups.incrementAndGet(); response }
        val here = MutableStateFlow<Pair<Double, Double>?>(null)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            withTimeout(10_000) {
                val repo = GasStationRepository(here, cache, scope, client)
                here.value = 30.199 to -85.60
                assertEquals("Shell", repo.nearby.first { it.isNotEmpty() }.first().name)
                here.value = 30.221 to -85.60 // 1.5 mi on: same answer, new order
                assertEquals("Gas station", repo.nearby.first { it.first().name != "Shell" }.first().name)
                assertEquals(1, lookups.get())
                while (!cache.exists() || cache.length() == 0L) kotlinx.coroutines.delay(10)

                val restarted = GasStationRepository(here, cache, scope, OverpassClient { _, _ -> throw IOException("offline") })
                assertEquals(4, restarted.nearby.first { it.isNotEmpty() }.size)
            }
        } finally {
            scope.cancel()
            cache.delete()
        }
    }
}
