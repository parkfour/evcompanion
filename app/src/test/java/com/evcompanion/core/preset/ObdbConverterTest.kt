package com.evcompanion.core.preset

import com.evcompanion.core.preset.ObdbConverter.CarKind
import com.evcompanion.core.preset.formula.Formula
import com.evcompanion.core.vehicle.VehicleProfileParser
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ObdbConverterTest {

    private fun asset(path: String) = File("src/main/assets/$path").readText()

    private fun convert(commands: String, kind: CarKind = CarKind.GAS, year: Int = 2024, extra: String = "") =
        ObdbConverter.convert(
            """{ $extra "commands": [ $commands ] }""", "Test car", year, kind,
            asset("presets/${kind.presetId}.csv"), asset("vehicles/${kind.profileId}.json"),
        )

    private fun rows(result: ObdbConverter.Result?): Map<String, PidRow> {
        val parsed = TorquePresetParser.parse(result!!.csv)
        assertEquals(emptyList<String>(), parsed.warnings)
        assertEquals("names must be unique", parsed.rows.size, parsed.rows.map { it.name }.toSet().size)
        return parsed.rows.associateBy { it.name }
    }

    private fun value(fmt: String, vararg bytes: Int): Double =
        Formula.parse(ObdbConverter.equation(JSONObject(fmt))!!).evaluate(bytes.map { it.toByte() }.toByteArray())

    private fun command(signals: String, head: String = """"hdr": "7E0", "rax": "7E8", "cmd": {"22": "0101"}, "freq": 1""") =
        """{ $head, "signals": [ $signals ] }"""

    @Test
    fun `decodes every layout the formula language can express`() {
        assertEquals(80.0, value("""{"len": 8, "add": -40}""", 120), 1e-9)
        assertEquals(-0.5, value("""{"bix": 8, "len": 16, "div": 2, "sign": true}""", 9, 0xFF, 0xFF), 1e-9)
        assertEquals(0x0201.toDouble(), value("""{"len": 16, "blsb": true}""", 1, 2), 1e-9)
        assertEquals(1.0, value("""{"bix": 3, "len": 1}""", 0x10), 1e-9)
        // 12 bits across a byte boundary: 0xA|BCD|E
        assertEquals(0xBCD.toDouble(), value("""{"bix": 4, "len": 12}""", 0xAB, 0xCD), 1e-9)
        assertEquals(-2.0, value("""{"bix": 4, "len": 4, "sign": true}""", 0x0E), 1e-9)
        assertEquals(-12.0, value("""{"len": 8, "mul": -3, "div": 2}""", 8), 1e-9)
        assertEquals(4294967295.0, value("""{"len": 32}""", 255, 255, 255, 255), 1e-9)
        assertEquals(7.0, value("""{"bix": 208, "len": 8}""", *IntArray(26), 7), 1e-9)
    }

    @Test
    fun `a no-reading marker gives no value and leaves real readings alone`() {
        val tire = """{"len": 8, "mul": 0.398, "max": 101.49, "nullmax": 101.49}"""
        assertFalse(value(tire, 255).isFinite())
        assertEquals(254 * 0.398, value(tire, 254), 1e-9)
        assertEquals(0.0, value(tire, 0), 1e-9)
        val temp = """{"len": 8, "add": -64, "nullmin": -64}"""
        assertFalse(value(temp, 0).isFinite())
        assertEquals(-63.0, value(temp, 1), 1e-9)
        assertEquals(0.0, value(temp, 64), 1e-9)
    }

    @Test
    fun `year filters are a range or everything outside a gap`() {
        fun matches(filter: String, year: Int) = ObdbConverter.matchesYear(JSONObject(filter), year)
        assertTrue(matches("""{"from": 2018, "to": 2020}""", 2019))
        assertFalse(matches("""{"from": 2018, "to": 2020}""", 2021))
        assertTrue(matches("""{"to": 2016, "years": [2018], "from": 2025}""", 2015))
        assertTrue(matches("""{"to": 2016, "years": [2018], "from": 2025}""", 2018))
        assertFalse(matches("""{"to": 2016, "years": [2018], "from": 2025}""", 2024))
        assertTrue(ObdbConverter.matchesYear(null, 2024))
    }

    @Test
    fun `an unusual reply address and slow polling end up in the profile`() {
        val result = convert(
            command(
                """{"id": "TP", "fmt": {"len": 8, "unit": "kilopascal"}, "name": "FL", "suggestedMetric": "frontLeftTirePressure"}""",
                """"hdr": "740", "rax": "4C0", "fcm1": true, "cmd": {"22": "A0F1"}, "freq": 15""",
            ),
            extra = """"ecu": [{"hdr": "740", "type": "tires"}],""",
        )
        val row = rows(result).getValue("001_Tire Pressure Front Left")
        assertEquals("740", row.header)
        assertEquals("psi", row.unit)
        assertEquals(29.0, row.formula.evaluate(byteArrayOf(200.toByte())), 0.01)

        val profile = VehicleProfileParser.parse(result!!.profileJson)
        assertEquals(emptyList<String>(), profile.warnings)
        assertTrue(profile.profile!!.isIce)
        assertEquals("Test car", profile.profile!!.name)
        val ecu = profile.profile!!.ecu("740")!!
        assertEquals("Tires", ecu.name)
        assertEquals("4C0", ecu.receiveFilter)
        assertTrue(ecu.flowControl)
        assertEquals(15_000L, ecu.pidIntervalsMs["22A0F1"])
    }

    @Test
    fun `builds 29-bit and extended addresses`() {
        val signal = """{"id": "X", "name": "X", "fmt": {"len": 8}}"""
        fun ecu(head: String) = VehicleProfileParser.parse(
            convert(command(signal, """$head, "cmd": {"22": "0101"}, "freq": 1"""), CarKind.ELECTRIC)!!.profileJson,
        ).profile!!.ecus.single()
        assertEquals("18DACBF1" to "18DAF1CB", ecu(""""hdr": "DACB"""").let { it.header to it.receiveFilter })
        assertEquals("18DA17F1" to "18DAF117", ecu(""""hdr": "DA17", "rax": "17"""").let { it.header to it.receiveFilter })
        assertEquals("6F1:07" to "607", ecu(""""hdr": "6F1", "rax": "607", "eax": "07"""").let { it.header to it.receiveFilter })
        assertNull(ecu(""""hdr": "7E4", "rax": "7EC"""").receiveFilter)
    }

    @Test
    fun `a signal unproven for this year doesn't replace the standard one`() {
        val oil = """{"id": "OIL", "name": "Oil temp", "fmt": {"len": 8, "min": -40, "max": 215, "unit": "celsius"}, "suggestedMetric": "engineOilTemperature"}"""
        val head = """"hdr": "7E0", "rax": "7E8", "cmd": {"22": "0101"}, "freq": 1"""
        val proven = rows(convert(command(oil, head))).getValue("000_Engine Oil Temperature")
        assertEquals("220101", proven.modeAndPid)
        assertEquals(-40.0, proven.minValue!!, 1e-9)

        val unproven = rows(convert(command(oil, """$head, "dbgfilter": {"from": 2024}""")))
        assertEquals("015C", unproven.getValue("000_Engine Oil Temperature").modeAndPid)
        assertEquals("220101", unproven.getValue("001_Oil temp").modeAndPid)
    }

    @Test
    fun `an electric car gets its battery values under the dashboard's names`() {
        val rows = rows(
            convert(
                command(
                    """{"id": "V", "name": "V", "fmt": {"len": 16, "div": 10, "unit": "volts"}, "suggestedMetric": "tractionBatteryVoltage"},
                       {"id": "A", "name": "A", "fmt": {"bix": 16, "len": 16, "sign": true, "unit": "amps"}, "suggestedMetric": "tractionBatteryCurrent"},
                       {"id": "S", "name": "S", "fmt": {"bix": 32, "len": 8, "unit": "percent"}, "suggestedMetric": "stateOfCharge"}""",
                ),
                CarKind.ELECTRIC,
            ),
        )
        assertTrue("000_State of Charge Display" in rows)
        val resolved = mapOf("000_Battery DC Voltage" to 400.0, "000_Battery Current" to 50.0)
        assertEquals(20.0, rows.getValue("004_CALC Battery Power").formula.evaluate(resolved = resolved), 1e-9)
    }

    @Test
    fun `leaves out anything that isn't a plain read request`() {
        val signal = """{"id": "X", "name": "X", "fmt": {"len": 8}}"""
        fun result(cmd: String, hdr: String = "7E0") = convert(command(signal, """"hdr": "$hdr", "cmd": $cmd, "freq": 1"""))
        assertNull(result("""{"2E": "0101"}"""))
        assertNull(result("""{"31": "010203"}"""))
        assertNull(result("""{"22": "01\rATZ"}"""))
        assertNull(result("""{"22": "0101"}""", hdr = "7E0 1"))
        assertEquals(1, result("""{"22": "0101"}""")!!.signals)
    }

    @Test
    fun `only the extended diagnostic session is ever opened`() {
        val signal = """{"id": "X", "name": "X", "fmt": {"len": 8}}"""
        fun result(din: String) = convert(command(signal, """"hdr": "7E0", "cmd": {"22": "0101"}, "freq": 1, "din": "$din""" + "\""))
        assertNull(result("02"))
        assertNull(result(""))
        assertEquals("03", VehicleProfileParser.parse(result("03")!!.profileJson).profile!!.ecu("7E0")!!.diagnosticSession)
    }

    @Test
    fun `standard requests don't follow the last ECU asked on an electric car`() {
        val signal = command("""{"id": "X", "name": "X", "fmt": {"len": 8}}""")
        val electric = rows(convert(signal, CarKind.ELECTRIC)).values.filter { it.name.startsWith("000_") }
        assertTrue(electric.isNotEmpty() && electric.all { it.header == "7DF" })
        assertNull(rows(convert(signal, CarKind.GAS)).getValue("000_Vehicle Speed").header)
    }

    @Test
    fun `diesel-only signals are left out for gas and hybrid cars`() {
        val diesel = listOf(
            "Soot load", "Simulated particulate mass stored", "Particulate filter regeneration count",
            "Variable geometry turbo actuator commanded position", "Glow plug lamp status", "Commanded DEF dosing",
        )
        val shared = listOf("Wastegate position sensor", "Charge air temperature", "Regen braking torque", "Variable valve timing oil pressure")
        val commands = command((diesel + shared).joinToString { """{"id": "X", "name": "$it", "fmt": {"len": 8}}""" })
        fun imported(kind: CarKind) = rows(convert(commands, kind)).keys.filter { it.startsWith("001_") }.map { it.drop(4) }
        assertEquals(shared, imported(CarKind.GAS))
        assertEquals(shared, imported(CarKind.HYBRID))
        assertEquals(diesel + shared, imported(CarKind.DIESEL))
    }

    @Test
    fun `names are safe for a CSV and unique`() {
        val signal = """{"id": "X", "name": "Pressure, \"front\" {a}", "fmt": {"len": 8}}"""
        val rows = rows(convert(command("$signal, $signal")))
        assertTrue("001_Pressure front a" in rows)
        assertTrue("001_Pressure front a 2" in rows)
    }

    @Test
    fun `tells OBDb files from other files`() {
        assertTrue(ObdbConverter.isObdb("""{ "commands": [] }"""))
        assertFalse(ObdbConverter.isObdb("""{ "name": "My van", "powertrain": "ice" }"""))
        assertFalse(ObdbConverter.isObdb("Name,ShortName,ModeAndPID"))
        assertFalse(ObdbConverter.isObdb("{ broken"))
    }
}
