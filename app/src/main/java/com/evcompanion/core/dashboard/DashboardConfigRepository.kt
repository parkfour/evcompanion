package com.evcompanion.core.dashboard

import android.content.Context
import android.util.Log
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Loads the dashboard layout from `assets/dashboards/default.json` on startup, unless the user
 * has imported their own JSON (e.g. picked via the phone UI's file picker) - that's saved to
 * `filesDir/dashboards/override.json` and stays in effect across restarts until [clearOverride],
 * so someone with a different car can tune a layout and keep it.
 */
class DashboardConfigRepository(private val context: Context) {

    /**
     * Combustion cars have their own default layout, and so their own override: an imported EV
     * layout would show a gas car nothing.
     */
    @Volatile
    private var isIce = false
    private val overrideFile: File get() = overrideFile(isIce)
    private val defaultAssetPath: String get() = if (isIce) ICE_ASSET_PATH else DEFAULT_ASSET_PATH

    private fun overrideFile(ice: Boolean) =
        File(context.filesDir, if (ice) "dashboards/override_ice.json" else "dashboards/override.json")

    /** Switches between the EV and combustion layouts; also picks up a changed override file. */
    suspend fun use(ice: Boolean) {
        isIce = ice
        reload()
    }

    /** The imported layout for that kind of car, or null when the bundled one is in use. */
    suspend fun overrideText(ice: Boolean): String? = withContext(Dispatchers.IO) {
        overrideFile(ice).takeIf { it.exists() }?.readText()
    }

    /** Replaces the imported layout for that kind of car (null: bundled); [use] or [reload] then shows it. */
    suspend fun setOverrideText(ice: Boolean, jsonText: String?) = withContext(Dispatchers.IO) {
        val file = overrideFile(ice)
        if (jsonText == null) {
            file.delete()
        } else {
            file.parentFile?.mkdirs()
            file.writeText(jsonText)
        }
        Unit
    }

    private val _activeConfig = MutableStateFlow<DashboardConfig?>(null)
    val activeConfig: StateFlow<DashboardConfig?> = _activeConfig.asStateFlow()

    private val _overrideWarnings = MutableStateFlow<List<String>>(emptyList())
    /** Warnings from the active override (import or saved) - e.g. to surface in the phone UI. */
    val overrideWarnings: StateFlow<List<String>> = _overrideWarnings.asStateFlow()

    private val _isOverridden = MutableStateFlow(false)
    val isOverridden: StateFlow<Boolean> = _isOverridden.asStateFlow()

    // One at a time, so a reload started for the previous car can't finish last.
    private val reloadLock = Mutex()

    suspend fun reload() = reloadLock.withLock { load() }

    private suspend fun load() = withContext(Dispatchers.IO) {
        // Caught rather than left to propagate: this runs fire-and-forget from AppContainer's
        // init (and from clearOverride), with no CoroutineExceptionHandler installed anywhere -
        // an uncaught exception here (e.g. the asset somehow missing) would otherwise crash the
        // whole app on startup instead of just leaving the dashboard unconfigured.
        if (overrideFile.exists()) {
            val result = runCatching { DashboardConfigParser.parse(overrideFile.readText()) }
                .onFailure { Log.e(TAG, "Failed to load saved override", it) }
                .getOrNull()
            if (result?.config != null) {
                _activeConfig.value = result.config
                _isOverridden.value = true
                _overrideWarnings.value = result.warnings
                return@withContext
            }
        }
        try {
            val text = context.assets.open(defaultAssetPath).bufferedReader().use { it.readText() }
            val result = DashboardConfigParser.parse(text)
            result.warnings.forEach { Log.w(TAG, "$defaultAssetPath: $it") }
            _activeConfig.value = result.config
            _isOverridden.value = false
            _overrideWarnings.value = emptyList()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load $defaultAssetPath", e)
        }
    }

    /**
     * Parses [jsonText] and, if it yields any usable config, makes it the active one and saves it
     * as the override - see the class doc. Returns the parse warnings either way, so the caller can show them
     * even on success (a config can load with some tiles skipped and still be "successful" enough
     * to use - same leniency as [DashboardConfigParser]).
     */
    suspend fun importOverride(jsonText: String): List<String> = withContext(Dispatchers.IO) {
        val result = DashboardConfigParser.parse(jsonText)
        _overrideWarnings.value = result.warnings
        if (result.config != null) {
            overrideFile.parentFile?.mkdirs()
            overrideFile.writeText(jsonText)
            _activeConfig.value = result.config
            _isOverridden.value = true
        }
        result.warnings
    }

    /** Deletes the saved override and reverts to the bundled default without a restart. */
    suspend fun clearOverride() {
        withContext(Dispatchers.IO) { overrideFile.delete() }
        reload()
    }

    /** Returns the asset path of a bundled dashboard tailored for [presetId], if any. */
    fun getBundledDashboardAssetForPreset(presetId: String?): String? = when (presetId) {
        "hyundai_kona_ev_64kwh", "kia_niro_ev_64kwh", "kia_soul_ev_64kwh" -> "dashboards/hyundai_kona_ev_64kwh.json"
        "kia_ev9_awd_99kwh" -> "dashboards/kia_ev9_awd_99kwh.json"
        "genesis_gv60_awd" -> "dashboards/genesis_gv60_awd.json"
        "ford_mustang_mache" -> "dashboards/ford_mustang_mache.json"
        "ford_f150_lightning" -> "dashboards/ford_f150_lightning.json"
        "vw_id4_82kwh" -> "dashboards/vw_id4_82kwh.json"
        "chevy_bolt_ev_65kwh", "chevy_equinox_ev_85kwh", "porsche_taycan_93kwh", "polestar_2_78kwh",
        "bmw_i4_84kwh" -> "dashboards/obdb_ev.json"
        "ioniq5_awd_77kwh", "ioniq5_rwd_77kwh", "ioniq6_awd_77kwh", "kia_ev6_awd_77kwh",
        "hyundai_kona_ev_2024_65kwh" -> DEFAULT_ASSET_PATH
        "generic_obd2_gas", "generic_obd2_diesel", "generic_obd2_hybrid" -> ICE_ASSET_PATH
        else -> null
    }

    /** True if a vehicle-specific layout is bundled for [presetId] distinct from default.json. */
    fun hasBundledDashboardForPreset(presetId: String?): Boolean {
        val asset = getBundledDashboardAssetForPreset(presetId)
        return asset != null && asset != defaultAssetPath
    }

    /**
     * Applies the vehicle-tailored bundled dashboard for [presetId], or reverts to default.json
     * if none or base E-GMP.
     */
    suspend fun applyBundledDashboard(presetId: String?): Boolean = withContext(Dispatchers.IO) {
        val assetPath = getBundledDashboardAssetForPreset(presetId) ?: return@withContext false
        if (assetPath == defaultAssetPath) {
            clearOverride()
            return@withContext true
        }
        try {
            val jsonText = context.assets.open(assetPath).bufferedReader().use { it.readText() }
            importOverride(jsonText)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to apply bundled dashboard from $assetPath", e)
            false
        }
    }

    /** Returns the base bundled default dashboard config without modifying repository state. */
    suspend fun getDefaultConfig(): DashboardConfig? = withContext(Dispatchers.IO) {
        try {
            val text = context.assets.open(defaultAssetPath).bufferedReader().use { it.readText() }
            DashboardConfigParser.parse(text).config
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse default config", e)
            null
        }
    }

    /** Returns the raw JSON text of whichever dashboard configuration is currently active. */
    suspend fun getActiveConfigJsonText(): String = withContext(Dispatchers.IO) {
        if (overrideFile.exists()) {
            overrideFile.readText()
        } else {
            try {
                context.assets.open(defaultAssetPath).bufferedReader().use { it.readText() }
            } catch (e: Exception) {
                "{}"
            }
        }
    }

    companion object {
        private const val TAG = "DashboardConfigRepository"
        private const val DEFAULT_ASSET_PATH = "dashboards/default.json"
        private const val ICE_ASSET_PATH = "dashboards/ice_default.json"
    }
}
