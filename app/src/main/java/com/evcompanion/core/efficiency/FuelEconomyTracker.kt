package com.evcompanion.core.efficiency

import com.evcompanion.core.vehicle.VehicleProfile.FuelType

/** Instant and trip fuel economy of a combustion car, from road speed and fuel burn. */
class FuelEconomyTracker {
    /** Economy in US mpg; null = not known, shown as "--". */
    data class Snapshot(
        val instantMpg: Double?,
        val tripMpg: Double?,
        val tripMiles: Double,
        val tripLiters: Double?,
    )

    private var miles = 0.0
    private var fuelMiles = 0.0
    private var liters = 0.0
    private var lastMs: Long? = null

    // reset() and update() come from different coroutines.
    @Synchronized
    fun reset() {
        miles = 0.0
        fuelMiles = 0.0
        liters = 0.0
        lastMs = null
    }

    @Synchronized
    fun update(speedMph: Double?, litersPerHour: Double?, nowMs: Long): Snapshot {
        val dtMs = lastMs?.let { nowMs - it } ?: 0L
        lastMs = nowMs
        // A long gap is a polling stall, not driving we saw.
        if (speedMph != null && dtMs in 1..MAX_GAP_MS) {
            val hours = dtMs / 3_600_000.0
            miles += speedMph * hours
            // The average only counts distance whose fuel was measured too.
            if (litersPerHour != null) {
                fuelMiles += speedMph * hours
                liters += litersPerHour * hours
            }
        }
        return Snapshot(
            instantMpg = if (speedMph == null || litersPerHour == null) null else mpg(speedMph, litersPerHour),
            tripMpg = if (fuelMiles >= MIN_TRIP_MILES && liters > 0.0) mpg(fuelMiles, liters) else null,
            tripMiles = miles,
            tripLiters = liters.takeIf { it > 0.0 },
        )
    }

    companion object {
        private const val MAX_GAP_MS = 10_000L
        private const val MIN_TRIP_MILES = 0.1
        private const val LITERS_PER_US_GALLON = 3.785411784
        /** Coasting burns nothing, which would be infinite. */
        private const val MAX_MPG = 999.0

        // Stoichiometric air-fuel ratio, and grams per liter.
        private const val GASOLINE_AFR = 14.7
        private const val GASOLINE_DENSITY = 745.0
        private const val DIESEL_AFR = 14.5
        private const val DIESEL_DENSITY = 832.0

        private fun mpg(distanceMiles: Double, liters: Double): Double = when {
            distanceMiles <= 0.0 -> 0.0
            liters <= 0.0 -> MAX_MPG
            else -> (distanceMiles / (liters / LITERS_PER_US_GALLON)).coerceAtMost(MAX_MPG)
        }

        /**
         * Fuel burn in L/h: the car's own figure if it has one, else worked out from the air it
         * breathes ([mafGramsPerSecond]). A gasoline engine holds its mixture at stoichiometric;
         * a diesel runs anywhere from there to several times leaner, so without its commanded
         * [lambda] the air flow says nothing about fuel and the answer is null.
         */
        fun litersPerHour(fuelRate: Double?, mafGramsPerSecond: Double?, lambda: Double?, fuel: FuelType): Double? {
            if (fuelRate != null) return fuelRate.takeIf { it >= 0.0 }
            if (mafGramsPerSecond == null || mafGramsPerSecond < 0.0) return null
            return when (fuel) {
                FuelType.GASOLINE -> mafGramsPerSecond * 3600 / GASOLINE_AFR / GASOLINE_DENSITY
                FuelType.DIESEL -> lambda?.takeIf { it > 0.0 }
                    ?.let { mafGramsPerSecond * 3600 / (DIESEL_AFR * it) / DIESEL_DENSITY }
            }
        }
    }
}
