package com.evcompanion.core.efficiency

import com.evcompanion.core.vehicle.VehicleProfile.FuelType
import kotlin.math.exp

/** Instant and trip fuel economy of a combustion car, from road speed and fuel burn. */
class FuelEconomyTracker {
    /** Economy in US mpg; null = not known, shown as "--". */
    data class Snapshot(
        val instantMpg: Double?,
        val tripMpg: Double?,
        val tripMiles: Double,
        val tripLiters: Double?,
        /** Smoothed instant consumption; null while (almost) stopped. */
        val smoothedLPer100Km: Double? = null,
        /** Distance driven with the engine stopped, and its share (0-100) of the distance where that is known. */
        val engineOffMiles: Double? = null,
        val engineOffPercent: Double? = null,
    ) {
        val tripLPer100Km: Double? get() = tripMpg?.takeIf { it > 0.0 }?.let { L_PER_100KM_AT_1_MPG / it }
    }

    private var miles = 0.0
    private var fuelMiles = 0.0
    private var liters = 0.0
    private var engineKnownMiles = 0.0
    private var engineOffMiles = 0.0
    private var lastMs: Long? = null
    private var smoothKmh: Double? = null
    private var smoothLitersPerHour: Double? = null

    // reset() and update() come from different coroutines.
    @Synchronized
    fun reset() {
        miles = 0.0
        fuelMiles = 0.0
        liters = 0.0
        engineKnownMiles = 0.0
        engineOffMiles = 0.0
        lastMs = null
        smoothKmh = null
        smoothLitersPerHour = null
    }

    /**
     * [engineOff]: null = not known. A stopped engine burns nothing, whatever [measuredLitersPerHour]
     * says - many cars stop reporting fuel then, and those miles belong in the average.
     */
    @Synchronized
    fun update(speedMph: Double?, measuredLitersPerHour: Double?, nowMs: Long, engineOff: Boolean? = null): Snapshot {
        val litersPerHour = if (engineOff == true) 0.0 else measuredLitersPerHour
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
            if (engineOff != null) engineKnownMiles += speedMph * hours
            if (engineOff == true) engineOffMiles += speedMph * hours
        }
        return Snapshot(
            instantMpg = if (speedMph == null || litersPerHour == null) null else mpg(speedMph, litersPerHour),
            tripMpg = if (fuelMiles >= MIN_TRIP_MILES && liters > 0.0) mpg(fuelMiles, liters) else null,
            tripMiles = miles,
            tripLiters = liters.takeIf { it > 0.0 },
            smoothedLPer100Km = smoothed(speedMph?.let { it * KM_PER_MILE }, litersPerHour, dtMs),
            engineOffMiles = engineOffMiles.takeIf { engineKnownMiles > 0.0 },
            engineOffPercent = if (engineKnownMiles >= MIN_TRIP_MILES) engineOffMiles / engineKnownMiles * 100 else null,
        )
    }

    /** Speed and burn are smoothed apart: smoothing their ratio would let one crawl swamp the rest. */
    private fun smoothed(kmh: Double?, litersPerHour: Double?, dtMs: Long): Double? {
        if (kmh == null || litersPerHour == null || kmh < MIN_MOVING_KMH || dtMs > MAX_GAP_MS) {
            smoothKmh = null
            smoothLitersPerHour = null
            return null
        }
        val weight = 1 - exp(-dtMs.coerceAtLeast(0L) / SMOOTHING_MS)
        val speed = smoothKmh.let { if (it == null) kmh else it + weight * (kmh - it) }
        val burn = smoothLitersPerHour.let { if (it == null) litersPerHour else it + weight * (litersPerHour - it) }
        smoothKmh = speed
        smoothLitersPerHour = burn
        return burn / speed * 100
    }

    companion object {
        private const val MAX_GAP_MS = 10_000L
        private const val MIN_TRIP_MILES = 0.1
        private const val MIN_MOVING_KMH = 5.0
        private const val SMOOTHING_MS = 5_000.0
        private const val KM_PER_MILE = 1.609344
        private const val L_PER_100KM_AT_1_MPG = 235.214583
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
