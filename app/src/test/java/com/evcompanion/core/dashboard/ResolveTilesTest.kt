package com.evcompanion.core.dashboard

import org.junit.Assert.assertEquals
import org.junit.Test

class ResolveTilesTest {
    private fun tile(id: String, showWhen: String? = null, replaces: String? = null) =
        TileDef(id, id, listOf(TileValueDef(listOf("x"))), showWhen = showWhen, replaces = replaces)

    private val route = TileConditions.ROUTE_PLANNER
    private val drive = listOf(tile("soc"), tile("pack"), tile("motors"), tile("route", route, "pack"))

    @Test
    fun `conditional tile is hidden while its condition is off`() {
        assertEquals(listOf("soc", "pack", "motors"), resolveTiles(drive, emptySet()).map { it.id })
    }

    @Test
    fun `active conditional tile takes the replaced tile's place`() {
        assertEquals(listOf("soc", "route", "motors"), resolveTiles(drive, setOf(route)).map { it.id })
    }

    @Test
    fun `active conditional tile keeps its own spot when the replaced tile is absent`() {
        val page = listOf(tile("temps"), tile("pack2", route, "power_limits"), tile("soh"))
        assertEquals(listOf("temps", "pack2", "soh"), resolveTiles(page, setOf(route)).map { it.id })
        assertEquals(listOf("temps", "soh"), resolveTiles(page, emptySet()).map { it.id })
    }

    @Test
    fun `bundled default dashboard parses when and replaces`() {
        val text = java.io.File("src/main/assets/dashboards/default.json").readText()
        val config = DashboardConfigParser.parse(text).config!!
        val driveIds = resolveTiles(config.pages[0].tiles, setOf(route)).map { it.id }
        assertEquals(listOf("nearby_chargers", "state_of_charge", "efficiency", "route_planner", "motor_rpm"), driveIds)
        val batteryIds = resolveTiles(config.pages[2].tiles, setOf(route)).map { it.id }
        assertEquals("pack_v_i_p_battery", batteryIds[2])
        assertEquals(5, resolveTiles(config.pages[2].tiles, emptySet()).size)
    }
}
