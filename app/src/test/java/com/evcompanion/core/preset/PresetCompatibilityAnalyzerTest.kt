package com.evcompanion.core.preset

import com.evcompanion.core.dashboard.DashboardConfigParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PresetCompatibilityAnalyzerTest {

    private fun loadPreset(assetFileName: String): Preset {
        val file = File("src/main/assets/presets/$assetFileName")
        assertTrue("Preset file $assetFileName must exist", file.exists())
        val result = TorquePresetParser.parse(file.readText())
        assertTrue("Preset $assetFileName must have rows", result.rows.isNotEmpty())
        return Preset(assetFileName.removeSuffix(".csv"), assetFileName, result.rows)
    }

    private fun loadDashboard(assetFileName: String) =
        assertNotNull(DashboardConfigParser.parse(File("src/main/assets/dashboards/$assetFileName").readText()).config)
            .let { DashboardConfigParser.parse(File("src/main/assets/dashboards/$assetFileName").readText()).config!! }

    @Test
    fun `all bundled CSV presets parse cleanly with usable PIDs`() {
        val presetsDir = File("src/main/assets/presets")
        assertTrue(presetsDir.exists())
        val csvFiles = presetsDir.listFiles { f -> f.extension == "csv" }?.toList().orEmpty()
        assertTrue("Expected at least 11 preset CSVs, got ${csvFiles.size}", csvFiles.size >= 11)

        csvFiles.forEach { file ->
            val result = TorquePresetParser.parse(file.readText())
            assertTrue("Preset ${file.name} should yield PID rows", result.rows.isNotEmpty())
        }
    }

    @Test
    fun `all bundled JSON dashboards parse successfully`() {
        val dashboardsDir = File("src/main/assets/dashboards")
        assertTrue(dashboardsDir.exists())
        val jsonFiles = dashboardsDir.listFiles { f -> f.extension == "json" }?.toList().orEmpty()
        assertTrue("Expected at least 6 dashboard JSONs, got ${jsonFiles.size}", jsonFiles.size >= 6)

        jsonFiles.forEach { file ->
            val result = DashboardConfigParser.parse(file.readText())
            assertNotNull("Dashboard ${file.name} must parse into a non-null config", result.config)
            assertTrue("Dashboard ${file.name} must have pages", result.config!!.pages.isNotEmpty())
        }
    }

    @Test
    fun `IONIQ 5 preset has 100 percent full compatibility with default dashboard`() {
        val preset = loadPreset("ioniq5_awd_77kwh.csv")
        val dashboard = loadDashboard("default.json")

        val report = PresetCompatibilityAnalyzer.analyze(preset, dashboard)

        assertTrue(report.isFullyCompatible)
        assertEquals(0, report.partiallySupportedTiles)
        assertEquals(0, report.unsupportedTiles)
        assertEquals(100, report.compatibilityPercentage)
    }

    @Test
    fun `Kona EV marks rear motor as partial on default dashboard, but 100 percent on tailored dashboard`() {
        val konaPreset = loadPreset("hyundai_kona_ev_64kwh.csv")
        val defaultDash = loadDashboard("default.json")

        val reportDefault = PresetCompatibilityAnalyzer.analyze(konaPreset, defaultDash)
        assertFalse("Kona EV should not be 100% compatible with default dual-motor layout", reportDefault.isFullyCompatible)
        val motorTile = reportDefault.tiles.firstOrNull { it.tileId == "motor_rpm" }
        assertNotNull(motorTile)
        assertEquals(TileCompatibilityStatus.PARTIALLY_SUPPORTED, motorTile!!.status)
        assertTrue(motorTile.missingFields.any { it.contains("REAR", ignoreCase = true) })
        assertTrue("Kona EV should report OBC Pilot as extra sensor", reportDefault.extraSensors.any { it.contains("Pilot", ignoreCase = true) })

        val konaDash = loadDashboard("hyundai_kona_ev_64kwh.json")
        val reportKona = PresetCompatibilityAnalyzer.analyze(konaPreset, konaDash)
        val konaMotorTile = reportKona.tiles.firstOrNull { it.tileId == "motor_rpm" }
        assertNotNull(konaMotorTile)
        assertEquals(TileCompatibilityStatus.FULLY_SUPPORTED, konaMotorTile!!.status)
    }

    @Test
    fun `Genesis GV60 reports Boost Mode as an extra sensor against default dashboard`() {
        val gv60Preset = loadPreset("genesis_gv60_awd.csv")
        val defaultDash = loadDashboard("default.json")

        val reportDefault = PresetCompatibilityAnalyzer.analyze(gv60Preset, defaultDash)
        assertTrue(reportDefault.extraSensors.any { it.contains("Boost Mode", ignoreCase = true) })

        val gv60Dash = loadDashboard("genesis_gv60_awd.json")
        val reportGv60 = PresetCompatibilityAnalyzer.analyze(gv60Preset, gv60Dash)
        val boostTile = reportGv60.tiles.firstOrNull { it.tileId == "boost_mode" }
        assertNotNull(boostTile)
        assertEquals(TileCompatibilityStatus.FULLY_SUPPORTED, boostTile!!.status)
    }

    @Test
    fun `Ford Mustang Mach-E preset fully supports its dashboard's battery and drive tiles`() {
        val report = PresetCompatibilityAnalyzer.analyze(
            loadPreset("ford_mustang_mache.csv"),
            loadDashboard("ford_mustang_mache.json"),
        )

        listOf("state_of_charge", "pack_v_i_p", "pack_temps", "battery_health", "charging_power").forEach { id ->
            val tile = report.tiles.firstOrNull { it.tileId == id }
            assertNotNull(id, tile)
            assertEquals(id, TileCompatibilityStatus.FULLY_SUPPORTED, tile!!.status)
        }
    }

    @Test
    fun `VW ID4 identifies MEB heat pump and power limits telemetry`() {
        val id4Preset = loadPreset("vw_id4_82kwh.csv")
        val defaultDash = loadDashboard("default.json")

        val reportDefault = PresetCompatibilityAnalyzer.analyze(id4Preset, defaultDash)
        assertTrue(reportDefault.extraSensors.any { it.contains("Heat Pump", ignoreCase = true) })
        assertTrue(reportDefault.extraSensors.any { it.contains("PTC Cabin Heater", ignoreCase = true) })

        val id4Dash = loadDashboard("vw_id4_82kwh.json")
        val reportId4 = PresetCompatibilityAnalyzer.analyze(id4Preset, id4Dash)
        val hvacTile = reportId4.tiles.firstOrNull { it.tileId == "thermal_power" }
        assertNotNull(hvacTile)
        assertEquals(TileCompatibilityStatus.FULLY_SUPPORTED, hvacTile!!.status)
    }

    @Test
    fun `gas and diesel presets fill the combustion dashboard, except transmission temperature`() {
        val parsed = DashboardConfigParser.parse(File("src/main/assets/dashboards/ice_default.json").readText())
        assertTrue(parsed.warnings.toString(), parsed.warnings.isEmpty())
        val dashboard = parsed.config!!
        assertEquals(listOf("Drive", "Engine", "Diagnostics"), dashboard.pages.map { it.title })
        assertEquals("nearby_gas_stations", dashboard.pages[0].tiles[0].id)
        assertEquals("diagnostics", dashboard.pages[2].tiles[0].id)
        for (id in listOf("generic_obd2_gas", "generic_obd2_diesel")) {
            val report = PresetCompatibilityAnalyzer.analyze(loadPreset("$id.csv"), dashboard)
            assertEquals(listOf("TRANS"), report.tiles.flatMap { it.missingFields })
            assertTrue(report.tiles.none { it.tileId.startsWith("hybrid") })
        }
        val hybrid = PresetCompatibilityAnalyzer.analyze(loadPreset("generic_obd2_hybrid.csv"), dashboard)
        assertEquals(listOf("TRANS"), hybrid.tiles.flatMap { it.missingFields })
        assertEquals(listOf("hybrid", "hybrid_battery"), hybrid.tiles.map { it.tileId }.filter { it.startsWith("hybrid") })
        val drive = com.evcompanion.core.dashboard.resolveTiles(dashboard.pages[0].tiles, setOf("hybrid", "route_planner")).map { it.id }
        assertEquals(listOf("nearby_gas_stations", "fuel_economy", "fuel_level", "coolant", "route_planner", "hybrid"), drive)
    }

    @Test
    fun `gas and diesel presets decode real replies`() {
        for ((id, count) in listOf("generic_obd2_gas" to 24, "generic_obd2_diesel" to 24, "generic_obd2_hybrid" to 27)) {
            val result = TorquePresetParser.parse(File("src/main/assets/presets/$id.csv").readText())
            assertEquals("$id: every line must parse", count, result.rows.size)
            val rows = result.rows.associateBy { it.name.substring(4).removePrefix("CALC ") }
            fun decode(name: String, vararg bytes: Int) =
                rows.getValue(name).formula.evaluate(ByteArray(bytes.size) { bytes[it].toByte() })
            assertEquals(750.0, decode("Engine RPM", 0x0B, 0xB8), 0.0)
            assertEquals(90.0, decode("Engine Coolant Temperature", 130), 0.0)
            assertEquals(0.0, decode("Short Term Fuel Trim Bank 1", 128), 0.0)
            assertEquals(14.1, decode("Control Module Voltage", 0x37, 0x14), 0.001)
            assertEquals(1.0, decode("MIL Status", 0x81, 7, 0, 0), 0.0)
            assertEquals(0.0, decode("MIL Status", 0x01, 7, 0, 0), 0.0)
            assertEquals(1.0, decode("Commanded Air-Fuel Ratio", 0x80, 0), 0.0)
            assertEquals(6.55, decode("Engine Fuel Rate", 0, 131), 0.001)
            assertEquals(12345.6, decode("Odometer", 0, 1, 0xE2, 0x40), 0.001)
            val boost = rows.getValue("Boost Pressure").formula
                .evaluate(resolved = mapOf("000_Intake Manifold Pressure" to 180.0, "000_Barometric Pressure" to 100.0))
            assertEquals(80.0, boost, 0.0)
        }
    }

    @Test
    fun `hybrid battery readings, leaving out what the car says it does not measure`() {
        val rows = TorquePresetParser.parse(File("src/main/assets/presets/generic_obd2_hybrid.csv").readText()).rows
        fun decode(command: String, vararg bytes: Int) = PresetEvaluator.decodeGroup(
            Preset("h", "h", rows).queryGroups.single { it.modeAndPid == command },
            ByteArray(bytes.size) { bytes[it].toByte() },
        ).mapKeys { it.key.removePrefix("000_Hybrid Battery ") }
        assertEquals(60.0, decode("015B", 153).getValue("Level"), 0.0)
        // 220 V and -12.5 A
        assertEquals(mapOf("Voltage" to 220.0, "Current" to -12.5), decode("019A", 0x06, 0, 0x37, 0, 0xFF, 0x83))
        assertEquals(mapOf("Voltage" to 220.0), decode("019A", 0x02, 0, 0x37, 0, 0, 0))
        assertEquals(emptyMap<String, Double>(), decode("019A", 0x01, 1, 0, 0, 0, 0))
    }

    @Test
    fun `the engine category holds gas-car PIDs and no EV ones`() {
        File("src/main/assets/presets").listFiles { f -> f.extension == "csv" }.orEmpty().forEach { file ->
            val engineRows = TorquePresetParser.parse(file.readText()).rows.filter { it.category == PidCategory.ENGINE }
            assertEquals("${file.name}: ${engineRows.map { it.name }}", file.name.startsWith("generic_obd2"), engineRows.isNotEmpty())
        }
    }
}
