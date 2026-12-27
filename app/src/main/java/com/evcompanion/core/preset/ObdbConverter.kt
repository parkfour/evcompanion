package com.evcompanion.core.preset

import java.math.BigDecimal
import java.math.MathContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Turns an OBDb signal set (https://github.com/OBDb, `signalsets/v3/default.json`) into what the app
 * already imports: a PID CSV plus the vehicle profile holding its addressing quirks. The bundled
 * presets come from `tools/obdb_to_preset.py` instead, where a hand-written spec picks the signals;
 * here OBDb's own `suggestedMetric` says which signal is the speed, the odometer and so on.
 */
object ObdbConverter {

    /** What an OBDb file doesn't say. [presetId]: the bundled standard OBD-II preset to build on. */
    enum class CarKind(val label: String, val presetId: String, val profileId: String = presetId) {
        ELECTRIC("Electric", "generic_ev", "default"),
        GAS("Gas", "generic_obd2_gas"),
        DIESEL("Diesel", "generic_obd2_diesel"),
        HYBRID("Hybrid", "generic_obd2_hybrid"),
    }

    /** [signals] were converted; [skipped] can't be expressed in a PID file (text states, odd layouts). */
    data class Result(val csv: String, val profileJson: String, val signals: Int, val skipped: Int)

    private class Signal(
        val name: String,
        val metric: String?,
        val command: String,
        val header: String,
        val equation: String,
        val min: Double?,
        val max: Double?,
        val unit: String,
        /** OBDb has seen it work on this model year, rather than only on others. */
        val confirmed: Boolean,
    ) {
        fun csvRow(rowName: String, shortName: String = name): String = listOf(
            rowName, shortName.take(SHORT_NAME_LENGTH).trim(), "0x$command", equation,
            min?.let(::plain).orEmpty(), max?.let(::plain).orEmpty(), unit, header,
        ).joinToString(",")
    }

    private class Address(val header: String, val receiveFilter: String?)

    fun isObdb(text: String): Boolean =
        text.trimStart().startsWith("{") && runCatching { JSONObject(text).optJSONArray("commands") != null }.getOrDefault(false)

    /**
     * @param standardCsv the bundled preset named by [CarKind.presetId]
     * @param baseProfileJson the bundled profile named by [CarKind.profileId]
     * @return null when nothing in the file is usable for a [year] car
     */
    fun convert(text: String, carName: String, year: Int, kind: CarKind, standardCsv: String, baseProfileJson: String): Result? {
        val root = JSONObject(text)
        val signals = mutableListOf<Signal>()
        val ecus = linkedMapOf<String, JSONObject>()
        var skipped = 0
        for (command in root.getJSONArray("commands").objects()) {
            if (command.optBoolean("dbg") || !matchesYear(command.optJSONObject("filter"), year)) continue
            val wanted = command.optJSONArray("signals")?.objects().orEmpty()
                .filter { !it.optBoolean("hidden") && matchesYear(it.optJSONObject("filter"), year) }
                .filterNot { kind in GASOLINE && DIESEL_ONLY.containsMatchIn(it.optString("name")) }
            val request = request(command)
            val address = address(command)
            if (request == null || address == null) {
                skipped += wanted.size
                continue
            }
            val unproven = command.optJSONObject("dbgfilter")
            val converted = wanted.mapNotNull {
                signal(it, request, address.header, confirmed = unproven == null || !matchesYear(unproven, year))
            }
            skipped += wanted.size - converted.size
            if (converted.isEmpty()) continue
            signals += converted
            describeEcu(ecus.getOrPut(address.header) { JSONObject().put("header", address.header) }, command, request, address)
        }
        if (signals.isEmpty()) return null
        nameEcus(root.optJSONArray("ecu"), ecus)
        val profile = JSONObject(baseProfileJson)
            .put("name", carName)
            .put("notes", "Imported from an OBDb signal set (https://github.com/OBDb), CC BY-SA 4.0")
            .put("ecus", JSONArray(ecus.values))
        return Result(csv(signals, carName, year, kind, standardCsv), profile.toString(2), signals.size, skipped)
    }

    // --- CSV ---

    private fun csv(signals: List<Signal>, carName: String, year: Int, kind: CarKind, standardCsv: String): String {
        val standardRows = standardCsv.lines().drop(1).filter { it.isNotBlank() && !it.startsWith("~") }.map {
            // Without a header the request goes to whichever ECU was asked last; only combustion
            // cars (Elm327Driver.autoProtocol) go back to broadcast by themselves.
            val isRequest = it.split(',')[2].isNotBlank()
            if (kind == CarKind.ELECTRIC && isRequest && it.endsWith(",")) it + BROADCAST else it
        }
        val standardNames = standardRows.map { it.substringBefore(',') }.toSet()
        // Best signal for each value the dashboards look up by name; one OBDb has seen working wins.
        val canonical = linkedMapOf<String, Signal>()
        for (signal in signals.sortedBy { !it.confirmed }) {
            val target = metrics(kind)[signal.metric] ?: continue
            if (signal.unit != target.unit || target.name in canonical) continue
            val replacesStandard = signal.confirmed && (kind == CarKind.ELECTRIC || target.name in OFTEN_MISSING)
            if (target.name in standardNames && !replacesStandard) continue
            canonical[target.name] = signal
        }
        val rows = mutableListOf<String>()
        // Lookups take the first row containing a name, so these go ahead of OBDb's own names.
        canonical.mapTo(rows) { (name, signal) -> signal.csvRow(name, shortName = name.substringAfter('_')) }
        if (PACK_VOLTAGE in canonical && PACK_CURRENT in canonical) {
            rows += "004_CALC Battery Power,Power,,val{$PACK_VOLTAGE}*val{$PACK_CURRENT}/1000,-400,400,kW,"
        }
        standardRows.filterTo(rows) { it.substringBefore(',') !in canonical }

        val used = (canonical.keys + standardNames).toMutableSet()
        val promoted = canonical.values.toSet()
        for (signal in signals) {
            if (signal in promoted) continue
            val base = "001_${signal.name}"
            val name = generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base $it" }.first(used::add)
            rows += signal.csvRow(name)
        }
        val head = listOf(
            "Name,ShortName,ModeAndPID,Equation,Min Value,Max Value,Units,Header",
            "~$carName ($year)",
            "~Signals from OBDb (https://github.com/OBDb), CC BY-SA 4.0",
        )
        return (head + rows).joinToString("\n", postfix = "\n")
    }

    // --- one signal ---

    private fun signal(json: JSONObject, command: String, header: String, confirmed: Boolean): Signal? {
        val fmt = json.optJSONObject("fmt") ?: return null
        if (fmt.has("map")) return null
        val metric = json.optString("suggestedMetric").ifEmpty { null }
        val raw = equation(fmt) ?: return null
        val obdbUnit = fmt.optString("unit")
        // Temperatures go to the planner as Celsius, and the tire tiles compare in psi.
        val scale = when {
            obdbUnit == "fahrenheit" -> Scale("C", factor = 5.0 / 9.0, offset = -32.0)
            obdbUnit == "kilopascal" && metric.isTirePressure() -> Scale("psi", factor = PSI_PER_KPA)
            obdbUnit == "bars" && metric.isTirePressure() -> Scale("psi", factor = PSI_PER_KPA * KPA_PER_BAR)
            else -> Scale(UNITS[obdbUnit] ?: obdbUnit.takeUnless { it in UNITLESS }.orEmpty().csvSafe())
        }
        return Signal(
            name = json.optString("name").ifBlank { json.optString("id") }.csvSafe(),
            metric = metric,
            command = command,
            header = header,
            equation = scale.apply(raw),
            min = fmt.optNumber("min")?.let(scale::apply) ?: 0.0,
            max = fmt.optNumber("max")?.let(scale::apply),
            unit = scale.unit,
            confirmed = confirmed,
        )
    }

    private class Scale(val unit: String, val factor: Double = 1.0, val offset: Double = 0.0) {
        fun apply(value: Double): Double = (value + offset) * factor
        fun apply(equation: String): String = if (factor == 1.0) equation else "(${equation.withOffset(offset)})*${num(factor)}"
    }

    private fun String?.isTirePressure() = this?.endsWith("TirePressure") == true

    /** The signal as a PID-file formula, or null when the formula language can't express it. */
    internal fun equation(fmt: JSONObject): String? {
        val first = fmt.optInt("bix", 0)
        val length = fmt.optInt("len", 0)
        if (first < 0 || length !in 1..MAX_BITS) return null
        val signed = fmt.optBoolean("sign")
        val raw = when {
            first % 8 == 0 && length % 8 == 0 -> bytes(first / 8, length / 8, signed, fmt.optBoolean("blsb"))
            fmt.optBoolean("blsb") -> return null
            else -> bits(first, length, signed)
        }
        val mul = fmt.optNumber("mul") ?: 1.0
        val div = fmt.optNumber("div") ?: 1.0
        if (div == 0.0) return null
        var value = raw
        if (mul != 1.0) value += "*${num(mul)}"
        if (div != 1.0) value += "/${num(div)}"
        value = value.withOffset(fmt.optNumber("add") ?: 0.0)

        // At or past these the car means "no reading". 0/0 leaves the value out, x*1/1 changes nothing.
        // Half a step of margin keeps rounding from deciding it.
        val halfStep = kotlin.math.abs(mul / div) / 2
        val guards = listOfNotNull(
            fmt.optNumber("nullmax")?.let { "MAX(${num(it - halfStep)}-($value):0)" },
            fmt.optNumber("nullmin")?.let { "MAX($value-${num(it + halfStep)}:0)" },
        )
        return guards.fold(value) { v, guard -> "($v)*($guard/$guard)" }
    }

    private fun bytes(first: Int, count: Int, signed: Boolean, littleEndian: Boolean): String {
        val order = (first until first + count).let { if (littleEndian) it.reversed() else it.toList() }
        return order.mapIndexed { i, byte ->
            val letter = byteLetters(byte).let { if (i == 0 && signed) "Signed($it)" else it }
            weighted(letter, 1L shl (8 * (count - 1 - i)))
        }.joinToString("+").parenthesizedIf(count > 1)
    }

    private fun bits(first: Int, length: Int, signed: Boolean): String =
        (0 until length).joinToString("+") { i ->
            val bit = first + i
            val weight = (1L shl (length - 1 - i)) * if (i == 0 && signed) -1 else 1
            weighted("{${byteLetters(bit / 8)}:${7 - bit % 8}}", weight)
        }.parenthesizedIf(length > 1)

    private fun weighted(term: String, weight: Long) = if (weight == 1L) term else "$term*${num(weight.toDouble())}"

    private fun String.parenthesizedIf(condition: Boolean) = if (condition) "($this)" else this

    private fun String.withOffset(offset: Double) = when {
        offset > 0 -> "$this+${num(offset)}"
        offset < 0 -> "$this-${num(-offset)}"
        else -> this
    }

    /** Byte offset to the PID file's byte variable: 0 = a, 25 = z, 26 = aa. */
    private fun byteLetters(offset: Int): String =
        (if (offset >= 26) byteLetters(offset / 26 - 1) else "") + ('a' + offset % 26)

    /** No exponents: formulas don't have them. */
    private fun plain(value: Double): String = BigDecimal(value).round(MathContext(12)).stripTrailingZeros().toPlainString()

    /** For use in a formula: negatives bracketed so they can follow an operator. */
    private fun num(value: Double): String = plain(value).parenthesizedIf(value < 0)

    // --- requests and addressing ---

    /** Only services that read: the file is someone else's, and gets sent to a car. */
    private fun request(command: JSONObject): String? {
        // Other sessions are for programming and the like, not for reading.
        if (command.has("din") && command.optString("din") != EXTENDED_SESSION) return null
        val cmd = command.optJSONObject("cmd")?.takeIf { it.length() == 1 } ?: return null
        val service = cmd.keys().next()
        val request = (service + cmd.optString(service)).uppercase()
        return request.takeIf { service.uppercase() in READ_SERVICES && EVEN_HEX.matches(it) }
    }

    /** Same rules as address() in tools/obdb_to_preset.py; header forms are Elm327Driver.setHeader's. */
    private fun address(command: JSONObject): Address? {
        val hdr = command.optString("hdr").uppercase()
        val rax = command.optString("rax").uppercase().ifEmpty { null }
        val address = if (hdr.length == 3) {
            val extended = command.optString("eax").uppercase()
            val usualReply = hdr.toIntOrNull(16)?.let { "%03X".format(it + 8) }
            if (extended.isEmpty()) Address(hdr, rax?.takeIf { it != usualReply }) else Address("$hdr:$extended", rax)
        } else {
            val priority = command.optString("pri", "18").uppercase()
            val tester = command.optString("tst", "F1").uppercase()
            val reply = when {
                rax == null -> priority + hdr.take(2) + tester + hdr.drop(2)
                rax.length > 6 -> rax
                rax.length <= 2 -> priority + "DA" + tester + rax
                else -> priority + rax
            }
            Address(priority + hdr + tester, reply)
        }
        return address.takeIf { HEADER.matches(it.header) && (it.receiveFilter == null || CAN_ID.matches(it.receiveFilter)) }
    }

    private fun describeEcu(ecu: JSONObject, command: JSONObject, request: String, address: Address) {
        address.receiveFilter?.let { ecu.put("receiveFilter", it) }
        val is29Bit = address.header.length == 8
        if (':' in address.header || (command.optBoolean("fcm1") && (address.receiveFilter != null || is29Bit))) {
            ecu.put("flowControl", true)
        }
        if (command.has("din")) ecu.put("diagnosticSession", EXTENDED_SESSION)
        val seconds = command.optDouble("freq", 0.0)
        if (seconds >= MIN_SLOW_SECONDS) {
            val intervals = ecu.optJSONObject("pidIntervalsMs") ?: JSONObject().also { ecu.put("pidIntervalsMs", it) }
            intervals.put(request, (seconds * 1000).toLong())
        }
    }

    private fun nameEcus(list: JSONArray?, ecus: Map<String, JSONObject>) {
        for (entry in list?.objects().orEmpty()) {
            val type = entry.optString("type").ifEmpty { null } ?: continue
            ecus[entry.optString("hdr").uppercase()]?.put("name", type.replaceFirstChar { it.uppercase() })
        }
    }

    /** A range when from <= to, and everything outside the gap when from > to. No filter: every year. */
    internal fun matchesYear(filter: JSONObject?, year: Int): Boolean {
        if (filter == null) return true
        val years = filter.optJSONArray("years")
        if (years != null && (0 until years.length()).any { years.optInt(it) == year }) return true
        val from = filter.optNumber("from")
        val to = filter.optNumber("to")
        return when {
            from == null && to == null -> false
            from == null -> year <= to!!
            to == null -> year >= from
            from <= to -> year >= from && year <= to
            else -> year >= from || year <= to
        }
    }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONObject.optNumber(key: String): Double? = optDouble(key).takeIf { it.isFinite() }

    /** Names end up in CSV fields and inside val{}. */
    private fun String.csvSafe() = filter { it !in ",\"{}" && !it.isISOControl() }.trim()

    // --- names and units ---

    private class Target(val name: String, val unit: String)

    private const val PACK_VOLTAGE = "000_Battery DC Voltage"
    private const val PACK_CURRENT = "000_Battery Current"

    private fun metrics(kind: CarKind): Map<String?, Target> = when (kind) {
        CarKind.ELECTRIC -> COMMON_METRICS + ELECTRIC_METRICS
        CarKind.HYBRID -> COMMON_METRICS + ENGINE_METRICS + HYBRID_METRICS
        else -> COMMON_METRICS + ENGINE_METRICS
    }

    private val COMMON_METRICS: Map<String?, Target> = mapOf(
        "speed" to Target("000_Vehicle Speed", "km/h"),
        "odometer" to Target("000_Odometer", "km"),
        "frontLeftTirePressure" to Target("001_Tire Pressure Front Left", "psi"),
        "frontRightTirePressure" to Target("001_Tire Pressure Front Right", "psi"),
        "rearLeftTirePressure" to Target("001_Tire Pressure Back Left", "psi"),
        "rearRightTirePressure" to Target("001_Tire Pressure Back Right", "psi"),
        "frontLeftTireTemperature" to Target("001_Tire Temperature Front Left", "C"),
        "frontRightTireTemperature" to Target("001_Tire Temperature Front Right", "C"),
        "rearLeftTireTemperature" to Target("001_Tire Temperature Back Left", "C"),
        "rearRightTireTemperature" to Target("001_Tire Temperature Back Right", "C"),
    )

    private val ELECTRIC_METRICS: Map<String?, Target> = mapOf(
        "stateOfCharge" to Target("000_State of Charge Display", "%"),
        "stateOfHealth" to Target("000_State of Health", "%"),
        "tractionBatteryVoltage" to Target(PACK_VOLTAGE, "V"),
        "tractionBatteryCurrent" to Target(PACK_CURRENT, "A"),
        "starterBatteryVoltage" to Target("000_Auxillary Battery Voltage", "V"),
        "starterBatteryStateOfCharge" to Target("000_Auxillary Battery SOC", "%"),
    )

    private val ENGINE_METRICS: Map<String?, Target> = mapOf(
        "engineSpeed" to Target("000_Engine RPM", "rpm"),
        "fuelTankLevel" to Target("000_Fuel Level", "%"),
        "fuelRate" to Target("000_Engine Fuel Rate", "L/h"),
        "engineCoolantTemperature" to Target("000_Engine Coolant Temperature", "C"),
        "engineOilTemperature" to Target("000_Engine Oil Temperature", "C"),
        "transmissionFluidTemperature" to Target("000_Transmission Temperature", "C"),
    )

    private val HYBRID_METRICS: Map<String?, Target> = mapOf(
        "stateOfCharge" to Target("000_Hybrid Battery Level", "%"),
        "tractionBatteryVoltage" to Target("000_Hybrid Battery Voltage", "V"),
        "tractionBatteryCurrent" to Target("000_Hybrid Battery Current", "A"),
    )

    private val GASOLINE = setOf(CarKind.GAS, CarKind.HYBRID)

    /**
     * One OBDb file covers every engine of a model, and a gas engine answers the diesel requests with
     * meaningless numbers. ponytail: matched by name, as OBDb has no fuel field; a gas car that does
     * have a particulate filter loses it. Wastegate and charge air stay, since many gas cars have a turbo.
     */
    private val DIESEL_ONLY = Regex(
        "\\b(soot|particulate|DPF|variable geometry|VGT|diesel|glow plugs?|DEF|SCR)\\b", RegexOption.IGNORE_CASE,
    )

    /** Standard PIDs many combustion cars don't answer; the rest are required by law, so they stay. */
    private val OFTEN_MISSING = setOf(
        "000_Odometer", "000_Fuel Level", "000_Engine Fuel Rate", "000_Engine Oil Temperature",
        "000_Hybrid Battery Level", "000_Hybrid Battery Voltage", "000_Hybrid Battery Current",
    )

    private val UNITS = mapOf(
        "percent" to "%", "volts" to "V", "millivolts" to "mV", "amps" to "A", "milliamps" to "mA",
        "ampereHours" to "Ah", "watts" to "W", "kilowatts" to "kW", "kilowattHours" to "kWh",
        "celsius" to "C", "kilometersPerHour" to "km/h", "milesPerHour" to "mph",
        "kilometers" to "km", "miles" to "mi", "meters" to "m", "millimeters" to "mm",
        "kilopascal" to "kPa", "bars" to "bar", "psi" to "psi", "rpm" to "rpm",
        "seconds" to "s", "milliseconds" to "ms", "minutes" to "min", "hours" to "h", "degrees" to "deg",
        "gramsPerSecond" to "g/s", "litersPerHour" to "L/h", "liters" to "L", "newtonMeters" to "Nm",
        "kilogramsPerHour" to "kg/h", "gramsPerLiter" to "g/L", "hertz" to "Hz",
        "offon" to "on/off", "noyes" to "on/off",
    )
    // yesno and onoff count the other way round (0 = yes), so they stay plain 0/1.
    private val UNITLESS = setOf("scalar", "unknown", "hex", "yesno", "onoff")

    private val READ_SERVICES = setOf("01", "09", "1A", "21", "22")
    private val EVEN_HEX = Regex("([0-9A-Fa-f]{2})+")
    private val HEADER = Regex("[0-9A-F]{3}(:[0-9A-F]{2})?|[0-9A-F]{8}")
    private val CAN_ID = Regex("[0-9A-F]{3}|[0-9A-F]{8}")
    private const val EXTENDED_SESSION = "03"
    private const val BROADCAST = "7DF"
    private const val SHORT_NAME_LENGTH = 12
    private const val MAX_BITS = 32
    private const val MIN_SLOW_SECONDS = 2.0
    private const val PSI_PER_KPA = 0.145038
    private const val KPA_PER_BAR = 100.0
}
