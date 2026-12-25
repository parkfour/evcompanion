package com.evcompanion.phone.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.evcompanion.core.preset.Preset

/** Picker sections: heading -> bundled preset ids, in display order. Anything else is "Imported". */
internal val PRESET_GROUPS = listOf(
    "GAS / DIESEL / HYBRID - any car (standard OBD-II)" to listOf("generic_obd2_gas", "generic_obd2_diesel", "generic_obd2_hybrid"),
    "EV - US E-GMP Platform (800V)" to listOf(
        "ioniq5_awd_77kwh", "ioniq5_rwd_77kwh", "ioniq6_awd_77kwh", "kia_ev6_awd_77kwh", "kia_ev9_awd_99kwh", "genesis_gv60_awd",
    ),
    "EV - Hyundai / Kia 400V (FWD)" to listOf(
        "hyundai_kona_ev_64kwh", "hyundai_kona_ev_2024_65kwh", "kia_niro_ev_64kwh", "kia_soul_ev_64kwh",
    ),
    "EV - Ford (Mustang Mach-E / Lightning)" to listOf("ford_mustang_mache", "ford_f150_lightning"),
    "EV - Chevrolet" to listOf("chevy_bolt_ev_65kwh", "chevy_equinox_ev_85kwh"),
    "EV - Volkswagen / Porsche" to listOf("vw_id4_82kwh", "porsche_taycan_93kwh"),
    "EV - Polestar / BMW (special adapters)" to listOf("polestar_2_78kwh", "bmw_i4_84kwh"),
    "EV - any car (standard OBD-II)" to listOf("generic_ev"),
)

/** Every preset under its heading; [selectedId] is ticked. */
@Composable
internal fun PresetMenuItems(presets: List<Preset>, selectedId: String?, onSelect: (Preset) -> Unit) {
    val known = PRESET_GROUPS.flatMap { it.second }.toSet()
    val groups = PRESET_GROUPS.map { (title, ids) -> title to presets.filter { it.id in ids } } +
        ("Imported presets" to presets.filter { it.id !in known })

    groups.filter { it.second.isNotEmpty() }.forEachIndexed { i, (title, group) ->
        if (i > 0) HorizontalDivider()
        DropdownMenuItem(
            text = { Text(title, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary) },
            onClick = {},
            enabled = false,
        )
        group.forEach { preset ->
            DropdownMenuItem(
                text = {
                    Column {
                        Text(preset.displayName, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "${preset.rows.size} PIDs · ${preset.queryGroups.size} queries/cycle",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                onClick = { onSelect(preset) },
                trailingIcon = if (preset.id == selectedId) {
                    { Text("✓", color = MaterialTheme.colorScheme.primary) }
                } else null,
            )
        }
    }
}

/** A dropdown field for one preset; [footer] adds entries below the list, given a way to close it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PresetDropdown(
    label: String,
    presets: List<Preset>,
    selectedId: String?,
    onSelect: (Preset) -> Unit,
    footer: @Composable (close: () -> Unit) -> Unit = {},
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }, modifier = Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = presets.firstOrNull { it.id == selectedId }?.displayName ?: "Select vehicle preset...",
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            PresetMenuItems(presets, selectedId) {
                expanded = false
                onSelect(it)
            }
            footer { expanded = false }
        }
    }
}
