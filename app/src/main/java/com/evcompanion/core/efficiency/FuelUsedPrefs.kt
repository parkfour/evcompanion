package com.evcompanion.core.efficiency

import android.content.Context
import com.evcompanion.core.obd.ReplayObdTransport

/** [FuelUsedStore] on disk. A replayed drive burned no fuel, so it isn't kept. */
class FuelUsedPrefs(context: Context) : FuelUsedStore {
    private val prefs = context.getSharedPreferences("fuel_used", Context.MODE_PRIVATE)

    override fun load(adapterKey: String): Double? =
        if (prefs.contains(adapterKey)) Double.fromBits(prefs.getLong(adapterKey, 0L)) else null

    override fun save(adapterKey: String, liters: Double) {
        if (adapterKey.startsWith(ReplayObdTransport.ADDRESS_PREFIX)) return
        prefs.edit().putLong(adapterKey, liters.toRawBits()).apply()
    }
}
