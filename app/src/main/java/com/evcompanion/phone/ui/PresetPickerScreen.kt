package com.evcompanion.phone.ui

import android.content.Intent
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.evcompanion.core.debug.DebugFileLogger
import com.evcompanion.core.preset.TileCompatibilityStatus
import com.evcompanion.core.obd.ObdConnectionState
import com.evcompanion.core.units.FuelEconomyUnit
import com.evcompanion.core.vehicle.VehicleProfile.FuelType
import com.evcompanion.phone.viewmodel.MainViewModel
import com.evcompanion.phone.viewmodel.SavedCar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun PresetPickerScreen(viewModel: MainViewModel) {
    val presets by viewModel.presets.collectAsState()
    val connectionState by viewModel.connectionState.collectAsState()
    val savedCars by viewModel.savedCars.collectAsState()
    val vehicleProfile by viewModel.vehicleProfile.collectAsState()
    val isIce = vehicleProfile.isIce
    val setupSession by viewModel.setupSession.collectAsState()
    val activeId by viewModel.activePresetId.collectAsState()
    val compatibilityReport by viewModel.compatibilityReport.collectAsState()
    val isDownloading by viewModel.isDownloadingPreset.collectAsState()
    val downloadError by viewModel.downloadError.collectAsState()
    val dashboardOverridden by viewModel.dashboardConfigOverridden.collectAsState()
    val dashboardWarnings by viewModel.dashboardConfigWarnings.collectAsState()
    val presetImportError by viewModel.presetImportError.collectAsState()
    val debugEnabled by viewModel.debugFeaturesEnabled.collectAsState()
    val debugGpsEnabled by viewModel.debugGpsEnabled.collectAsState()
    var confirmTailoredLayout by remember { mutableStateOf(false) }
    val autoScanDtc by viewModel.autoScanDtcOnHero.collectAsState()
    val unitPrefs by viewModel.unitPreferences.collectAsState()
    var unitsExpanded by remember { mutableStateOf(false) }
    val vehicleProfileName by viewModel.vehicleProfileName.collectAsState()
    val vehicleProfileImported by viewModel.vehicleProfileImported.collectAsState()
    val vehicleProfileWarnings by viewModel.vehicleProfileWarnings.collectAsState()
    val socThreshold by viewModel.socFastChargeThreshold.collectAsState()
    val minPowerKw by viewModel.minFastChargePowerKw.collectAsState()
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    var showFeedbackDialog by remember { mutableStateOf(false) }

    var showUrlDialog by remember { mutableStateOf(false) }
    var downloadUrl by remember { mutableStateOf("") }
    var downloadCustomName by remember { mutableStateOf("") }
    var showAllCompatibilityDetails by remember { mutableStateOf(false) }
    var showAllExtraSensors by remember { mutableStateOf(false) }

    val activePreset = presets.firstOrNull { it.id == activeId }

    LaunchedEffect(isDownloading, downloadError) {
        if (!isDownloading && downloadError == null && downloadUrl.isNotBlank() && showUrlDialog) {
            showUrlDialog = false
            downloadUrl = ""
            downloadCustomName = ""
        }
    }

    if (confirmTailoredLayout) {
        AlertDialog(
            onDismissRequest = { confirmTailoredLayout = false },
            title = { Text("Replace your dashboard?") },
            text = { Text("This replaces your imported dashboard layout with the tailored one for this vehicle. Your imported layout will be lost unless you still have its JSON file.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmTailoredLayout = false
                    activeId?.let { viewModel.applyBundledVehicleDashboard(it) }
                }) { Text("Replace") }
            },
            dismissButton = {
                TextButton(onClick = { confirmTailoredLayout = false }) { Text("Cancel") }
            },
        )
    }

    if (showUrlDialog) {
        AlertDialog(
            onDismissRequest = {
                if (!isDownloading) {
                    showUrlDialog = false
                    viewModel.clearDownloadError()
                }
            },
            title = { Text("Download PID File from URL") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Enter the URL (HTTPS) of a Torque-compatible CSV PID file or an OBDb signal set (JSON). It will be downloaded, parsed, and compared with the dashboard.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    OutlinedTextField(
                        value = downloadUrl,
                        onValueChange = { downloadUrl = it },
                        label = { Text("PID File URL") },
                        placeholder = { Text("https://example.com/pids.csv") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !isDownloading,
                    )
                    OutlinedTextField(
                        value = downloadCustomName,
                        onValueChange = { downloadCustomName = it },
                        label = { Text("Preset Name (Optional)") },
                        placeholder = { Text("My Custom EV") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !isDownloading,
                    )
                    if (isDownloading) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(top = 8.dp),
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp))
                            Text("Downloading & validating preset...", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    downloadError?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (downloadUrl.isNotBlank()) {
                            viewModel.downloadPresetFromUrl(downloadUrl.trim(), downloadCustomName.trim().ifEmpty { null })
                        }
                    },
                    enabled = !isDownloading && downloadUrl.isNotBlank(),
                ) {
                    Text("Download")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showUrlDialog = false
                        viewModel.clearDownloadError()
                    },
                    enabled = !isDownloading,
                ) {
                    Text("Cancel")
                }
            },
        )
    }

    val pendingObdb by viewModel.pendingObdb.collectAsState()
    pendingObdb?.let {
        ObdbImportDialog(it.suggestedName, onImport = viewModel::importObdb, onDismiss = viewModel::cancelObdbImport)
    }

    val pickDashboardJson = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        // The activity-result callback runs on the main thread - read off it (a content:// URI
        // can mean real, possibly slow I/O, e.g. a cloud-backed document provider) rather than
        // blocking the UI thread here.
        scope.launch {
            val text = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            } ?: return@launch
            viewModel.importDashboardConfig(text)
        }
    }

    val pickVehicleJson = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            val text = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            } ?: return@launch
            viewModel.importVehicleProfile(text)
        }
    }

    val pickPidFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            val (name, text) = withContext(Dispatchers.IO) {
                val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null }
                    ?.substringBeforeLast('.')
                    ?: "imported"
                name to context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            }
            text ?: return@launch
            viewModel.importPreset(name, text)
        }
    }

    var replaySpeed by remember { mutableStateOf(1.0) }
    var logFiles by remember { mutableStateOf(DebugFileLogger.listLogFiles(context)) }
    val pickLogFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            val lines = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readLines() }
            } ?: return@launch
            withContext(Dispatchers.IO) { DebugFileLogger.importLogFile(context, lines) }
            logFiles = DebugFileLogger.listLogFiles(context)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
            )
        }
    ) { padding ->
        LazyColumn(modifier = Modifier.fillMaxSize().padding(padding)) {
            item {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        "Vehicle preset & telemetry",
                        style = MaterialTheme.typography.titleMedium,
                    )

                    PresetDropdown(
                        label = "Active vehicle preset",
                        presets = presets,
                        selectedId = activeId,
                        onSelect = viewModel::selectPreset,
                    ) { close ->
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = {
                                Text(
                                    "🌐 Enter URL of PID file...",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            },
                            onClick = {
                                close()
                                showUrlDialog = true
                            },
                        )
                    }
                    SetupTargetNote(savedCars, setupSession, vehicleProfile.isIce)

                    // Dynamic Compatibility & Sensor Report Card
                    compatibilityReport?.let { report ->
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(
                                containerColor = if (report.isFullyCompatible) {
                                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                            ),
                        ) {
                            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        "Dashboard & Sensor Compatibility",
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                    if (activePreset?.id?.startsWith("user_") == true) {
                                        TextButton(onClick = { viewModel.deleteUserPreset(activePreset) }) {
                                            Text("Delete Preset", color = MaterialTheme.colorScheme.error)
                                        }
                                    }
                                }

                                Text(
                                    report.summaryText,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (report.isFullyCompatible) Color(0xFF3CC864) else Color(0xFFE6B428),
                                    fontWeight = FontWeight.SemiBold,
                                )

                                val nonFullTiles = report.tiles.filter { it.status != TileCompatibilityStatus.FULLY_SUPPORTED }
                                if (nonFullTiles.isNotEmpty()) {
                                    Text(
                                        "Unavailable or partial dashboard cards:",
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                    val displayedTiles = if (showAllCompatibilityDetails) nonFullTiles else nonFullTiles.take(4)
                                    displayedTiles.forEach { tile ->
                                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            val badge = if (tile.status == TileCompatibilityStatus.PARTIALLY_SUPPORTED) "⚠️" else "❌"
                                            Text(badge)
                                            Column {
                                                Text(
                                                    "${tile.tileLabel} (${tile.pageTitle})",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    fontWeight = FontWeight.SemiBold,
                                                )
                                                Text(
                                                    tile.notes ?: "Missing required sensor inputs",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    }
                                    if (nonFullTiles.size > 4) {
                                        TextButton(onClick = { showAllCompatibilityDetails = !showAllCompatibilityDetails }) {
                                            Text(if (showAllCompatibilityDetails) "Show less" else "Show ${nonFullTiles.size - 4} more differences...")
                                        }
                                    }
                                }

                                if (report.extraSensors.isNotEmpty()) {
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Text(
                                                "Extra sensors in this preset: ${report.extraSensors.size}",
                                                style = MaterialTheme.typography.labelMedium,
                                            )
                                            TextButton(onClick = { showAllExtraSensors = !showAllExtraSensors }) {
                                                Text(if (showAllExtraSensors) "Hide" else "Show")
                                            }
                                        }
                                        if (showAllExtraSensors) {
                                            Text(
                                                report.extraSensors.joinToString(", "),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }

                                if (viewModel.hasBundledDashboard(activeId)) {
                                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                                    OutlinedButton(
                                        onClick = {
                                            if (dashboardOverridden) {
                                                confirmTailoredLayout = true
                                            } else {
                                                activeId?.let { viewModel.applyBundledVehicleDashboard(it) }
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text("Use tailored vehicle layout")
                                    }
                                }
                            }
                        }
                    }

                    // Local import options
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(onClick = { pickPidFile.launch(arrayOf("text/csv", "text/comma-separated-values", "text/plain", "application/json")) }) {
                            Text("Import local PID file (CSV or OBDb)")
                        }
                        TextButton(onClick = { uriHandler.openUri("https://github.com/parkfour/evcompanion/blob/main/PID_CONFIG.md") }) {
                            Text("(how to)")
                        }
                    }
                    presetImportError?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
            item {
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                Text(
                    "Android Auto display theme",
                    style = androidx.compose.material3.MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            item {
                val currentThemeId by viewModel.activeThemeId.collectAsState()
                Column(modifier = Modifier.padding(horizontal = 8.dp)) {
                    com.evcompanion.core.theme.DashboardThemeRegistry.allThemes.forEach { theme ->
                        ListItem(
                            headlineContent = { Text(theme.displayName) },
                            supportingContent = {
                                Text(
                                    when (theme.id) {
                                        com.evcompanion.core.theme.DashboardThemeId.EV_DASHBOARD ->
                                            "Luminous dark cards with smooth curved graphs, gradient glow, and illuminated dials"
                                        com.evcompanion.core.theme.DashboardThemeId.IONIQ5_COMPANION ->
                                            "Minimalist flat slate cards with cyan accents and swept dials"
                                        com.evcompanion.core.theme.DashboardThemeId.CLASSIC_DARK ->
                                            "Minimalist flat dark cards with standard circular dials"
                                    }
                                )
                            },
                            leadingContent = {
                                RadioButton(
                                    selected = theme.id == currentThemeId,
                                    onClick = { viewModel.selectTheme(theme.id) },
                                )
                            },
                        )
                    }
                }
            }
            item {
                Text(
                    "Dashboard layout",
                    style = androidx.compose.material3.MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            item {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (dashboardOverridden) {
                            "Using your imported dashboard layout."
                        } else {
                            "Using the bundled default dashboard layout."
                        },
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(onClick = { pickDashboardJson.launch(arrayOf("application/json", "text/plain")) }) {
                            Text("Import dashboard JSON")
                        }
                        TextButton(onClick = { uriHandler.openUri("https://github.com/parkfour/evcompanion/blob/main/DASHBOARD_CONFIG.md") }) {
                            Text("(how to)")
                        }
                    }
                    if (dashboardOverridden) {
                        OutlinedButton(onClick = { viewModel.resetDashboardConfig() }) {
                            Text("Reset to default")
                        }
                    }
                    dashboardWarnings.forEach { warning ->
                        Text("Warning: $warning", style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                    }
                }
            }
            item {
                Text(
                    "Vehicle profile",
                    style = androidx.compose.material3.MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            item {
                LaunchedEffect(Unit) { viewModel.refreshVehicleProfileState() }
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (vehicleProfileImported) "Using your imported profile: $vehicleProfileName"
                        else "Using the bundled profile: $vehicleProfileName",
                    )
                    Text(
                        "Car-specific behaviour beyond the PIDs: which PID is speed/odometer/pack current, " +
                            "ECU polling limits, charging detection. Applies to the selected preset.",
                        style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(onClick = { pickVehicleJson.launch(arrayOf("application/json", "text/plain")) }) {
                            Text("Import vehicle profile JSON")
                        }
                        TextButton(onClick = { uriHandler.openUri("https://github.com/parkfour/evcompanion/blob/main/VEHICLE_CONFIG.md") }) {
                            Text("(how to)")
                        }
                    }
                    if (vehicleProfileImported) {
                        OutlinedButton(onClick = { viewModel.resetVehicleProfile() }) {
                            Text("Reset to default")
                        }
                    }
                    vehicleProfileWarnings.forEach { warning ->
                        Text("Warning: $warning", style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                    }
                }
            }
            item {
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                    ListItem(
                        headlineContent = { Text("Units") },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                val summary = when {
                                    unitPrefs.isMetric -> "Metric (km, °C, kPa, ${if (isIce) unitPrefs.fuelEconomy.label else "kWh/100km"})"
                                    unitPrefs.isImperial -> "Imperial (mi, °F, psi, ${if (isIce) unitPrefs.fuelEconomy.label else "mi/kWh"})"
                                    else -> "Custom (${unitPrefs.distance.label}, ${unitPrefs.temperature.label}, ${unitPrefs.pressure.label}, ${if (isIce) unitPrefs.fuelEconomy.label else unitPrefs.efficiency.label})"
                                }
                                Text(summary)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    FilterChip(
                                        selected = unitPrefs.isImperial,
                                        onClick = { viewModel.setUnitSystem(com.evcompanion.core.units.UnitSystem.IMPERIAL) },
                                        label = { Text("Imperial") },
                                    )
                                    FilterChip(
                                        selected = unitPrefs.isMetric,
                                        onClick = { viewModel.setUnitSystem(com.evcompanion.core.units.UnitSystem.METRIC) },
                                        label = { Text("Metric") },
                                    )
                                    FilterChip(
                                        selected = !unitPrefs.isMetric && !unitPrefs.isImperial,
                                        onClick = { unitsExpanded = true },
                                        label = { Text("Custom") },
                                    )
                                }
                            }
                        },
                        modifier = Modifier.clickable { unitsExpanded = !unitsExpanded },
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (unitsExpanded) "Hide individual unit selections" else "Customize individual units...",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.clickable { unitsExpanded = !unitsExpanded }.padding(vertical = 4.dp),
                        )
                    }

                    if (unitsExpanded) {
                        Card(
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            ),
                        ) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                // Distance
                                Column {
                                    Text("Distance & Speed", style = MaterialTheme.typography.labelMedium)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                                        com.evcompanion.core.units.DistanceUnit.values().forEach { dist ->
                                            FilterChip(
                                                selected = unitPrefs.distance == dist,
                                                onClick = { viewModel.setDistanceUnit(dist) },
                                                label = {
                                                    Text(if (dist == com.evcompanion.core.units.DistanceUnit.MILES) "Miles (mi, mph)" else "Kilometers (km, km/h)")
                                                },
                                            )
                                        }
                                    }
                                }

                                // Temperature
                                Column {
                                    Text("Temperature", style = MaterialTheme.typography.labelMedium)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                                        com.evcompanion.core.units.TemperatureUnit.values().forEach { temp ->
                                            FilterChip(
                                                selected = unitPrefs.temperature == temp,
                                                onClick = { viewModel.setTemperatureUnit(temp) },
                                                label = {
                                                    Text(if (temp == com.evcompanion.core.units.TemperatureUnit.FAHRENHEIT) "Fahrenheit (°F)" else "Celsius (°C)")
                                                },
                                            )
                                        }
                                    }
                                }

                                // Pressure
                                Column {
                                    Text("Pressure", style = MaterialTheme.typography.labelMedium)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                                        com.evcompanion.core.units.PressureUnit.values().forEach { press ->
                                            FilterChip(
                                                selected = unitPrefs.pressure == press,
                                                onClick = { viewModel.setPressureUnit(press) },
                                                label = { Text(press.label) },
                                            )
                                        }
                                    }
                                }

                                // Efficiency
                                Column {
                                    Text(if (isIce) "Fuel economy" else "Efficiency", style = MaterialTheme.typography.labelMedium)
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.padding(top = 4.dp).horizontalScroll(rememberScrollState()),
                                    ) {
                                        if (isIce) FuelEconomyUnit.entries.forEach { unit ->
                                            FilterChip(
                                                selected = unitPrefs.fuelEconomy == unit,
                                                onClick = { viewModel.setFuelEconomyUnit(unit) },
                                                label = { Text(unit.label) },
                                            )
                                        } else com.evcompanion.core.units.EfficiencyUnit.values().forEach { eff ->
                                            FilterChip(
                                                selected = unitPrefs.efficiency == eff,
                                                onClick = { viewModel.setEfficiencyUnit(eff) },
                                                label = { Text(eff.label) },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            item {
                Text(
                    "Diagnostics",
                    style = androidx.compose.material3.MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            item {
                ListItem(
                    headlineContent = { Text("Auto-scan fault codes when opened") },
                    supportingContent = { Text("Automatically scans vehicle modules when Diagnostics is shown in the big slot on Android Auto.") },
                    trailingContent = { Switch(checked = autoScanDtc, onCheckedChange = viewModel::setAutoScanDtcOnHero) },
                )
            }
            item {
                Text(
                    if (isIce) "Gas stations" else "Charging & navigation",
                    style = androidx.compose.material3.MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            item {
                if (isIce) {
                    Text(
                        "The Drive page on Android Auto lists nearby gas stations${if (vehicleProfile.fuelType == FuelType.DIESEL) ", leaving out ones known not to sell diesel" else ""}. Tapping one opens it in your navigation app. Fuel level counts as low at ${vehicleProfile.lowFuelThresholdPct.toInt()}% (set in the vehicle profile). Stations come from OpenStreetMap (© OpenStreetMap contributors) through public Overpass servers; your approximate location is sent to them to find nearby stations. Prices aren't available.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                } else Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "When State of Charge is shown in the big slot on Android Auto, Car Companion displays nearby charging stations. When battery SoC falls below the threshold, it automatically filters to high-power DC fast chargers. Tapping a station opens it in your navigation app (Google Maps or Waze). Charger data comes from the Alternative Fuel Stations API (NLR) and Open Charge Map; your location is sent to those services to find nearby stations.",
                        style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                    )
                    ListItem(
                        headlineContent = { Text("Low-SoC filter threshold: $socThreshold%") },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Filters to fast chargers when battery is below this level")
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        onClick = { if (socThreshold > 10) viewModel.setSocFastChargeThreshold(socThreshold - 5) },
                                        enabled = socThreshold > 10
                                    ) { Text("-5%") }
                                    OutlinedButton(
                                        onClick = { if (socThreshold < 60) viewModel.setSocFastChargeThreshold(socThreshold + 5) },
                                        enabled = socThreshold < 60
                                    ) { Text("+5%") }
                                }
                            }
                        },
                    )
                    ListItem(
                        headlineContent = { Text("Minimum fast charger power: $minPowerKw kW") },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Only chargers offering at least this power are shown during low SoC")
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        onClick = { if (minPowerKw > 50) viewModel.setMinFastChargePowerKw(minPowerKw - 25) },
                                        enabled = minPowerKw > 50
                                    ) { Text("-25 kW") }
                                    OutlinedButton(
                                        onClick = { if (minPowerKw < 350) viewModel.setMinFastChargePowerKw(minPowerKw + 25) },
                                        enabled = minPowerKw < 350
                                    ) { Text("+25 kW") }
                                }
                            }
                        },
                    )
                }
            }
            item {
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                Text(
                    "Support & feedback",
                    style = androidx.compose.material3.MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            item {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Submit feedback, report PID formula issues, or share configuration bundles with developers.",
                        style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(onClick = { showFeedbackDialog = true }) {
                        Text("Send feedback & diagnostics")
                    }
                }
            }
            item {
                Text(
                    "Debugging",
                    style = androidx.compose.material3.MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            item {
                ListItem(
                    headlineContent = { Text("Enable debugging features") },
                    supportingContent = { Text("Captures OBD traffic to a log file and shows the share and replay tools.") },
                    trailingContent = { Switch(checked = debugEnabled, onCheckedChange = viewModel::setDebugFeaturesEnabled) },
                )
            }
            if (debugEnabled) item {
                ListItem(
                    headlineContent = { Text("Add GPS data") },
                    supportingContent = { Text("Also logs location fixes so replay follows the route. Shared logs will show where you drove.") },
                    trailingContent = { Switch(checked = debugGpsEnabled, onCheckedChange = viewModel::setDebugGpsEnabled) },
                )
            }
            if (debugEnabled) item {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                    OutlinedButton(
                        onClick = {
                            val file = DebugFileLogger.currentLogFile() ?: return@OutlinedButton
                            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                            val intent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(Intent.createChooser(intent, "Share debug log"))
                        },
                    ) { Text("Share debug log") }
                }
            }
            if (debugEnabled) {
                item {
                    Text(
                        "Replay a captured drive",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
                item {
                    Text(
                        "Runs the whole app against a past drive's debug log instead of a live adapter - no car needed.",
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
                item {
                    Row(modifier = Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(1.0, 4.0, 10.0).forEach { speed ->
                            FilterChip(
                                selected = replaySpeed == speed,
                                onClick = { replaySpeed = speed },
                                label = { Text("${speed.toInt()}x") },
                            )
                        }
                    }
                }
                item {
                    OutlinedButton(
                        onClick = { pickLogFile.launch(arrayOf("text/plain")) },
                        modifier = Modifier.padding(horizontal = 16.dp),
                    ) { Text("Import a log file...") }
                }
                if (logFiles.isEmpty()) {
                    item { Text("No captured logs found on this device yet.", modifier = Modifier.padding(horizontal = 16.dp)) }
                }
                items(logFiles) { file ->
                    ListItem(
                        headlineContent = { Text(file.name) },
                        trailingContent = {
                            Button(onClick = { viewModel.connect(com.evcompanion.core.obd.ReplayObdTransport.address(file.absolutePath, replaySpeed)) }) {
                                Text("Replay")
                            }
                        },
                    )
                }
            }
            item {
                Text(
                    "Car Companion v${com.evcompanion.BuildConfig.VERSION_NAME} (${com.evcompanion.BuildConfig.VERSION_CODE})",
                    style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                    color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 16.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
                // Credit wording is the one OBDb asks for; the link lists which presets and has the files.
                Text(
                    "Vehicle signal definitions adapted from the OBDb (https://github.com/OBDb), by OBDb contributors, " +
                        "licensed under CC BY-SA 4.0 (https://creativecommons.org/licenses/by-sa/4.0/).",
                    style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                    color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
                TextButton(
                    onClick = { uriHandler.openUri("https://github.com/parkfour/evcompanion#vehicle-data-sources") },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Vehicle data sources") }
                TextButton(
                    onClick = { uriHandler.openUri("https://parkfour.com/apps/evcompanion/privacy.html") },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Privacy policy") }
            }
        }
    }

    if (showFeedbackDialog) {
        FeedbackDialog(
            viewModel = viewModel,
            onDismiss = { showFeedbackDialog = false }
        )
    }
}

/** Which saved car, if any, the choices on this screen are being saved to. */
@Composable
private fun SetupTargetNote(savedCars: List<SavedCar>?, session: String?, isIce: Boolean) {
    if (savedCars.isNullOrEmpty()) return
    // Same rule as AdapterGarage.setupChanged.
    val car = if (session != null) savedCars.firstOrNull { it.key == session } else savedCars.singleOrNull()?.takeIf { it.isIce == isIce }
    Text(
        if (car != null) {
            "Changes here are saved to ${car.name}."
        } else {
            "Saved cars keep their own setup and return to it when they connect. To give one the setup and imported files chosen here, tap Edit on it in the Connect tab first."
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
