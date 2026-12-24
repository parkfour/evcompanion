package com.evcompanion.core.adapters

import org.json.JSONArray
import org.json.JSONObject

enum class AdapterTransport { CLASSIC, BLE }

/** Everything that makes the app fit one car. A null JSON means "whatever is bundled for the preset". */
data class CarSetup(
    val presetId: String,
    val profileJson: String? = null,
    val dashboardJson: String? = null,
)

/** One OBD-II adapter and the car it lives in. */
data class SavedAdapter(
    val address: String,
    val transport: AdapterTransport,
    val setup: CarSetup,
    /** The name the user gave this car; null shows the preset or Bluetooth name instead. */
    val label: String? = null,
    val bluetoothName: String? = null,
    val lastConnectedAt: Long = 0L,
) {
    val key: String get() = AdapterKey.of(address, transport)
}

/** What the polling engine and service pass around: "AA:BB:CC:DD:EE:FF|BLE". Replay addresses pass through as they are. */
object AdapterKey {
    fun of(address: String, transport: AdapterTransport) = "$address|${transport.name}"

    fun address(key: String): String = if (transport(key) == null) key else key.substringBeforeLast('|')

    fun transport(key: String): AdapterTransport? =
        AdapterTransport.entries.firstOrNull { key.endsWith("|${it.name}") }
}

/** The saved list itself: at most [MAX], one entry per address + transport. */
object SavedAdapters {
    const val MAX = 10

    /** Most recently connected first - the order automatic reconnecting tries them in. */
    fun mostRecentFirst(list: List<SavedAdapter>): List<SavedAdapter> = list.sortedByDescending { it.lastConnectedAt }

    /** [list] with [adapter] added or updated, or null when it is new and there's no room for it. */
    fun put(list: List<SavedAdapter>, adapter: SavedAdapter): List<SavedAdapter>? = when {
        list.any { it.key == adapter.key } -> list.map { if (it.key == adapter.key) adapter else it }
        list.size >= MAX -> null
        else -> list + adapter
    }

    fun encode(list: List<SavedAdapter>): String = JSONArray(
        list.map { a ->
            JSONObject()
                .put("address", a.address)
                .put("transport", a.transport.name)
                .put("presetId", a.setup.presetId)
                .putOpt("profileJson", a.setup.profileJson)
                .putOpt("dashboardJson", a.setup.dashboardJson)
                .putOpt("label", a.label)
                .putOpt("bluetoothName", a.bluetoothName)
                .put("lastConnectedAt", a.lastConnectedAt)
        },
    ).toString()

    /** Entries that can't be read are dropped rather than losing the whole list. */
    fun decode(text: String): List<SavedAdapter> {
        val array = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            fun text(key: String) = o.optString(key).takeIf { it.isNotBlank() }
            SavedAdapter(
                address = text("address") ?: return@mapNotNull null,
                transport = AdapterTransport.entries.firstOrNull { it.name == text("transport") } ?: AdapterTransport.CLASSIC,
                setup = CarSetup(text("presetId") ?: return@mapNotNull null, text("profileJson"), text("dashboardJson")),
                label = text("label"),
                bluetoothName = text("bluetoothName"),
                lastConnectedAt = o.optLong("lastConnectedAt"),
            )
        }.distinctBy { it.key }.take(MAX)
    }
}
