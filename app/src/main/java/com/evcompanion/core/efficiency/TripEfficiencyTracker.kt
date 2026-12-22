package com.evcompanion.core.efficiency

/**
 * Tracks trip average and smoothed instantaneous efficiency (mi/kWh) derived directly
 * from BMS high-voltage cumulative energy counters and vehicle speed.
 */
class TripEfficiencyTracker(
    private val emaAlpha: Double = 0.25,
) {
    data class EfficiencySnapshot(
        val tripAverageMiPerKwh: Double?,
        val instantMiPerKwh: Double?,
        val isRegen: Boolean,
        val tripDistanceMiles: Double?,
        val tripNetKwh: Double?,
        val tripRegenKwh: Double?,
    )

    private var startOdometerMiles: Double? = null
    private var startCumDischargedKwh: Double? = null
    private var startCumChargedKwh: Double? = null
    private var smoothedInstantMiPerKwh: Double? = null
    private var lastCumChargedKwh: Double? = null

    // Odometers report whole miles/km, so between ticks the distance is filled in from speed.
    private var lastOdometerMiles: Double? = null
    private var odometerTicks = 0
    private var distanceAtLastTickMiles = 0.0
    private var sinceTickMiles = 0.0
    private var lastUpdateMs: Long? = null
    private var lastTripDistanceMiles = 0.0
    private var pendingOdometerJump: Double? = null

    // reset() comes from the Route Planner binder thread, update() from the poll loop.
    @Synchronized
    fun reset() {
        startOdometerMiles = null
        startCumDischargedKwh = null
        startCumChargedKwh = null
        smoothedInstantMiPerKwh = null
        lastCumChargedKwh = null
        lastOdometerMiles = null
        odometerTicks = 0
        distanceAtLastTickMiles = 0.0
        sinceTickMiles = 0.0
        lastUpdateMs = null
        lastTripDistanceMiles = 0.0
        pendingOdometerJump = null
    }

    /**
     * Updates tracker with latest readings and returns calculated efficiency.
     *
     * @param speedMph Current vehicle speed in mph.
     * @param batteryPowerKw Net battery power in kW (positive = discharging, negative = regen).
     * @param cumDischargedKwh BMS Cumulative Energy Discharged in kWh.
     * @param cumChargedKwh BMS Cumulative Energy Charged in kWh.
     * @param odometerMiles Freshly polled odometer in miles, null when it wasn't polled this time.
     * @param nowMs Sample time; with it, speed fills in the distance between whole-unit odometer
     *   ticks. Without it the trip distance moves in odometer steps.
     */
    @Synchronized
    fun update(
        speedMph: Double?,
        batteryPowerKw: Double?,
        cumDischargedKwh: Double?,
        cumChargedKwh: Double?,
        odometerMiles: Double?,
        nowMs: Long? = null,
    ): EfficiencySnapshot {
        // Initialize baseline cumulative counters on first receipt
        if (startCumDischargedKwh == null && cumDischargedKwh != null && cumDischargedKwh > 0.0) {
            startCumDischargedKwh = cumDischargedKwh
        }
        if (startCumChargedKwh == null && cumChargedKwh != null && cumChargedKwh > 0.0) {
            startCumChargedKwh = cumChargedKwh
        }
        if (startOdometerMiles == null && odometerMiles != null && odometerMiles > 0.0) {
            startOdometerMiles = odometerMiles
        }

        // Charged-counter growth while stopped can't be regen - it's a plug-in charge stop. Shift the
        // baseline past it so the trip's net energy (and so its average) only counts driving.
        val prevCharged = lastCumChargedKwh
        if (cumChargedKwh != null && cumChargedKwh > 0.0) {
            if (prevCharged != null && startCumChargedKwh != null && (speedMph ?: 0.0) < 1.5 && cumChargedKwh > prevCharged) {
                startCumChargedKwh = startCumChargedKwh!! + (cumChargedKwh - prevCharged)
            }
            lastCumChargedKwh = cumChargedKwh
        }

        // 1. Calculate trip distance & energy
        val tripDist = tripDistance(speedMph, odometerMiles, nowMs)

        val deltaDischarge = if (cumDischargedKwh != null && startCumDischargedKwh != null) {
            (cumDischargedKwh - startCumDischargedKwh!!).coerceAtLeast(0.0)
        } else 0.0

        val deltaCharge = if (cumChargedKwh != null && startCumChargedKwh != null) {
            (cumChargedKwh - startCumChargedKwh!!).coerceAtLeast(0.0)
        } else 0.0

        val netTripKwh = (deltaDischarge - deltaCharge)

        // 2. Trip Average mi/kWh
        val tripAverage = if (tripDist != null && tripDist >= 0.1 && netTripKwh >= 0.05) {
            (tripDist / netTripKwh).coerceIn(0.1, 25.0)
        } else null

        // 3. Instantaneous mi/kWh
        var isRegen = false
        val instant = if (batteryPowerKw != null && speedMph != null) {
            when {
                batteryPowerKw < -0.5 -> {
                    isRegen = true
                    null
                }
                speedMph < 1.5 || batteryPowerKw <= 0.2 -> {
                    0.0
                }
                else -> {
                    val rawInstant = (speedMph / batteryPowerKw).coerceIn(0.1, 20.0)
                    val prev = smoothedInstantMiPerKwh
                    val smoothed = if (prev == null || prev == 0.0) {
                        rawInstant
                    } else {
                        (1.0 - emaAlpha) * prev + emaAlpha * rawInstant
                    }
                    smoothedInstantMiPerKwh = smoothed
                    smoothed
                }
            }
        } else null

        return EfficiencySnapshot(
            tripAverageMiPerKwh = tripAverage,
            instantMiPerKwh = instant,
            isRegen = isRegen,
            tripDistanceMiles = tripDist,
            tripNetKwh = if (startCumDischargedKwh != null) netTripKwh else null,
            tripRegenKwh = if (startCumChargedKwh != null) deltaCharge else null,
        )
    }

    /**
     * Odometer distance since the start, plus speed integrated since the last odometer tick.
     * The first tick only counts what was driven since the start (the start was mid-unit), and
     * the result never goes backwards when the integrated speed ran a little ahead of a tick.
     */
    private fun tripDistance(speedMph: Double?, odometerMiles: Double?, nowMs: Long?): Double? {
        val prevMs = lastUpdateMs
        lastUpdateMs = nowMs
        if (nowMs != null && prevMs != null && speedMph != null && speedMph > 0.0) {
            val dtMs = nowMs - prevMs
            // A long gap is a polling stall, not driving we saw; the next tick catches it up.
            if (dtMs in 1..MAX_INTEGRATION_GAP_MS) sinceTickMiles += speedMph * dtMs / 3_600_000.0
        }
        val start = startOdometerMiles ?: return null
        val last = lastOdometerMiles ?: start
        val odometerMiles = plausibleOdometer(odometerMiles, last)
        if (odometerMiles != null && odometerMiles > last) {
            val step = odometerMiles - last
            val integrated = nowMs != null && odometerTicks == 0 && sinceTickMiles > 0.0
            // The start was less than a unit before the first tick, so at least step - 1 was driven
            // even if a stall kept it out of the integral.
            distanceAtLastTickMiles += if (integrated) sinceTickMiles.coerceIn(step - 1.0, step) else step
            odometerTicks++
            sinceTickMiles = 0.0
        }
        lastOdometerMiles = maxOf(last, odometerMiles ?: last)
        // ponytail: capped at one mile between ticks; a km odometer ticks every 0.62 mi anyway.
        val dist = distanceAtLastTickMiles + sinceTickMiles.coerceAtMost(1.0)
        lastTripDistanceMiles = maxOf(lastTripDistanceMiles, dist)
        return lastTripDistanceMiles
    }

    /**
     * The cluster sometimes answers the odometer PID with another frame's bytes (2026-12-17 charge
     * stop: 5513756, 90888, 655615 km), and since distance only ever grows, one such reading used
     * to add thousands of miles to the trip for good. A jump of more than [MAX_ODOMETER_STEP] is
     * only taken once the next reading repeats it - garbage doesn't repeat, a polling gap does.
     */
    private fun plausibleOdometer(odometerMiles: Double?, last: Double): Double? {
        if (odometerMiles == null) return null // not polled: keep waiting for the next reading
        if (odometerMiles - last <= MAX_ODOMETER_STEP) {
            pendingOdometerJump = null
            return odometerMiles
        }
        val pending = pendingOdometerJump
        pendingOdometerJump = odometerMiles
        return if (pending != null && kotlin.math.abs(odometerMiles - pending) <= MAX_ODOMETER_STEP) odometerMiles else null
    }

    private companion object {
        const val MAX_INTEGRATION_GAP_MS = 10_000L
        const val MAX_ODOMETER_STEP = 2.0
    }
}
