package com.evcompanion.core.preset

import android.content.Context
import android.util.Log
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File

private val Context.presetPrefsDataStore by preferencesDataStore(name = "preset_prefs")

/** Room for the biggest OBDb signal sets (about 300 KB), not for a runaway download. */
private const val MAX_DOWNLOAD_CHARS = 512 * 1024

/** Reads at most [limit] chars, failing rather than truncating a larger file into a broken preset. */
internal fun java.io.Reader.readCapped(limit: Int): String {
    val buf = CharArray(limit + 1)
    var n = 0
    while (n < buf.size) {
        val read = read(buf, n, buf.size - n)
        if (read < 0) break
        n += read
    }
    if (n > limit) throw java.io.IOException("PID file is larger than ${limit / 1024} KB")
    return String(buf, 0, n)
}

private val BUNDLED_PRESET_NAMES = mapOf(
    "ioniq5_awd_77kwh" to "Hyundai IONIQ 5 AWD (E-GMP 800V)",
    "ioniq5_rwd_77kwh" to "Hyundai IONIQ 5 RWD (E-GMP 800V)",
    "ioniq6_awd_77kwh" to "Hyundai IONIQ 6 AWD (E-GMP 800V)",
    "kia_ev6_awd_77kwh" to "Kia EV6 AWD (E-GMP 800V)",
    "kia_ev9_awd_99kwh" to "Kia EV9 AWD 99.8kWh (E-GMP 800V)",
    "genesis_gv60_awd" to "Genesis GV60 AWD (E-GMP 800V)",
    "hyundai_kona_ev_64kwh" to "Hyundai Kona EV 64kWh (400V FWD)",
    "kia_niro_ev_64kwh" to "Kia Niro EV 64kWh (400V FWD)",
    "kia_soul_ev_64kwh" to "Kia Soul EV 64kWh (400V FWD)",
    "hyundai_kona_ev_2024_65kwh" to "Hyundai Kona Electric 2024+ 65.4kWh (2nd gen)",
    "ford_mustang_mache" to "Ford Mustang Mach-E (Ford BECM)",
    "ford_f150_lightning" to "Ford F-150 Lightning (Ford BECM)",
    "vw_id4_82kwh" to "Volkswagen ID.4 82kWh (MEB Platform)",
    "chevy_bolt_ev_65kwh" to "Chevrolet Bolt EV / EUV (2017-2023)",
    "chevy_equinox_ev_85kwh" to "Chevrolet Equinox EV 85kWh (Ultium)",
    "porsche_taycan_93kwh" to "Porsche Taycan (J1)",
    "polestar_2_78kwh" to "Polestar 2 (needs 29-bit CAN adapter)",
    "bmw_i4_84kwh" to "BMW i4 (needs ATCEA-capable adapter)",
    "generic_ev" to "Generic EV (standard SAE PIDs)",
    "generic_obd2_gas" to "Gas car (standard OBD-II)",
    "generic_obd2_diesel" to "Diesel car (standard OBD-II)",
    "generic_obd2_hybrid" to "Hybrid car (standard OBD-II)",
)

/**
 * Loads Torque-CSV presets from two sources: read-only bundled assets under `assets/presets`
 * and user-imported/authored presets under `filesDir/presets` - see [Preset]. The CSV file
 * itself doubles as the import/export format: a preset a user finds or edits elsewhere is a
 * plain CSV drop-in.
 */
class PresetRepository(private val context: Context) {

    private val userPresetsDir: File by lazy { File(context.filesDir, "presets").apply { mkdirs() } }

    private val _presets = MutableStateFlow<List<Preset>>(emptyList())
    val presets: StateFlow<List<Preset>> = _presets.asStateFlow()

    val activePresetId: Flow<String?> = context.presetPrefsDataStore.data.map { it[ACTIVE_PRESET_KEY] }

