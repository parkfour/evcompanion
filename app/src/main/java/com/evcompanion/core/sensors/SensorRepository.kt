package com.evcompanion.core.sensors

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * A device the user picked. [label] prefixes its value names ("BM6" -> "BM6 Voltage"), so it's
 * fixed at claim time. Devices are only ever used once claimed - a neighbour's sensor broadcasts
 * just like yours, so nothing is auto-chosen.
 */
data class ClaimedSensor(val address: String, val driverId: String, val label: String)

// File name kept from the BM6-only days so an existing BM6 pick carries over (see LEGACY_BM6_KEY).
private val Context.sensorDataStore by preferencesDataStore(name = "bm6_device_prefs")
private val CLAIMS_KEY = stringPreferencesKey("claimed_sensors")
private val LEGACY_BM6_KEY = stringPreferencesKey("bm6_address")

class SensorRepository(private val context: Context) {
    val claims: Flow<List<ClaimedSensor>> = context.sensorDataStore.data.map { prefs ->
        prefs[CLAIMS_KEY]?.let(::decode)
            ?: prefs[LEGACY_BM6_KEY]?.let { listOf(ClaimedSensor(it, Bm6Driver.id, Bm6Driver.label)) }
            ?: emptyList()
    }

    suspend fun save(claims: List<ClaimedSensor>) {
        context.sensorDataStore.edit {
            it[CLAIMS_KEY] = encode(claims)
            it.remove(LEGACY_BM6_KEY)
        }
    }

    companion object {
        // One "driverId|address|label" per line - labels are generated, never contain '|'.
        internal fun encode(claims: List<ClaimedSensor>) =
            claims.joinToString("\n") { "${it.driverId}|${it.address}|${it.label}" }

        internal fun decode(text: String): List<ClaimedSensor> = text.lines().mapNotNull { line ->
            val parts = line.split("|")
            if (parts.size == 3) ClaimedSensor(parts[1], parts[0], parts[2]) else null
        }
    }
}
