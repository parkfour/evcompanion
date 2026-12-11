package com.evcompanion.core.dashboard

import android.content.Context
import android.util.Log
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Loads the dashboard layout from `assets/dashboards/default.json` on startup, unless the user
 * has imported their own JSON (e.g. picked via the phone UI's file picker) - that's saved to
 * `filesDir/dashboards/override.json` and stays in effect across restarts until [clearOverride],
 * so someone with a different car can tune a layout and keep it.
 */
class DashboardConfigRepository(private val context: Context) {

    private val overrideFile: File by lazy { File(context.filesDir, "dashboards/override.json") }

    private val _activeConfig = MutableStateFlow<DashboardConfig?>(null)
    val activeConfig: StateFlow<DashboardConfig?> = _activeConfig.asStateFlow()

    private val _overrideWarnings = MutableStateFlow<List<String>>(emptyList())
    /** Warnings from the active override (import or saved) - e.g. to surface in the phone UI. */
    val overrideWarnings: StateFlow<List<String>> = _overrideWarnings.asStateFlow()

    private val _isOverridden = MutableStateFlow(false)
    val isOverridden: StateFlow<Boolean> = _isOverridden.asStateFlow()

    suspend fun reload() = withContext(Dispatchers.IO) {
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
            val text = context.assets.open(DEFAULT_ASSET_PATH).bufferedReader().use { it.readText() }
            val result = DashboardConfigParser.parse(text)
            result.warnings.forEach { Log.w(TAG, "default.json: $it") }
            _activeConfig.value = result.config
            _isOverridden.value = false
            _overrideWarnings.value = emptyList()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load $DEFAULT_ASSET_PATH", e)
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
        else -> null
    }

    /** True if a vehicle-specific layout is bundled for [presetId] distinct from default.json. */
    fun hasBundledDashboardForPreset(presetId: String?): Boolean {
        val asset = getBundledDashboardAssetForPreset(presetId)
        return asset != null && asset != DEFAULT_ASSET_PATH
    }

    /**
     * Applies the vehicle-tailored bundled dashboard for [presetId], or reverts to default.json
     * if none or base E-GMP.
     */
    suspend fun applyBundledDashboard(presetId: String?): Boolean = withContext(Dispatchers.IO) {
        val assetPath = getBundledDashboardAssetForPreset(presetId) ?: return@withContext false
        if (assetPath == DEFAULT_ASSET_PATH) {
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
            val text = context.assets.open(DEFAULT_ASSET_PATH).bufferedReader().use { it.readText() }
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
                context.assets.open(DEFAULT_ASSET_PATH).bufferedReader().use { it.readText() }
            } catch (e: Exception) {
                "{}"
            }
        }
    }

    companion object {
        private const val TAG = "DashboardConfigRepository"
        private const val DEFAULT_ASSET_PATH = "dashboards/default.json"
    }
}
