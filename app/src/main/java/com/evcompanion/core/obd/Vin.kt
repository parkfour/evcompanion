package com.evcompanion.core.obd

import kotlinx.coroutines.CancellationException

/**
 * Asks the car for its vehicle identification number, which tells two cars apart whatever adapter
 * or preset they are used with. It identifies the owner's car, so it is never logged.
 */
object Vin {
    private const val OBD_VIN = "0902"
    private const val UDS_VIN = "22F190"
    /** Asking takes the adapter away from the gauges, about 0.2 s per silent module. */
    private const val MAX_MODULES = 4

    // No I, O or Q in a VIN. The reply's own bytes around it are never all of these characters.
    private val PATTERN = Regex("[A-HJ-NPR-Z0-9]{17}")

    /**
     * Null when the car doesn't say. An EV needn't answer the standard request, so its [headers]
     * (the preset's modules) are asked one by one as well.
     *
     * ponytail: cars before CAN (about 2008) split the number over numbered lines, which isn't read.
     */
    suspend fun read(driver: Elm327Driver, headers: List<String>): String? {
        if (driver.autoProtocol) return ask(driver, OBD_VIN, null)
        val modules = headers.map { it.uppercase() }.distinct().take(MAX_MODULES)
        // 7DF is 11-bit; don't switch a 29-bit car's adapter to another protocol for it.
        if (modules.none { it.length == 8 }) ask(driver, OBD_VIN, "7DF")?.let { return it }
        for (header in modules) {
            ask(driver, UDS_VIN, header)?.let { return it }
            if (header.startsWith("7E")) ask(driver, OBD_VIN, header)?.let { return it }
        }
        return null
    }

    private suspend fun ask(driver: Elm327Driver, command: String, header: String?): String? = try {
        parse(driver.requestPid(command, header))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Not logged: the message can quote the reply. After an error the header may not be what was asked for.
        driver.resetHeaderTracking()
        null
    }

    /** Filler ("00000000000000000") from a module that was never given the number is not one. */
    internal fun parse(data: ByteArray): String? =
        PATTERN.find(String(data, Charsets.ISO_8859_1))?.value?.takeIf { it.toSet().size > 2 }

    /** What the debug log may show of [response]; also catches a late reply that lands under the next command. */
    fun loggable(command: String, response: String): String {
        val hex = response.filter(Char::isLetterOrDigit).uppercase()
        val isVin = command.uppercase() in setOf(OBD_VIN, UDS_VIN) && hex != "NODATA"
        return if (isVin || "490201" in hex || "62F190" in hex) "(VIN hidden)"
        else response.replace("\r", "\\r").replace("\n", "\\n")
    }
}
