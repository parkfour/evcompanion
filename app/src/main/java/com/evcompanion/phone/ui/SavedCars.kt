package com.evcompanion.phone.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.evcompanion.core.adapters.SavedAdapters
import com.evcompanion.core.bluetooth.BondedDevice
import com.evcompanion.core.preset.Preset
import com.evcompanion.phone.viewmodel.SavedCar

private const val MAX_LABEL_LENGTH = 40

@Composable
internal fun PowertrainBadge(isIce: Boolean) {
    // White text on both passes WCAG AA.
    Surface(shape = RoundedCornerShape(50), color = if (isIce) Color(0xFF9A4A00) else Color(0xFF1565C0), contentColor = Color.White) {
        Text(
            if (isIce) "ICE" else "EV",
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

@Composable
internal fun SavedCarRow(
    car: SavedCar,
    status: String?,
    onConnect: () -> Unit,
    onEdit: () -> Unit,
    onForget: () -> Unit,
) {
    ListItem(
        headlineContent = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(car.name, modifier = Modifier.weight(1f, fill = false))
                PowertrainBadge(car.isIce)
            }
        },
        supportingContent = {
            Column {
                if (car.name != car.presetName) Text(car.presetName)
                Text(listOfNotNull(status, car.adapterName, car.address.takeIf { it != car.adapterName }).joinToString(" · "))
                Row {
                    TextButton(onClick = onEdit) { Text("Edit") }
                    TextButton(onClick = onForget) { Text("Forget") }
                }
            }
        },
        trailingContent = {
            if (status != "Connected") Button(onClick = onConnect) { Text(if (status == null) "Connect" else "Retry") }
        },
    )
}

/** The connected car reports something other than the generic preset it was given. */
@Composable
internal fun SuggestedPresetCard(better: Preset, current: Preset?, onSwitch: () -> Unit, onKeep: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Is this the right preset?", style = MaterialTheme.typography.titleSmall)
            Text("Going by what the car reports, \"${better.displayName}\" fits better than \"${current?.displayName ?: "the current one"}\".")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onSwitch) { Text("Switch") }
                TextButton(onClick = onKeep) { Text("Keep current") }
            }
        }
    }
}

/** Asks which car a new adapter is in and, when the list is full, which saved one makes room. */
@Composable
internal fun NewAdapterDialog(
    device: BondedDevice,
    presets: List<Preset>,
    initialPresetId: String?,
    savedCars: List<SavedCar>,
    onDismiss: () -> Unit,
    onConnect: (label: String, presetId: String, replacing: String?) -> Unit,
) {
    var label by remember { mutableStateOf("") }
    var presetId by remember { mutableStateOf(initialPresetId) }
    var replacing by remember { mutableStateOf<String?>(null) }
    val full = savedCars.size >= SavedAdapters.MAX
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Which car is this adapter in?") },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("${device.name} is remembered with this car, and switches the app to it whenever it connects.")
                PresetDropdown("Vehicle preset", presets, presetId, onSelect = { presetId = it.id })
                CarNameField(label, placeholder = "e.g. Family van") { label = it }
                if (full) {
                    Text(
                        "You already have ${SavedAdapters.MAX} saved adapters. Pick one to replace:",
                        color = MaterialTheme.colorScheme.error,
                    )
                    savedCars.forEach { car ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().clickable(role = Role.RadioButton) { replacing = car.key },
                        ) {
                            RadioButton(selected = replacing == car.key, onClick = null, modifier = Modifier.padding(12.dp))
                            Text("${car.name} (${car.adapterName})")
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = presetId != null && (!full || replacing != null),
                onClick = { presetId?.let { onConnect(label, it, replacing) } },
            ) { Text(if (full) "Replace and connect" else "Connect") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun EditCarDialog(
    car: SavedCar,
    activePresetName: String?,
    /** It's connected: its setup already follows Settings. */
    inUse: Boolean,
    onDismiss: () -> Unit,
    onSave: (label: String, useCurrentSetup: Boolean) -> Unit,
) {
    var label by remember { mutableStateOf(car.label.orEmpty()) }
    var useCurrent by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit car") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                CarNameField(label, placeholder = car.presetName) { label = it }
                if (inUse) {
                    Text("Preset, vehicle profile and dashboard changes in Settings are saved to this car while it is connected.")
                } else if (activePresetName != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.toggleable(value = useCurrent, role = Role.Checkbox) { useCurrent = it },
                    ) {
                        Checkbox(checked = useCurrent, onCheckedChange = null, modifier = Modifier.padding(12.dp))
                        Text("Switch it to what is now selected in Settings: $activePresetName, with its vehicle profile and dashboard")
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(label, useCurrent) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun CarNameField(value: String, placeholder: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { onChange(it.take(MAX_LABEL_LENGTH)) },
        label = { Text("Name (optional)") },
        placeholder = { Text(placeholder) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}
