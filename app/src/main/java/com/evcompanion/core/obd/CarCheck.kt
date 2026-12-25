package com.evcompanion.core.obd

import com.evcompanion.core.debug.DebugFileLogger
import kotlinx.coroutines.CancellationException

/** What a car says about itself in standard mode 01: which PIDs it answers and what it runs on. */
data class CarCheck(
    val supportedPids: Set<Int>,
    /** PIDs above this weren't asked about (the check was cut short). */
    val checkedUpTo: Int = 0xFF,
    /** PID 0151, null if the car doesn't have it. */
    val fuelTypeCode: Int? = null,
) {
    /** True only when the car itself left [pid] out of its list. */
    fun lacks(pid: Int): Boolean = pid <= checkedUpTo && pid !in supportedPids

    /** The generic preset that fits better than [currentPresetId]; null = keep it. Only ever replaces a generic one. */
    fun betterPreset(currentPresetId: String?): String? = when (currentPresetId) {
        GAS -> if (fuelTypeCode in DIESEL_CODES) DIESEL else HYBRID.takeIf { looksHybrid }
        // A diesel hybrid needs the diesel fuel maths more than the battery tile.
        DIESEL -> when (fuelTypeCode) {
            GASOLINE_CODE -> if (looksHybrid) HYBRID else GAS
            in GASOLINE_HYBRID_CODES -> HYBRID
            else -> null
        }
        // Never back to gas: a hybrid may well report plain gasoline.
        HYBRID -> DIESEL.takeIf { fuelTypeCode in DIESEL_CODES }
        else -> null
    }

    private val looksHybrid: Boolean
        get() = fuelTypeCode in HYBRID_CODES || HYBRID_BATTERY_LEVEL in supportedPids || HYBRID_BATTERY_SYSTEM in supportedPids

    companion object {
        const val GAS = "generic_obd2_gas"
        const val DIESEL = "generic_obd2_diesel"
        const val HYBRID = "generic_obd2_hybrid"

        private const val HYBRID_BATTERY_LEVEL = 0x5B
        private const val HYBRID_BATTERY_SYSTEM = 0x9A
        private const val FUEL_TYPE = 0x51
        // SAE J1979 fuel type codes.
        private const val GASOLINE_CODE = 1
        private val DIESEL_CODES = setOf(4, 19, 23)
        private val GASOLINE_HYBRID_CODES = setOf(17, 18)
        private val HYBRID_CODES = 17..22

        private const val RANGE = 0x20
        private const val LAST_RANGE = 0xE0

        /** Null when the car doesn't answer, or not with anything believable. */
        suspend fun run(driver: Elm327Driver): CarCheck? {
            val supported = mutableSetOf<Int>()
            var checkedUpTo = 0xFF
            // Each range's last PID says whether the next range exists.
            for (base in 0..LAST_RANGE step RANGE) {
                if (base > 0 && base !in supported) break
                val reply = ask(driver, base)
                if (reply == null) {
                    checkedUpTo = base
                    break
                }
                supported += parseSupport(base, reply)
            }
            // Every car that answers at all has engine speed or road speed.
            if (0x0C !in supported && 0x0D !in supported) return null
            val fuelType = if (FUEL_TYPE in supported) ask(driver, FUEL_TYPE)?.firstOrNull()?.toInt()?.and(0xFF) else null
            return CarCheck(supported, checkedUpTo, fuelType)
        }

        private suspend fun ask(driver: Elm327Driver, pid: Int): ByteArray? = try {
            driver.requestPid("01%02X".format(pid), null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DebugFileLogger.i("CarCheck", "01%02X: ${e.message}".format(pid))
            null
        }

        /**
         * [data] is a 32-bit map, first bit = [base] + 1. When several modules answer, theirs follow,
         * each still behind its own "41 [base]"; a PID counts if any module has it.
         */
        internal fun parseSupport(base: Int, data: ByteArray): Set<Int> {
            val pids = mutableSetOf<Int>()
            var at = 0
            while (at + 4 <= data.size) {
                for (bit in 0 until 32) {
                    if ((data[at + bit / 8].toInt() shr (7 - bit % 8)) and 1 == 1) pids += base + bit + 1
                }
                at += 4
                if (at + 2 > data.size || data[at] != 0x41.toByte() || data[at + 1] != base.toByte()) break
                at += 2
            }
            return pids
        }
    }
}
