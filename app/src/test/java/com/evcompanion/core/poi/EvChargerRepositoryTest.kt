package com.evcompanion.core.poi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EvChargerRepositoryTest {

    @Test
    fun testHaversineDistanceCalculation() {
        // Same point -> 0 miles
        val d0 = EvChargerRepository.calculateDistanceMiles(33.7490, -84.3880, 33.7490, -84.3880)
        assertEquals(0.0, d0, 0.001)

        // Atlanta to New York City (~745 miles)
        val dAtlNyc = EvChargerRepository.calculateDistanceMiles(33.7490, -84.3880, 40.7128, -74.0060)
        assertTrue("Distance should be approx 745 miles, was $dAtlNyc", dAtlNyc in 730.0..760.0)

        // Local displacement (~0.02 deg lat is approx 1.38 miles)
        val dLocal = EvChargerRepository.calculateDistanceMiles(33.7490, -84.3880, 33.7690, -84.3880)
        assertTrue("Local distance should be ~1.38 miles, was $dLocal", dLocal in 1.3..1.5)
    }

    @Test
    fun testFilterChargers_normalSoC_showsAllSortedByDistance() {
        val chargers = listOf(
            EvCharger("1", "Level 2 Charger", "City Hall", 33.75, -84.38, maxPowerKw = 11, distanceMiles = 1.2),
            EvCharger("2", "50 kW DC Fast", "Market", 33.76, -84.37, maxPowerKw = 50, distanceMiles = 2.5),
            EvCharger("3", "150 kW EVgo", "Mall", 33.77, -84.36, maxPowerKw = 150, distanceMiles = 3.1),
            EvCharger("4", "350 kW Electrify America", "Highway Plaza", 33.78, -84.35, maxPowerKw = 350, distanceMiles = 4.0),
        )

        // SoC is 65% (above default 30% threshold)
        val result = EvChargerRepository.filterChargers(
            chargers = chargers,
            currentSocPercent = 65.0,
            socThresholdPercent = 30,
            minPowerKw = 100,
            limit = 4
        )

        assertFalse(result.isSmartFilterActive)
        assertEquals("NEARBY CHARGERS", result.title)
        assertEquals(4, result.chargers.size)
        // Verified sorted by distance ascending
        assertEquals("1", result.chargers[0].id)
        assertEquals("2", result.chargers[1].id)
        assertEquals("3", result.chargers[2].id)
        assertEquals("4", result.chargers[3].id)
    }

    @Test
    fun testFilterChargers_lowSoC_filtersToFastChargersOnly() {
        val chargers = listOf(
            EvCharger("1", "Level 2 Charger", "City Hall", 33.75, -84.38, maxPowerKw = 11, distanceMiles = 0.5),
            EvCharger("2", "50 kW DC Fast", "Market", 33.76, -84.37, maxPowerKw = 50, distanceMiles = 1.0),
            EvCharger("3", "150 kW EVgo", "Mall", 33.77, -84.36, maxPowerKw = 150, distanceMiles = 2.2),
            EvCharger("4", "350 kW Electrify America", "Highway Plaza", 33.78, -84.35, maxPowerKw = 350, distanceMiles = 3.5),
        )

        // Battery is at 24% (< 30% default threshold)
        val result = EvChargerRepository.filterChargers(
            chargers = chargers,
            currentSocPercent = 24.0,
            socThresholdPercent = 30,
            minPowerKw = 100,
            limit = 4
        )

        assertTrue(result.isSmartFilterActive)
        assertEquals("DC FAST CHARGERS (≥100 kW)", result.title)
        assertEquals("Low SoC (<30%) Auto-Filter", result.subtitle)

        // 11 kW and 50 kW should be excluded! Only 150 kW and 350 kW remain
        assertEquals(2, result.chargers.size)
        assertEquals("3", result.chargers[0].id)
        assertEquals("4", result.chargers[1].id)
    }

    @Test
    fun testFilterChargers_customThresholdAndKw() {
        val chargers = listOf(
            EvCharger("1", "100 kW Station", "Depot", 33.75, -84.38, maxPowerKw = 100, distanceMiles = 1.0),
            EvCharger("2", "150 kW EVgo", "Plaza", 33.76, -84.37, maxPowerKw = 150, distanceMiles = 2.0),
            EvCharger("3", "250 kW Supercharger", "Target", 33.77, -84.36, maxPowerKw = 250, distanceMiles = 3.0),
        )

        // Custom settings: threshold 45%, minPower 150 kW. Vehicle SoC is 40%.
        val result = EvChargerRepository.filterChargers(
            chargers = chargers,
            currentSocPercent = 40.0,
            socThresholdPercent = 45,
            minPowerKw = 150,
            limit = 4
        )

        assertTrue(result.isSmartFilterActive)
        assertEquals("DC FAST CHARGERS (≥150 kW)", result.title)
        assertEquals("Low SoC (<45%) Auto-Filter", result.subtitle)

        // 100 kW station should be excluded
        assertEquals(2, result.chargers.size)
        assertEquals("2", result.chargers[0].id)
        assertEquals("3", result.chargers[1].id)
    }

    @Test
    fun testFilterChargers_nullSoc_behavesAsNormal() {
        val chargers = listOf(
            EvCharger("1", "Level 2", "Library", 33.75, -84.38, maxPowerKw = 11, distanceMiles = 1.0),
            EvCharger("2", "150 kW", "Mall", 33.76, -84.37, maxPowerKw = 150, distanceMiles = 2.0),
        )

        val result = EvChargerRepository.filterChargers(
            chargers = chargers,
            currentSocPercent = null,
            socThresholdPercent = 30,
            minPowerKw = 100,
            limit = 4
        )

        assertFalse(result.isSmartFilterActive)
        assertEquals("NEARBY CHARGERS", result.title)
        assertEquals(2, result.chargers.size)
    }

    @Test
    fun parseNrelJson_readsPowerPlugsNetworkAndSkipsBadEntries() {
        // Shape of a real developer.nlr.gov alt-fuel-stations/v1/nearest.json response (trimmed).
        val json = """{"total_results":4,"fuel_stations":[
            {"id":318791,"station_name":"Whelch Dr","street_address":"8603 Whelch Drive","city":"Panama City Beach",
             "latitude":30.182,"longitude":-85.781,"ev_network":"ChargePoint Network","ev_level2_evse_num":2,"ev_dc_fast_num":null,
             "ev_charging_units":[{"connectors":{"J1772":{"power_kw":7.2,"port_count":2},"CHADEMO":{"power_kw":null,"port_count":0}}}]},
            {"id":2,"station_name":"Fast site","latitude":30.30,"longitude":-85.80,"ev_dc_fast_num":4,"ev_level2_evse_num":2,
             "ev_charging_units":[{"connectors":{"J1772COMBO":{"power_kw":50.0}}},{"connectors":{"J1772COMBO":{"power_kw":250.0}}}]},
            {"id":3,"station_name":"","latitude":30.171,"longitude":-85.80},
            {"id":4,"station_name":"no coordinates"}
        ]}"""

        val parsed = EvChargerRepository.parseNrelJson(json, 30.17, -85.80)

        assertEquals(listOf("3", "318791", "2"), parsed.map { it.id }) // nearest first, ID 4 skipped
        val cp = parsed.first { it.id == "318791" }
        assertEquals("ChargePoint", cp.network)
        assertEquals("8603 Whelch Drive, Panama City Beach", cp.address)
        assertEquals(7, cp.maxPowerKw)  // max over connectors, null power ignored
        assertEquals(2, cp.plugCount)
        val fast = parsed.first { it.id == "2" }
        assertEquals(250, fast.maxPowerKw)
        assertEquals(6, fast.plugCount) // DC fast + level 2
        val bare = parsed.first { it.id == "3" }
        assertEquals("EV Charger", bare.name)
        assertEquals(0, bare.maxPowerKw) // unknown, not guessed
        assertTrue(EvChargerRepository.filterChargers(parsed, 10.0, 30, 100).chargers.map { it.id } == listOf("2"))
    }

    @Test
    fun parseOpenChargeMapJson_readsPowerPlugsOperatorAndSkipsBadEntries() {
        // Shape of a real api.openchargemap.io /v3/poi response (compact=false, verbose=false).
        val json = """[
            {"ID":318791,"OperatorInfo":{"Title":"ChargePoint"},"NumberOfPoints":null,
             "AddressInfo":{"Title":"Whelch Dr","AddressLine1":"8603 Whelch Drive","Town":"Panama City Beach","Latitude":30.182,"Longitude":-85.781},
             "Connections":[{"PowerKW":3.7,"Quantity":2},{"PowerKW":7.2}]},
            {"ID":2,"AddressInfo":{"Title":"Fast site","Latitude":30.30,"Longitude":-85.80},
             "Connections":[{"PowerKW":50.0,"Quantity":1},{"PowerKW":250.0,"Quantity":4}],"NumberOfPoints":6},
            {"ID":3,"AddressInfo":{"Latitude":30.171,"Longitude":-85.80},"Connections":[]},
            {"ID":4,"AddressInfo":{"Title":"no coordinates"}}
        ]"""

        val parsed = EvChargerRepository.parseOpenChargeMapJson(json, 30.17, -85.80)

        assertEquals(listOf("3", "318791", "2"), parsed.map { it.id }) // nearest first, ID 4 skipped
        val cp = parsed.first { it.id == "318791" }
        assertEquals("ChargePoint", cp.network)
        assertEquals("8603 Whelch Drive, Panama City Beach", cp.address)
        assertEquals(7, cp.maxPowerKw)  // max over connections
        assertEquals(3, cp.plugCount)   // NumberOfPoints missing -> sum of Quantity (2 + default 1)
        val fast = parsed.first { it.id == "2" }
        assertEquals(250, fast.maxPowerKw)
        assertEquals(6, fast.plugCount)
        val bare = parsed.first { it.id == "3" }
        assertEquals("EV Charger", bare.name)
        assertEquals(0, bare.maxPowerKw) // unknown, not guessed
        assertTrue(EvChargerRepository.filterChargers(parsed, 10.0, 30, 100).chargers.map { it.id } == listOf("2"))
    }

    @Test
    fun normalizeNetworkName_mapsCodesAndOmitsUnknowns() {
        assertEquals("Stay-N-Charge", EvChargerRepository.normalizeNetworkName("STAY_N_CHARGE"))
        assertEquals("FPL EVolution", EvChargerRepository.normalizeNetworkName("FPLEV"))
        assertEquals("ChargePoint", EvChargerRepository.normalizeNetworkName("ChargePoint Network"))
        assertEquals("Electrify America", EvChargerRepository.normalizeNetworkName("ELECTRIFY_AMERICA"))
        assertEquals("Custom Fast Network", EvChargerRepository.normalizeNetworkName("CUSTOM_FAST_NETWORK"))
        assertEquals(null, EvChargerRepository.normalizeNetworkName("(Unknown Operator)"))
        assertEquals(null, EvChargerRepository.normalizeNetworkName("Non-Networked"))
        assertEquals(null, EvChargerRepository.normalizeNetworkName("Unknown"))
        assertEquals(null, EvChargerRepository.normalizeNetworkName("  "))
    }
}
