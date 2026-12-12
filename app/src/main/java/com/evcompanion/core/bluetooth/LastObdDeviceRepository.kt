package com.evcompanion.core.bluetooth

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.lastObdDeviceDataStore by preferencesDataStore(name = "last_obd_device_prefs")
private val AUTO_CONNECT_PAUSED_KEY = booleanPreferencesKey("auto_connect_paused")
private val LAST_DEVICE_ADDRESS_KEY = stringPreferencesKey("last_device_address")

/**
 * Remembers the last OBD adapter address a connection actually succeeded on (data flowed, not
 * just the transport socket opening - see PollingEngine.connect), so the app can try it again
 * automatically on the next launch instead of making the driver re-pick it from the Connect
 * screen every time.
 */
class LastObdDeviceRepository(private val context: Context) {
    val lastDeviceAddress: Flow<String?> = context.lastObdDeviceDataStore.data.map { it[LAST_DEVICE_ADDRESS_KEY] }

    /** The adapter to reconnect to without being asked - null if none yet, or the user disconnected it. */
    val autoConnectAddress: Flow<String?> = context.lastObdDeviceDataStore.data.map { prefs ->
        prefs[LAST_DEVICE_ADDRESS_KEY].takeIf { prefs[AUTO_CONNECT_PAUSED_KEY] != true }
    }

    /** Paused when the user disconnects, resumed when they connect again. */
    suspend fun setAutoConnectPaused(paused: Boolean) {
        context.lastObdDeviceDataStore.edit { it[AUTO_CONNECT_PAUSED_KEY] = paused }
    }

    suspend fun save(address: String) {
        context.lastObdDeviceDataStore.edit { it[LAST_DEVICE_ADDRESS_KEY] = address }
    }
}
