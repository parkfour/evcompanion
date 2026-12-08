package com.evcompanion.phone.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.TextButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.evcompanion.core.bluetooth.BondedDevice
import com.evcompanion.core.debug.DebugFileLogger
import com.evcompanion.core.obd.ObdConnectionState
import com.evcompanion.core.sensors.SensorDrivers
import com.evcompanion.core.sensors.SensorHub
import com.evcompanion.core.sensors.SensorState
import com.evcompanion.phone.viewmodel.MainViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun BluetoothPickerScreen(viewModel: MainViewModel) {
    val bondedDevices by viewModel.bondedDevices.collectAsState()
    val scannedDevices by viewModel.scannedBleDevices.collectAsState()
    val isScanning by viewModel.isScanning.collectAsState()
    val debugEnabled by viewModel.debugFeaturesEnabled.collectAsState()
    val connectionState by viewModel.connectionState.collectAsState()
    val hasKnownAdapter by viewModel.hasKnownAdapter.collectAsState()
    val claimedSensors by viewModel.claimedSensors.collectAsState()
    val sensorStatus by viewModel.sensorStatus.collectAsState()
    val (sensorDevices, obdBleDevices) = scannedDevices.partition { d -> d.advert?.let(SensorDrivers::recognize) != null }
    var showOtherSensorDevices by remember { mutableStateOf(false) }
    var replaySpeed by remember { mutableStateOf(1.0) }
    // Open on arrival only when there's something to connect; the rest stay folded.
    var connectOpen by rememberSaveable { mutableStateOf(connectionState !is ObdConnectionState.Connected) }
    var classicOpen by rememberSaveable { mutableStateOf(false) }
    var bleOpen by rememberSaveable { mutableStateOf(false) }
    var sensorsOpen by rememberSaveable { mutableStateOf(false) }
    var debugOpen by rememberSaveable { mutableStateOf(false) }
    val isConnecting = connectionState is ObdConnectionState.Connecting || connectionState is ObdConnectionState.Initializing
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var logFiles by remember { mutableStateOf(DebugFileLogger.listLogFiles(context)) }

    // Logs captured on a different device, or pulled onto a computer and shared back - e.g. one
    // already saved via "Share debug log" on the Preset tab - aren't in this app's own storage yet. This
    // copies the picked file in (see DebugFileLogger.importLogFile) so it can be replayed below
    // like any log captured on this device.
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

    Scaffold(topBar = { TopAppBar(title = { ObdAdapterTitle(connectionState, hasKnownAdapter) }) }) { padding ->
        LazyColumn(modifier = Modifier.fillMaxSize().padding(padding)) {
            item { ConnectionStatusRow(connectionState, onDisconnect = viewModel::disconnect) }

            item { SectionHeader("Connect", expanded = connectOpen, onToggle = { connectOpen = !connectOpen }) }
            if (connectOpen) {
                item { SubsectionHeader("Classic Bluetooth adapters (paired)", expanded = classicOpen, onToggle = { classicOpen = !classicOpen }) }
                if (classicOpen) {
                    item {
                        Text(
                            "Pair the adapter in Android's system Bluetooth settings first, then refresh here.",
                            modifier = Modifier.padding(horizontal = 32.dp),
                        )
                    }
                    item {
                        OutlinedButton(
                            onClick = viewModel::refreshBondedDevices,
                            modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp),
                        ) { Text("Refresh paired devices") }
                    }
                    if (bondedDevices.isEmpty()) {
                        item { Text("No paired Bluetooth devices found.", modifier = Modifier.padding(horizontal = 32.dp)) }
                    }
                    items(bondedDevices) { device: BondedDevice -> DeviceRow(device, isConnecting, onConnect = viewModel::connect) }
                }

                item { SubsectionHeader("Bluetooth Low Energy", expanded = bleOpen, onToggle = { bleOpen = !bleOpen }) }
                if (bleOpen) {
                    item {
                        Text(
                            "Many BLE ELM327 adapters don't support pairing at all - scan to find them instead.",
                            modifier = Modifier.padding(horizontal = 32.dp),
                        )
                    }
                    item { ScanButton(isScanning, viewModel::scanForBleDevices) }
                    items(obdBleDevices) { device: BondedDevice -> DeviceRow(device, isConnecting, onConnect = viewModel::connect) }
                }
            }

            item {
                SectionHeader(
                    "Sensors (optional)",
                    expanded = sensorsOpen,
                    onToggle = { sensorsOpen = !sensorsOpen },
                    // A sensor is claimed until forgotten, so this marks "one has been set up".
                    badge = if (claimedSensors.isNotEmpty()) "🔋" else null,
                )
            }
            if (sensorsOpen) {
                item {
                    Text(
                        "Bluetooth Low Energy sensors (BM6 / BM2 battery monitors, RuuviTag, BTHome devices) show up beside " +
                            "the car's own values. Close a sensor's own app first (most allow one connection), then " +
                            "scan and pick it here.",
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
                items(claimedSensors) { claim ->
                    val status = sensorStatus[claim.address]
                    ListItem(
                        headlineContent = { Text("${claim.label} - ${SensorDrivers.byId(claim.driverId)?.displayName ?: claim.driverId}") },
                        supportingContent = { Text("${claim.address} - ${sensorStatusText(status)}") },
                        trailingContent = { OutlinedButton(onClick = { viewModel.forgetSensor(claim.address) }) { Text("Forget") } },
                    )
                }
                item { ScanButton(isScanning, viewModel::scanForBleDevices, indent = 16.dp) }
                val claimedAddresses = claimedSensors.map { it.address }.toSet()
                items(sensorDevices.filter { it.address !in claimedAddresses }) { device: BondedDevice ->
                    val driver = device.advert?.let(SensorDrivers::recognize) ?: return@items
                    ListItem(
                        headlineContent = { Text(device.name) },
                        supportingContent = { Text("${driver.displayName} - ${device.address}") },
                        trailingContent = { Button(onClick = { viewModel.claimSensor(device.address, driver.id) }) { Text("Use") } },
                    )
                }
                if (obdBleDevices.isNotEmpty()) item {
                    // Untested drivers (BM2) may not recognise a device by name - let a tester try it anyway.
                    OutlinedButton(onClick = { showOtherSensorDevices = !showOtherSensorDevices }, modifier = Modifier.padding(horizontal = 16.dp)) {
                        Text(if (showOtherSensorDevices) "Hide other devices" else "Sensor not listed? Try another device...")
                    }
                }
                if (showOtherSensorDevices) items(obdBleDevices.filter { it.address !in claimedAddresses }) { device: BondedDevice ->
                    ListItem(
                        headlineContent = { Text(device.name) },
                        supportingContent = {
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                SensorDrivers.all.filter { it.gatt != null }.forEach { driver ->
                                    TextButton(onClick = { viewModel.claimSensor(device.address, driver.id) }) { Text("As ${driver.label}") }
                                }
                            }
                        },
                    )
                }
            }

            // Debug tools (and Share debug log) are switched on from the Preset tab.
            if (debugEnabled) {
                item { SectionHeader("Debug", expanded = debugOpen, onToggle = { debugOpen = !debugOpen }) }
                if (debugOpen) {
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
                                    Text(if (isConnecting) "Connecting..." else "Replay")
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ObdAdapterTitle(state: ObdConnectionState, hasKnownAdapter: Boolean) {
    val (label, color) = when (state) {
        ObdConnectionState.Connected -> "Connected" to Color(0xFF2E7D32)
        ObdConnectionState.Connecting, ObdConnectionState.Initializing -> "Connecting" to Color(0xFFF9A825)
        ObdConnectionState.Disconnected -> (if (hasKnownAdapter) "Disconnected" else "Unknown") to Color(0xFF757575)
        is ObdConnectionState.Error -> "Error" to Color(0xFFC62828)
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("OBD adapter:")
        Surface(shape = RoundedCornerShape(50), color = color, contentColor = Color.White) {
            Text(label, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
        }
    }
}

@Composable
private fun SectionHeader(title: String, expanded: Boolean, onToggle: () -> Unit, badge: String? = null) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        if (badge != null) Text(badge)
        Text(if (expanded) "▴" else "▾", style = MaterialTheme.typography.titleMedium)
    }
    HorizontalDivider()
}

@Composable
private fun SubsectionHeader(title: String, expanded: Boolean, onToggle: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(start = 32.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        Text(if (expanded) "▴" else "▾")
    }
}

@Composable
private fun ScanButton(isScanning: Boolean, onScan: () -> Unit, indent: Dp = 32.dp) {
    Row(
        modifier = Modifier.padding(horizontal = indent, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedButton(onClick = onScan, enabled = !isScanning) {
            Text(if (isScanning) "Scanning..." else "Scan for BLE devices")
        }
        if (isScanning) CircularProgressIndicator(modifier = Modifier.size(24.dp))
    }
}

@Composable
private fun DeviceRow(device: BondedDevice, isConnecting: Boolean, onConnect: (String) -> Unit) {
    ListItem(
        headlineContent = { Text(device.name) },
        supportingContent = { Text(device.address) },
        trailingContent = {
            // Always enabled, even mid-attempt - tapping a different device cancels whatever was
            // connecting and starts fresh instead of being locked out until it finishes/times out.
            Button(onClick = { onConnect(device.address) }) {
                Text(if (isConnecting) "Connecting..." else "Connect")
            }
        },
    )
}

@Composable
private fun ConnectionStatusRow(state: ObdConnectionState, onDisconnect: () -> Unit) {
    // The state itself is the pill in the title bar; this adds only what the pill can't say.
    Column(
        modifier = Modifier.padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (state is ObdConnectionState.Error) Text(state.message, color = MaterialTheme.colorScheme.error)
        if (state == ObdConnectionState.Initializing) Text("Initializing adapter...")
        // Shown for an in-progress attempt too (not just once connected) so an auto-reconnect
        // started at app launch - see AppContainer - can be stopped from here.
        if (state is ObdConnectionState.Connected || state is ObdConnectionState.Connecting || state is ObdConnectionState.Initializing) {
            OutlinedButton(onClick = onDisconnect) {
                Text(if (state is ObdConnectionState.Connected) "Disconnect" else "Stop connecting")
            }
        }
    }
}

/** "receiving - 2s ago, 140 packets" / "connected - 12 packets, none understood" - what a tester can read back to us. */
private fun sensorStatusText(status: SensorHub.Status?): String {
    if (status == null) return "not running (starts with the OBD connection)"
    val age = status.lastPacketMillis?.let { " - last packet ${(System.currentTimeMillis() - it) / 1000}s ago" } ?: ""
    val counts = when {
        status.packets == 0 -> ""
        status.unparsed == status.packets -> ", ${status.packets} packets, none understood"
        status.unparsed > 0 -> ", ${status.packets} packets (${status.unparsed} not understood)"
        else -> ", ${status.packets} packets"
    }
    val state = if (status.state == SensorState.OFF) "off" else status.state.name.lowercase()
    return "$state$age$counts"
}