    suspend fun reload() = withContext(Dispatchers.IO) {
        val loaded = mutableListOf<Preset>()

        context.assets.list("presets")?.filter { it.endsWith(".csv") }?.forEach { fileName ->
            val text = context.assets.open("presets/$fileName").bufferedReader().use { it.readText() }
            val id = fileName.removeSuffix(".csv")
            loaded += loadPreset(id, BUNDLED_PRESET_NAMES[id] ?: prettify(id), text)
        }

        userPresetsDir.listFiles { f -> f.extension == "csv" }?.forEach { file ->
            val id = "user_${file.nameWithoutExtension}"
            loaded += loadPreset(id, prettify(file.nameWithoutExtension), file.readText())
        }

        _presets.value = loaded

        // First run: nothing is queried until a preset is active, so a first-time user who
        // only connects the adapter and never visits the Preset tab would see no data at all.
        // Default to the IONIQ 5 preset (falling back to whatever loaded first) rather than
        // requiring an explicit choice before anything works.
        if (loaded.isNotEmpty() && activePresetId.first() == null) {
            val default = loaded.firstOrNull { it.id == DEFAULT_PRESET_ID } ?: loaded.first()
            setActivePreset(default.id)
        }
    }

    suspend fun setActivePreset(id: String) = withContext(Dispatchers.IO) {
        context.presetPrefsDataStore.edit { it[ACTIVE_PRESET_KEY] = id }
    }

    /**
     * Saves [csvText] as a user preset named [fileBaseName] (overwriting one of the same name, so
     * re-importing an edited file just updates it), reloads [presets], and returns its id - or
     * null, saving nothing, if the CSV yields no usable PID rows.
     */
    suspend fun importPreset(fileBaseName: String, csvText: String): String? = withContext(Dispatchers.IO) {
        if (TorquePresetParser.parse(csvText).rows.isEmpty()) return@withContext null
        val safeName = fileBaseName.replace(Regex("[^A-Za-z0-9_-]"), "_")
        File(userPresetsDir, "$safeName.csv").writeText(csvText)
        reload()
        "user_$safeName"
    }

    /** A bundled preset's CSV, for an import to build on. */
    suspend fun bundledCsv(presetId: String): String = withContext(Dispatchers.IO) {
        context.assets.open("presets/$presetId.csv").bufferedReader().use { it.readText() }
    }

    class DownloadedFile(val name: String, val text: String)

    /** Downloads a PID file (Torque CSV or OBDb JSON) from [urlString] over HTTPS (Android blocks plain HTTP), without importing it. */
    suspend fun downloadPidFile(urlString: String, customName: String? = null): Result<DownloadedFile> = withContext(Dispatchers.IO) {
        runCatching {
            val url = java.net.URL(urlString)
            val connection = (url.openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 15_000
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "CarCompanion-Android")
            }
            val responseCode = connection.responseCode
            if (responseCode !in 200..299) {
                throw java.io.IOException("HTTP $responseCode: ${connection.responseMessage}")
            }
            val text = try {
                connection.inputStream.bufferedReader().use { it.readCapped(MAX_DOWNLOAD_CHARS) }
            } finally {
                connection.disconnect()
            }
            val derivedName = customName?.takeIf { it.isNotBlank() }
                ?: url.path.substringAfterLast('/').removeSuffix(".csv").removeSuffix(".json").takeIf { it.isNotBlank() }
                ?: "downloaded_preset"
            DownloadedFile(derivedName, text)
        }
    }

    suspend fun deleteUserPreset(id: String) = withContext(Dispatchers.IO) {
        val baseName = id.removePrefix("user_")
        File(userPresetsDir, "$baseName.csv").delete()
        // Deleting the active preset would otherwise leave nothing polled - clear it so reload()
        // falls back to the bundled default.
        context.presetPrefsDataStore.edit { if (it[ACTIVE_PRESET_KEY] == id) it.remove(ACTIVE_PRESET_KEY) }
        reload()
    }

    private fun loadPreset(id: String, displayName: String, csvText: String): Preset {
        val result = TorquePresetParser.parse(csvText)
        result.warnings.forEach { Log.w(TAG, "Preset '$id': $it") }
        return Preset(id, displayName, result.rows)
    }

    private fun prettify(id: String): String =
        id.replace('_', ' ').replaceFirstChar { it.uppercase() }

    companion object {
        private const val TAG = "PresetRepository"
        const val DEFAULT_PRESET_ID = "ioniq5_awd_77kwh"
        private val ACTIVE_PRESET_KEY = stringPreferencesKey("active_preset_id")
    }
}
