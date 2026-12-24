package com.evcompanion.core.efficiency

/** A combustion car's fuel figures for the telemetry packet; null = not known. */
data class FuelReadings(
    val litersPerHour: Double? = null,
    val instantLPer100Km: Double? = null,
    val tripLPer100Km: Double? = null,
    val cumulativeLiters: Double? = null,
)

/** Keeps [FuelUsedCounter]'s total for each adapter across restarts. */
interface FuelUsedStore {
    fun load(adapterKey: String): Double?
    fun save(adapterKey: String, liters: Double)

    /** Forgets everything with the process. */
    object None : FuelUsedStore {
        override fun load(adapterKey: String): Double? = null
        override fun save(adapterKey: String, liters: Double) = Unit
    }
}

/**
 * Liters burned while the app was reading the car, one ever-growing total per adapter - the fuel
 * counterpart of a battery's lifetime discharge counter. No trip or reconnect resets it.
 */
class FuelUsedCounter(private val store: FuelUsedStore) {
    private var key: String? = null
    private var liters: Double? = null
    private var saved: Double? = null
    private var savedAtMs: Long? = null
    private var lastMs: Long? = null

    /**
     * The total as last saved, up to [SAVE_INTERVAL_MS] behind: a restart then can't come back with
     * less than somebody was told. Null until the car has reported any fuel burn.
     */
    val total: Double? @Synchronized get() = saved

    @Synchronized
    fun start(adapterKey: String) {
        flush()
        key = adapterKey
        liters = store.load(adapterKey)?.takeIf { it.isFinite() && it >= 0.0 }
        saved = liters
        savedAtMs = null
        lastMs = null
    }

    /** Idling counts too. A gap longer than [MAX_GAP_MS] is a polling stall, not driving we saw. */
    @Synchronized
    fun update(litersPerHour: Double?, nowMs: Long) {
        if (litersPerHour == null || !litersPerHour.isFinite() || litersPerHour < 0.0) {
            lastMs = null
            return
        }
        val dtMs = lastMs?.let { nowMs - it } ?: 0L
        lastMs = nowMs
        liters = (liters ?: 0.0) + if (dtMs in 1..MAX_GAP_MS) litersPerHour * dtMs / 3_600_000.0 else 0.0
        if (savedAtMs.let { it == null || nowMs - it >= SAVE_INTERVAL_MS }) {
            flush()
            savedAtMs = nowMs
        }
    }

    private fun flush() {
        val now = liters ?: return
        if (now == saved) return
        key?.let { store.save(it, now) }
        saved = now
    }

    companion object {
        const val MAX_GAP_MS = 10_000L
        const val SAVE_INTERVAL_MS = 2_000L
    }
}
