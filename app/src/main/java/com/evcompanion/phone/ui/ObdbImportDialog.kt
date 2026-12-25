package com.evcompanion.phone.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.evcompanion.core.preset.ObdbConverter.CarKind

private val MODEL_YEARS = 1996..2100

/** Asks what an OBDb file leaves out: which car, which model year, and what it runs on. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ObdbImportDialog(
    suggestedName: String,
    onImport: (name: String, year: Int, kind: CarKind) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(suggestedName) }
    var yearText by rememberSaveable { mutableStateOf("") }
    var kind by rememberSaveable { mutableStateOf<CarKind?>(null) }
    val year = yearText.toIntOrNull()?.takeIf { it in MODEL_YEARS }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Import OBDb signal set") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("OBDb files cover several model years. Tell us about your car:", style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Car name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = yearText,
                    onValueChange = { yearText = it.filter(Char::isDigit).take(4) },
                    label = { Text("Model year") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CarKind.entries.forEach {
                        FilterChip(selected = kind == it, onClick = { kind = it }, label = { Text(it.label) })
                    }
                }
                Text(
                    "Signal data from OBDb contributors, licensed under CC BY-SA 4.0.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onImport(name.trim(), year!!, kind!!) },
                enabled = name.isNotBlank() && year != null && kind != null,
            ) { Text("Import") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
