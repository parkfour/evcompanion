package com.evcompanion.core.adapters

import com.evcompanion.core.debug.DebugFileLogger
import com.evcompanion.core.obd.ReplayObdTransport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What is on disk. [adapters] is null until this version first writes it - see [AdapterGarage] on migration. */
data class StoredAdapters(
    val adapters: List<SavedAdapter>? = null,
    /** The user tapped Disconnect: don't reconnect until they connect again. */
    val paused: Boolean = false,
    /** The single last-working adapter that versions up to 1.0.0 remembered. */
    val legacyAddress: String? = null,
)

interface AdapterStore {
    val stored: Flow<StoredAdapters>
    suspend fun update(change: (StoredAdapters) -> StoredAdapters)
}

/** The preset, vehicle profile and dashboard the app is using right now. */
interface CarSetupSwitch {
    suspend fun current(): CarSetup

    /** What picking [presetId] in Settings would give, with any profile and dashboard imported for it. */
    suspend fun forPreset(presetId: String): CarSetup

    fun isIce(setup: CarSetup): Boolean

    /** Returns once polling actually uses [setup] - a data check against the previous car's PIDs would mislead. */
    suspend fun apply(setup: CarSetup)
}

/** An adapter being connected for the first time; saved once it delivers data. */
data class NewAdapter(
    val address: String,
    val transport: AdapterTransport,
    val bluetoothName: String?,
    val label: String?,
    val presetId: String,
)

/**
 * Ties adapters to cars. From the moment an adapter's link opens (its "session"), the app uses that
 * adapter's setup, and changes to the preset, profile or dashboard are saved back to it. Outside a
 * session they go to the only saved adapter, if there is just one and they fit it (see
 * [setupChanged]); otherwise they only affect what the next *new* adapter starts from.
 */
class AdapterGarage(
    private val store: AdapterStore,
    private val switch: CarSetupSwitch,
    private val transportOf: (String) -> AdapterTransport,
    private val now: () -> Long = System::currentTimeMillis,
) {
    val adapters: Flow<List<SavedAdapter>> = store.stored.map { SavedAdapters.mostRecentFirst(it.adapters.orEmpty()) }

    private val mutex = Mutex()
    private val _sessionKey = MutableStateFlow<String?>(null)
    /** The adapter whose setup is in use and gets the changes; stays set after a lost link. */
    val session: StateFlow<String?> = _sessionKey.asStateFlow()
    private var sessionKey: String? by _sessionKey::value
    private var pending: NewAdapter? = null

    /** Moves the one adapter older versions remembered into the list, bound to the setup in use. */
    suspend fun migrate() = mutex.withLock { migrateLocked() }

    private suspend fun migrateLocked() {
        val stored = store.stored.first()
        if (stored.adapters != null) return
        val legacy = stored.legacyAddress?.let {
            SavedAdapter(it, transportOf(it), switch.current(), lastConnectedAt = now())
        }
        store.update { if (it.adapters == null) it.copy(adapters = listOfNotNull(legacy)) else it }
    }

    /** Adapters to try without being asked, most recent first; none after the user disconnected. */
    suspend fun reconnectKeys(): List<String> = mutex.withLock {
        migrateLocked()
        val stored = store.stored.first()
        if (stored.paused) emptyList() else SavedAdapters.mostRecentFirst(stored.adapters.orEmpty()).map { it.key }
    }

    suspend fun setPaused(paused: Boolean) = store.update { it.copy(paused = paused) }

    /** Before the first connection to an adapter that isn't saved yet. */
    suspend fun prepareNew(adapter: NewAdapter) = mutex.withLock {
        migrateLocked()
        pending = adapter
        sessionKey = null
    }

    /** The link to [key] is open: put its car's setup in place before anything is asked. */
    suspend fun connecting(key: String) = mutex.withLock {
        if (key == sessionKey) return@withLock
        sessionKey = null
        if (key.startsWith(ReplayObdTransport.ADDRESS_PREFIX)) return@withLock
        migrateLocked()
        val setup = find(key)?.setup
            ?: pending?.takeIf { AdapterKey.of(it.address, it.transport) == key }?.let { new ->
                switch.forPreset(new.presetId).takeIf { it != switch.current() }
            }
        setup?.let { switch.apply(it) }
        sessionKey = key
    }

    /** Data is flowing from [key]: remember it, or mark it as the most recent one. */
    suspend fun connected(key: String): Unit = mutex.withLock {
        val transport = AdapterKey.transport(key) ?: return
        val new = pending?.takeIf { AdapterKey.of(it.address, it.transport) == key }
        val setup = switch.current()
        store.update { stored ->
            val list = stored.adapters.orEmpty()
            val known = list.firstOrNull { it.key == key }
            val adapter = known?.copy(lastConnectedAt = now())
                ?: SavedAdapter(AdapterKey.address(key), transport, setup, new?.label, new?.bluetoothName, now())
            val updated = SavedAdapters.put(list, adapter)
            if (updated == null) DebugFileLogger.w(TAG, "Already ${SavedAdapters.MAX} adapters - this one is not saved")
            stored.copy(adapters = updated ?: list)
        }
        if (new != null) pending = null
    }

    /**
     * The user changed the preset, profile or dashboard. With one car saved and none connected
     * the change is meant for that car - unless it is for the other kind of car, which means they
     * are getting ready to add a second one.
     */
    suspend fun setupChanged() = mutex.withLock {
        val setup = switch.current()
        val key = sessionKey ?: store.stored.first().adapters?.singleOrNull()
            ?.takeIf { pending == null && switch.isIce(it.setup) == switch.isIce(setup) }?.key ?: return@withLock
        updateAdapter(key) { it.copy(setup = setup) }
    }

    /** Disconnected: later setup changes no longer belong to that adapter. */
    suspend fun sessionEnded() = mutex.withLock {
        sessionKey = null
        pending = null
    }

    suspend fun rename(key: String, label: String?) = updateAdapter(key) { it.copy(label = label?.trim()?.ifBlank { null }) }

    /** Binds [key] to the setup now selected, without having to be connected to it. */
    suspend fun useCurrentSetup(key: String) = mutex.withLock {
        val setup = switch.current()
        updateAdapter(key) { it.copy(setup = setup) }
    }

    suspend fun forget(key: String) = mutex.withLock {
        if (sessionKey == key) sessionKey = null
        store.update { s -> s.copy(adapters = s.adapters?.filterNot { it.key == key }) }
    }

    private suspend fun find(key: String) = store.stored.first().adapters?.firstOrNull { it.key == key }

    private suspend fun updateAdapter(key: String, change: (SavedAdapter) -> SavedAdapter) =
        store.update { s -> s.copy(adapters = s.adapters?.map { if (it.key == key) change(it) else it }) }

    private companion object {
        const val TAG = "AdapterGarage"
    }
}
