package com.evcompanion.core.adapters

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.map

// The file and the two old keys are from when only one adapter was remembered.
private val Context.adapterDataStore by preferencesDataStore(name = "last_obd_device_prefs")
private val PAUSED_KEY = booleanPreferencesKey("auto_connect_paused")
private val LEGACY_ADDRESS_KEY = stringPreferencesKey("last_device_address")
private val ADAPTERS_KEY = stringPreferencesKey("saved_adapters")

class AdapterDataStore(private val context: Context) : AdapterStore {

    override val stored = context.adapterDataStore.data.map(::read)

    override suspend fun update(change: (StoredAdapters) -> StoredAdapters) {
        context.adapterDataStore.edit { prefs ->
            val new = change(read(prefs))
            prefs[PAUSED_KEY] = new.paused
            new.adapters?.let { prefs[ADAPTERS_KEY] = SavedAdapters.encode(it) }
        }
    }

    private fun read(prefs: androidx.datastore.preferences.core.Preferences) = StoredAdapters(
        adapters = prefs[ADAPTERS_KEY]?.let(SavedAdapters::decode),
        paused = prefs[PAUSED_KEY] ?: false,
        legacyAddress = prefs[LEGACY_ADDRESS_KEY],
    )
}
