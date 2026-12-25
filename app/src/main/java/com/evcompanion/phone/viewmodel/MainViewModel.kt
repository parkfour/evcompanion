package com.evcompanion.phone.viewmodel

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.evcompanion.App
import com.evcompanion.core.bluetooth.BondedDevice
import com.evcompanion.core.sensors.ClaimedSensor
import com.evcompanion.core.sensors.SensorHub
import com.evcompanion.core.feedback.FeedbackBundle
import com.evcompanion.core.feedback.FeedbackBundleBuilder
import com.evcompanion.core.feedback.FeedbackRequest
import com.evcompanion.core.obd.ObdConnectionState
import com.evcompanion.core.polling.DecodedValue
import com.evcompanion.core.polling.ObdPollingService
import com.evcompanion.core.preset.ObdbConverter
import com.evcompanion.core.preset.PidCategory
import com.evcompanion.core.preset.Preset
import com.evcompanion.core.preset.PresetCompatibilityAnalyzer
import com.evcompanion.core.preset.PresetCompatibilityReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One row of the Connect tab's saved list. */
data class SavedCar(
    val key: String,
    val address: String,
    val name: String,
    val label: String?,
    val adapterName: String,
    val presetName: String,
    val isIce: Boolean,
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val container = (application as App).container

    val presets: StateFlow<List<Preset>> = container.presetRepository.presets
    val activePresetId: StateFlow<String?> = container.presetRepository.activePresetId
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val connectionState: StateFlow<ObdConnectionState> = container.pollingEngine.connectionState
    /** Saved adapters with the car each belongs to, most recently used first; null while loading. */
    val savedCars: StateFlow<List<SavedCar>?> = combine(
        container.adapterGarage.adapters,
        container.presetRepository.presets,
    ) { adapters, presets ->
        adapters.map { a ->
            val presetName = presets.firstOrNull { it.id == a.setup.presetId }?.displayName
            SavedCar(
                key = a.key,
                address = a.address,
                name = a.label ?: presetName ?: a.bluetoothName ?: a.address,
                label = a.label,
                adapterName = a.bluetoothName ?: a.address,
                presetName = presetName ?: "Preset removed - pick another",
                isIce = container.vehicleProfileRepository.load(a.setup).isIce,
            )
        }
    }.flowOn(kotlinx.coroutines.Dispatchers.IO).stateIn(viewModelScope, SharingStarted.Eagerly, null)
    private val checkPrefs = application.getSharedPreferences("car_check", android.content.Context.MODE_PRIVATE)
    private val suggestionAnswered = MutableStateFlow(0)
    /** A preset that fits the connected car better, going by what the car reports - until answered. */
    val suggestedPreset: StateFlow<Preset?> = combine(
        container.pollingEngine.carCheck,
        container.pollingEngine.adapterKey,
        container.presetRepository.activePresetId,
        container.presetRepository.presets,
        suggestionAnswered,
    ) { check, key, activeId, presets, _ ->
        check?.betterPreset(activeId)
            ?.takeIf { checkPrefs.getString(key, null) != it }
            ?.let { id -> presets.firstOrNull { it.id == id } }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** "Keep": not suggested again for this adapter. */
    fun declineSuggestedPreset(preset: Preset) {
        checkPrefs.edit().putString(adapterKey.value ?: return, preset.id).apply()
        suggestionAnswered.value++
    }

    /** The adapter connected to or being tried. */
    val adapterKey: StateFlow<String?> = container.pollingEngine.adapterKey
    /** The adapter that setup changes are saved to - see AdapterGarage. */
    val setupSession: StateFlow<String?> = container.adapterGarage.session
    val vehicleProfile: StateFlow<com.evcompanion.core.vehicle.VehicleProfile> = container.pollingEngine.vehicleProfile
    val values: StateFlow<Map<String, DecodedValue>> = container.pollingEngine.values

    private val _bondedDevices = MutableStateFlow<List<BondedDevice>>(emptyList())
    val bondedDevices: StateFlow<List<BondedDevice>> = _bondedDevices.asStateFlow()

    private val _scannedBleDevices = MutableStateFlow<List<BondedDevice>>(emptyList())
    val scannedBleDevices: StateFlow<List<BondedDevice>> = _scannedBleDevices.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    init {
        viewModelScope.launch { container.presetRepository.reload() }
        refreshBondedDevices()
    }

    fun refreshBondedDevices() {
        _bondedDevices.value = container.bluetoothDeviceRepository.listBonded()
    }

    /** Many BLE ELM327 clones don't support classic pairing, so they never show up as "bonded". */
    fun scanForBleDevices() = viewModelScope.launch {
        _isScanning.value = true
        _scannedBleDevices.value = container.bluetoothDeviceRepository.scanForBleDevices()
        _isScanning.value = false
    }

    val claimedSensors: StateFlow<List<ClaimedSensor>> = container.sensorHub.claims
    val sensorStatus: StateFlow<Map<String, SensorHub.Status>> = container.sensorHub.status

    /** Claims the device as a [driverId] sensor and starts it right away, for immediate feedback. */
    fun claimSensor(address: String, driverId: String) = viewModelScope.launch { container.sensorHub.claim(address, driverId) }

    fun forgetSensor(address: String) = viewModelScope.launch { container.sensorHub.forget(address) }

    fun selectPreset(preset: Preset) = viewModelScope.launch {
        container.selectPreset(preset.id)
    }

    /** [key]: a saved adapter's key, or a replay address. */
    fun connect(key: String) = ObdPollingService.start(getApplication(), listOf(key))

    /** First connection to an adapter; [replacing] is the saved one that makes room for it. */
    fun connectNew(address: String, bluetoothName: String?, label: String?, presetId: String, replacing: String? = null) =
        viewModelScope.launch {
            replacing?.let { container.forgetAdapter(it) }
            container.connectNew(address, bluetoothName, label?.trim()?.ifBlank { null }, presetId)
        }

    fun retryConnect() {
        (adapterKey.value ?: savedCars.value?.firstOrNull()?.key)?.let(::connect)
    }

    fun updateSavedCar(key: String, label: String, useCurrentSetup: Boolean) = viewModelScope.launch {
        container.adapterGarage.rename(key, label)
        if (useCurrentSetup) container.adapterGarage.useCurrentSetup(key)
    }

    /** Also disconnects when it is the one in use. */
    fun forgetSavedCar(key: String) = viewModelScope.launch {
        container.forgetAdapter(key)
    }

    fun disconnect() {
        ObdPollingService.stop(getApplication())
    }

    fun subscribe(category: PidCategory) = container.pollingEngine.subscribe(category)

    fun unsubscribe(category: PidCategory) = container.pollingEngine.unsubscribe(category)

    val dashboardConfigOverridden: StateFlow<Boolean> = container.dashboardConfigRepository.isOverridden
    val dashboardConfigWarnings: StateFlow<List<String>> = container.dashboardConfigRepository.overrideWarnings

    val activeThemeId: StateFlow<com.evcompanion.core.theme.DashboardThemeId> = container.dashboardLayoutConfig.themeId
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), com.evcompanion.core.theme.DashboardThemeId.EV_DASHBOARD)

    fun selectTheme(themeId: com.evcompanion.core.theme.DashboardThemeId) = viewModelScope.launch {
        container.dashboardLayoutConfig.setThemeId(themeId)
    }

    /** Makes [jsonText] the dashboard layout until reset - see DashboardConfigRepository. */
    fun importDashboardConfig(jsonText: String) = viewModelScope.launch {
        container.dashboardConfigRepository.importOverride(jsonText)
        container.adapterGarage.setupChanged()
    }

    /** Name of the vehicle profile in effect for the active preset - see VehicleProfileRepository. */
    val vehicleProfileName: StateFlow<String> = container.pollingEngine.vehicleProfile
        .map { it.name }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "")

    private val _vehicleProfileImported = MutableStateFlow(false)
    val vehicleProfileImported: StateFlow<Boolean> = _vehicleProfileImported.asStateFlow()

    private val _vehicleProfileWarnings = MutableStateFlow<List<String>>(emptyList())
    val vehicleProfileWarnings: StateFlow<List<String>> = _vehicleProfileWarnings.asStateFlow()

    /** Makes [jsonText] the vehicle profile for the active preset, until reset. */
    fun importVehicleProfile(jsonText: String) = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
        val presetId = container.presetRepository.activePresetId.first()
        _vehicleProfileWarnings.value = container.vehicleProfileRepository.import(presetId, jsonText)
        container.setupFilesChanged()
        refreshVehicleProfileState()
    }

    fun resetVehicleProfile() = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
        val presetId = container.presetRepository.activePresetId.first()
        container.vehicleProfileRepository.clear(presetId)
        _vehicleProfileWarnings.value = emptyList()
        container.setupFilesChanged()
        refreshVehicleProfileState()
    }

    /** Re-reads the active preset's profile into the polling engine (and the "imported" flag). */
    fun refreshVehicleProfileState() = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
        _vehicleProfileImported.value = container.vehicleProfileRepository.hasImported(container.presetRepository.activePresetId.first())
    }

    private val _presetImportError = MutableStateFlow<String?>(null)
    val presetImportError: StateFlow<String?> = _presetImportError.asStateFlow()

    class ObdbFile(val suggestedName: String, val text: String)

    /** An OBDb file waiting for the user to say which car it's for - see [importObdb]. */
    private val _pendingObdb = MutableStateFlow<ObdbFile?>(null)
    val pendingObdb: StateFlow<ObdbFile?> = _pendingObdb.asStateFlow()

    /** Imports a PID file: a Torque-format CSV, or an OBDb signal set once its questions are answered. */
    fun importPreset(fileBaseName: String, text: String) = viewModelScope.launch {
        _presetImportError.value = importPidFile(fileBaseName, text)
    }

    /** Saves a CSV as a user preset and makes it the active one. Returns what went wrong, or null. */
    private suspend fun importPidFile(fileBaseName: String, text: String): String? {
        if (withContext(Dispatchers.Default) { ObdbConverter.isObdb(text) }) {
            // Every OBDb file is called default.json, which says nothing about the car.
            _pendingObdb.value = ObdbFile(fileBaseName.takeUnless { it.startsWith("default") }.orEmpty(), text)
            return null
        }
        val id = container.presetRepository.importPreset(fileBaseName, text) ?: return "No usable PIDs found in $fileBaseName"
        container.selectPreset(id)
        return null
    }

    fun cancelObdbImport() {
        _pendingObdb.value = null
    }

    /** Saves the pending OBDb file as a user preset with its own vehicle profile, and makes it the active one. */
    fun importObdb(name: String, year: Int, kind: ObdbConverter.CarKind) = viewModelScope.launch {
        val file = _pendingObdb.value ?: return@launch
        _pendingObdb.value = null
        _presetImportError.value = null
        val result = runCatching {
            withContext(Dispatchers.IO) {
                ObdbConverter.convert(
                    file.text, name, year, kind,
                    standardCsv = container.presetRepository.bundledCsv(kind.presetId),
                    baseProfileJson = container.vehicleProfileRepository.bundledText(kind.profileId),
                )
            }
        }.onFailure { Log.w("MainViewModel", "OBDb import failed", it) }.getOrNull()
        val id = result?.let { container.presetRepository.importPreset(name, it.csv) }
        if (result == null || id == null) {
            _presetImportError.value = "No usable signals for a $year car in this OBDb file"
            return@launch
        }
        _vehicleProfileWarnings.value = withContext(Dispatchers.IO) {
            container.vehicleProfileRepository.import(id, result.profileJson)
        }
        container.selectPreset(id)
        container.setupFilesChanged()
        refreshVehicleProfileState()
    }

    fun deleteUserPreset(preset: Preset) = viewModelScope.launch {
        container.presetRepository.deleteUserPreset(preset.id)
        // Or the next import under the same name would silently run on this one's profile.
        withContext(Dispatchers.IO) { container.vehicleProfileRepository.clear(preset.id) }
        container.adapterGarage.setupChanged()
    }

    val compatibilityReport: StateFlow<PresetCompatibilityReport?> = combine(
        container.presetRepository.activePresetId,
        container.presetRepository.presets,
        container.dashboardConfigRepository.activeConfig,
    ) { id, presets, activeConfig ->
        val preset = presets.firstOrNull { it.id == id } ?: return@combine null
        val config = activeConfig ?: container.dashboardConfigRepository.getDefaultConfig() ?: return@combine null
        PresetCompatibilityAnalyzer.analyze(preset, config)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    fun hasBundledDashboard(presetId: String?): Boolean =
        container.dashboardConfigRepository.hasBundledDashboardForPreset(presetId)

    fun applyBundledVehicleDashboard(presetId: String) = viewModelScope.launch {
        container.dashboardConfigRepository.applyBundledDashboard(presetId)
        container.adapterGarage.setupChanged()
    }

    private val _isDownloadingPreset = MutableStateFlow(false)
    val isDownloadingPreset: StateFlow<Boolean> = _isDownloadingPreset.asStateFlow()

    private val _downloadError = MutableStateFlow<String?>(null)
    val downloadError: StateFlow<String?> = _downloadError.asStateFlow()

    fun downloadPresetFromUrl(urlString: String, customName: String? = null) = viewModelScope.launch {
        _isDownloadingPreset.value = true
        _downloadError.value = null
        // Set before isDownloading clears: the dialog closes on "done, no error".
        _downloadError.value = container.presetRepository.downloadPidFile(urlString, customName).fold(
            onSuccess = { importPidFile(it.name, it.text) },
            onFailure = { it.message ?: "Failed to download preset" },
        )
        _isDownloadingPreset.value = false
    }

    fun clearDownloadError() {
        _downloadError.value = null
    }

    val debugFeaturesEnabled: StateFlow<Boolean> = com.evcompanion.core.debug.DebugFileLogger.enabled

    fun setDebugFeaturesEnabled(enabled: Boolean) =
        com.evcompanion.core.debug.DebugFileLogger.setEnabled(getApplication(), enabled)

    val debugGpsEnabled: StateFlow<Boolean> = com.evcompanion.core.debug.DebugFileLogger.gpsEnabled

    fun setDebugGpsEnabled(enabled: Boolean) =
        com.evcompanion.core.debug.DebugFileLogger.setGpsEnabled(getApplication(), enabled)

    val unitPreferences: StateFlow<com.evcompanion.core.units.UnitPreferences> = container.dashboardLayoutConfig.unitPreferences
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), com.evcompanion.core.units.UnitPreferences.IMPERIAL)

    fun setUnitSystem(system: com.evcompanion.core.units.UnitSystem) = viewModelScope.launch {
        container.dashboardLayoutConfig.setUnitSystem(system)
    }

    fun setDistanceUnit(unit: com.evcompanion.core.units.DistanceUnit) = viewModelScope.launch {
        container.dashboardLayoutConfig.setDistanceUnit(unit)
    }

    fun setTemperatureUnit(unit: com.evcompanion.core.units.TemperatureUnit) = viewModelScope.launch {
        container.dashboardLayoutConfig.setTemperatureUnit(unit)
    }

    fun setPressureUnit(unit: com.evcompanion.core.units.PressureUnit) = viewModelScope.launch {
        container.dashboardLayoutConfig.setPressureUnit(unit)
    }

    fun setFuelEconomyUnit(unit: com.evcompanion.core.units.FuelEconomyUnit) = viewModelScope.launch {
        container.dashboardLayoutConfig.setFuelEconomyUnit(unit)
    }

    fun setEfficiencyUnit(unit: com.evcompanion.core.units.EfficiencyUnit) = viewModelScope.launch {
        container.dashboardLayoutConfig.setEfficiencyUnit(unit)
    }

    val autoScanDtcOnHero: StateFlow<Boolean> = container.dashboardLayoutConfig.autoScanDtcOnHero
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun setAutoScanDtcOnHero(enabled: Boolean) = viewModelScope.launch {
        container.dashboardLayoutConfig.setAutoScanDtcOnHero(enabled)
    }

    val socFastChargeThreshold: StateFlow<Int> = container.dashboardLayoutConfig.socFastChargeThresholdPercent
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 30)

    fun setSocFastChargeThreshold(percent: Int) = viewModelScope.launch {
        container.dashboardLayoutConfig.setSocFastChargeThreshold(percent)
    }

    val minFastChargePowerKw: StateFlow<Int> = container.dashboardLayoutConfig.minFastChargePowerKw
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 100)

    fun setMinFastChargePowerKw(kw: Int) = viewModelScope.launch {
        container.dashboardLayoutConfig.setMinFastChargePowerKw(kw)
    }


    fun resetDashboardConfig() = viewModelScope.launch {
        container.dashboardConfigRepository.clearOverride()
        container.adapterGarage.setupChanged()
    }

    suspend fun createFeedbackBundle(request: FeedbackRequest): FeedbackBundle {
        return FeedbackBundleBuilder.createBundle(getApplication(), container, request)
    }

    fun shareFeedbackBundle(bundle: FeedbackBundle) {
        FeedbackBundleBuilder.shareBundle(getApplication(), bundle)
    }

    fun openPlayStoreListing() {
        FeedbackBundleBuilder.openPlayStoreListing(getApplication())
    }
}
