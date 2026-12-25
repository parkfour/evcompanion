package com.evcompanion.phone.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.evcompanion.core.adapters.AdapterKey
import com.evcompanion.core.adapters.SavedAdapters
import com.evcompanion.core.bluetooth.BondedDevice
import com.evcompanion.core.obd.ObdConnectionState
import com.evcompanion.core.sensors.SensorDrivers
import com.evcompanion.core.sensors.SensorHub
import com.evcompanion.core.sensors.SensorState
import com.evcompanion.phone.viewmodel.MainViewModel
import com.evcompanion.phone.viewmodel.SavedCar

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun BluetoothPickerScreen(viewModel: MainViewModel) {
    val bondedDevices by viewModel.bondedDevices.collectAsState()
    val scannedDevices by viewModel.scannedBleDevices.collectAsState()
    val isScanning by viewModel.isScanning.collectAsState()
    val connectionState by viewModel.connectionState.collectAsState()
    val savedCars by viewModel.savedCars.collectAsState()
    val adapterKey by viewModel.adapterKey.collectAsState()
    val presets by viewModel.presets.collectAsState()
    val activePresetId by viewModel.activePresetId.collectAsState()
    val suggestedPreset by viewModel.suggestedPreset.collectAsState()
    val claimedSensors by viewModel.claimedSensors.collectAsState()
    val sensorStatus by viewModel.sensorStatus.collectAsState()
    val (sensorDevices, obdBleDevices) = scannedDevices.partition { d -> d.advert?.let(SensorDrivers::recognize) != null }
    var showOtherSensorDevices by remember { mutableStateOf(false) }
    var sensorToForget by remember { mutableStateOf<com.evcompanion.core.sensors.ClaimedSensor?>(null) }
    // Open on arrival only when there's something to connect; open the subsection holding the last-used adapter.
    var connectOpen by rememberSaveable { mutableStateOf(connectionState !is ObdConnectionState.Connected) }
    var newAdaptersOpen by rememberSaveable { mutableStateOf<Boolean?>(null) } // null: open only while nothing is saved
    var otherDevicesOpen by rememberSaveable { mutableStateOf(false) }
    var sensorsOpen by rememberSaveable { mutableStateOf(false) }
    var newDevice by remember { mutableStateOf<BondedDevice?>(null) }
    var carToEdit by remember { mutableStateOf<SavedCar?>(null) }
    var carToForget by remember { mutableStateOf<SavedCar?>(null) }

    val cars = savedCars.orEmpty()
    val inSession = connectionState !is ObdConnectionState.Disconnected
    val activeAddress = adapterKey?.takeIf { inSession }?.let(AdapterKey::address)
    val activeAdapterName = activeAddress?.let { addr ->
        cars.firstOrNull { it.key == adapterKey }?.name
            ?: (bondedDevices + obdBleDevices).firstOrNull { it.address == addr }?.name
            ?: addr
    }
    val isConnecting = connectionState is ObdConnectionState.Connecting || connectionState is ObdConnectionState.Initializing
    fun carStatus(car: SavedCar): String? = when {
        car.key != adapterKey -> null
        connectionState is ObdConnectionState.Connected -> "Connected"
        isConnecting -> "Connecting..."
        connectionState is ObdConnectionState.Error -> "Not responding"
        else -> null
    }

    val savedAddresses = cars.map { it.address }.toSet()
    val sortedBonded = bondedDevices.filter { it.address !in savedAddresses }.sortedWith(
        compareByDescending<BondedDevice> { it.isLikelyObd }.thenBy { it.name.lowercase() },
    )
    val (otherDevices, primaryAdapters) = sortedBonded.partition { it.isNonObdClass }
    val showNewAdapters = newAdaptersOpen ?: (savedCars?.isEmpty() == true)

    Scaffold(topBar = { TopAppBar(title = { ObdAdapterTitle(connectionState, cars.isNotEmpty(), activeAdapterName) }) }) { padding ->
        LazyColumn(modifier = Modifier.fillMaxSize().padding(padding)) {
            item {
                ConnectionStatusRow(
                    connectionState,
                    activeAdapterName,
                    canRetry = adapterKey != null,
                    onDisconnect = viewModel::disconnect,
                    onRetry = viewModel::retryConnect,
                )
            }

            suggestedPreset?.takeIf { connectionState is ObdConnectionState.Connected }?.let { better ->
                item {
                    SuggestedPresetCard(
                        better = better,
                        current = presets.firstOrNull { it.id == activePresetId },
                        onSwitch = { viewModel.selectPreset(better) },
                        onKeep = { viewModel.declineSuggestedPreset(better) },
                    )
                }
            }

            item { SectionHeader("Connect", expanded = connectOpen, onToggle = { connectOpen = !connectOpen }) }
            if (connectOpen) {

                if (cars.isNotEmpty()) {
                    item {
                        Text(
                            "Saved cars (${cars.size} of ${SavedAdapters.MAX})",
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        )
                    }
                    items(cars, key = { it.key }) { car ->
                        SavedCarRow(
                            car = car,
                            status = carStatus(car),
                            onConnect = { viewModel.connect(car.key) },
                            onEdit = { carToEdit = car },
                            onForget = { carToForget = car },
                        )
                    }
                }

                item { SubsectionHeader("Add an adapter", expanded = showNewAdapters, onToggle = { newAdaptersOpen = !showNewAdapters }) }
                if (showNewAdapters) {
                    item {
                        Text(
                            "Scan for nearby Bluetooth LE adapters, or pair a Classic adapter once in Android's Bluetooth settings and refresh.",
                            modifier = Modifier.padding(horizontal = 32.dp),
                        )
                    }
                    item { ScanButton(isScanning, viewModel::scanForBleDevices) }
                    item {
                        OutlinedButton(
                            onClick = viewModel::refreshBondedDevices,
                            modifier = Modifier.padding(horizontal = 32.dp),
                        ) { Text("Refresh paired adapters") }
                    }
                    val found = (primaryAdapters + obdBleDevices.filter { it.address !in savedAddresses }).distinctBy { it.address }
                    if (found.isEmpty()) {
                        item { Text("No new adapters found yet.", modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp)) }
                    }
                    items(found, key = { it.address }) { device: BondedDevice ->
                        DeviceRow(device, isThisConnecting = isConnecting && device.address == activeAddress, onConnect = { newDevice = device })
                    }
                    val others = otherDevices.filter { d -> found.none { it.address == d.address } }
                    if (others.isNotEmpty()) {
                        item {
                            SubsectionHeader(
                                "Other paired devices (${others.size})",
                                expanded = otherDevicesOpen,
                                onToggle = { otherDevicesOpen = !otherDevicesOpen },
                            )
                        }
                        if (otherDevicesOpen) {
                            item {
                                Text(
                                    "These paired devices (watches, audio, phones) are unlikely to be OBD-II adapters.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 32.dp, vertical = 4.dp),
                                )
                            }
                            items(others, key = { it.address }) { device: BondedDevice ->
                                DeviceRow(
                                    device,
                                    isThisConnecting = isConnecting && device.address == activeAddress,
                                    quiet = true,
                                    onConnect = { newDevice = device },
                                )
                            }
                        }
                    }
                }
            }

            item {
                SectionHeader(
                    "Sensors (optional)",
                    expanded = sensorsOpen,
                    onToggle = { sensorsOpen = !sensorsOpen },
                    // A sensor is claimed until forgotten, so this marks "one has been set up".
                    badge = if (claimedSensors.isNotEmpty()) "${claimedSensors.size} set up" else null,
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
                    val driverName = SensorDrivers.byId(claim.driverId)?.displayName ?: claim.driverId
                    val headline = if (driverName.startsWith(claim.label, ignoreCase = true)) driverName else "${claim.label} - $driverName"
                    ListItem(
                        headlineContent = { Text(headline) },
                        supportingContent = { Text("${claim.address} - ${sensorStatusText(status)}") },
                        trailingContent = { OutlinedButton(onClick = { sensorToForget = claim }) { Text("Forget") } },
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
        }
    }

    newDevice?.let { device ->
        NewAdapterDialog(
            device = device,
            presets = presets,
            initialPresetId = activePresetId,
            savedCars = cars,
            onDismiss = { newDevice = null },
            onConnect = { label, presetId, replacing ->
                viewModel.connectNew(device.address, device.name.takeIf { it != device.address }, label, presetId, replacing)
                newDevice = null
            },
        )
    }

    carToEdit?.let { car ->
        EditCarDialog(
            car = car,
            activePresetName = presets.firstOrNull { it.id == activePresetId }?.displayName,
            inUse = inSession && car.key == adapterKey,
            onDismiss = { carToEdit = null },
            onSave = { label, useCurrentSetup ->
                viewModel.updateSavedCar(car.key, label, useCurrentSetup)
                carToEdit = null
            },
        )
    }

    carToForget?.let { car ->
        AlertDialog(
            onDismissRequest = { carToForget = null },
            title = { Text("Forget ${car.name}?") },
            text = { Text("The app stops connecting to ${car.adapterName} by itself. The vehicle profile and dashboard imported for this car are removed with it.") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.forgetSavedCar(car.key)
                    carToForget = null
                }) { Text("Forget") }
            },
            dismissButton = { TextButton(onClick = { carToForget = null }) { Text("Cancel") } },
        )
    }

    sensorToForget?.let { claim ->
        AlertDialog(
            onDismissRequest = { sensorToForget = null },
            title = { Text("Forget sensor?") },
            text = { Text("Stop tracking ${claim.label} (${claim.address})?") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.forgetSensor(claim.address)
                    sensorToForget = null
                }) { Text("Forget") }
            },
            dismissButton = {
                TextButton(onClick = { sensorToForget = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun ObdAdapterTitle(state: ObdConnectionState, hasKnownAdapter: Boolean, adapterName: String?) {
    val (label, color) = when (state) {
        ObdConnectionState.Connected -> "Connected" to Color(0xFF2E7D32)
        ObdConnectionState.Connecting, ObdConnectionState.Initializing -> "Connecting" to Color(0xFFF9A825)
        ObdConnectionState.Disconnected -> (if (hasKnownAdapter) "Disconnected" else "Not set up") to Color(0xFF757575)
        is ObdConnectionState.Error -> "Error" to Color(0xFFC62828)
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(if (adapterName != null && (state is ObdConnectionState.Connected || state is ObdConnectionState.Connecting || state is ObdConnectionState.Initializing)) "OBD: $adapterName" else "OBD adapter:")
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
private fun DeviceRow(
    device: BondedDevice,
    isThisConnecting: Boolean,
    quiet: Boolean = false,
    onConnect: (String) -> Unit,
) {
    val subtitle = buildList {
        if (device.isNonObdClass) add("Not an OBD-II device class")
        add(device.address)
    }.joinToString(" \u00B7 ")
    ListItem(
        headlineContent = { Text(device.name) },
        supportingContent = { Text(subtitle) },
        trailingContent = {
            // Always enabled, even mid-attempt - tapping a different device cancels whatever was
            // connecting and starts fresh instead of being locked out until it finishes/times out.
            if (quiet) {
                OutlinedButton(onClick = { onConnect(device.address) }) {
                    Text(if (isThisConnecting) "Connecting..." else "Connect")
                }
            } else {
                Button(onClick = { onConnect(device.address) }) {
                    Text(if (isThisConnecting) "Connecting..." else "Connect")
                }
            }
        },
    )
}

@Composable
private fun ConnectionStatusRow(
    state: ObdConnectionState,
    adapterName: String?,
    canRetry: Boolean,
    onDisconnect: () -> Unit,
    onRetry: () -> Unit,
) {
    // The state itself is the pill in the title bar; this adds only what the pill can't say.
    Column(
        modifier = Modifier.padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val target = adapterName ?: "adapter"
        if (state is ObdConnectionState.Error) {
            Text(state.message, color = MaterialTheme.colorScheme.error)
            Text(
                "Make sure the vehicle is on, the OBD-II adapter is firmly seated, and Bluetooth is in range.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (canRetry) {
                OutlinedButton(onClick = onRetry) { Text("Retry $target") }
            }
        }
        if (state == ObdConnectionState.Connecting) Text("Connecting to $target\u2026")
        if (state == ObdConnectionState.Initializing) Text("Initializing $target\u2026")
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
    val age = status.lastPacketMillis?.let {
        val sec = ((System.currentTimeMillis() - it) / 1000).coerceAtLeast(0L)
        val formatted = when {
            sec < 60 -> "${sec}s"
            sec < 3600 -> "${sec / 60}m"
            sec < 86400 -> "${sec / 3600}h"
            else -> "${sec / 86400}d"
        }
        " - last packet $formatted ago"
    } ?: ""
    val counts = when {
        status.packets == 0 -> ""
        status.unparsed == status.packets -> ", ${status.packets} packets, none understood"
        status.unparsed > 0 -> ", ${status.packets} packets (${status.unparsed} not understood)"
        else -> ", ${status.packets} packets"
    }
    val state = if (status.state == SensorState.OFF) "off" else status.state.name.lowercase()
    return "$state$age$counts"
}
