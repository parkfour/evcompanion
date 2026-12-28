package com.evcompanion.phone

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.layout.fillMaxSize
import androidx.core.content.ContextCompat
import com.evcompanion.App
import com.evcompanion.phone.ui.AppNavGraph
import com.evcompanion.phone.viewmodel.MainViewModel

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()
    private var showLocationNote by mutableStateOf(false)

    private val requestPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.refreshBondedDevices()
        val container = (application as App).container
        // The provider is created at app start, before the user could have granted location.
        container.vehicleLocationProvider.run {
            updateLastKnownLocation()
            startListening()
        }
        container.reconnectIfPermitted()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
        )

        if (savedInstanceState == null) (application as App).container.reconnectIfPermitted()
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        // Location is explained before Android asks for it, once; after that it's up to Android's settings.
        showLocationNote = !isGranted(Manifest.permission.ACCESS_FINE_LOCATION) &&
            !isGranted(Manifest.permission.ACCESS_COARSE_LOCATION) && !prefs.getBoolean(LOCATION_ASKED_KEY, false)
        if (!showLocationNote) requestMissingPermissions(withLocation = false)

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    AppNavGraph(viewModel)
                    if (showLocationNote) {
                        LocationNote { allowed ->
                            prefs.edit().putBoolean(LOCATION_ASKED_KEY, true).apply()
                            showLocationNote = false
                            requestMissingPermissions(withLocation = allowed)
                        }
                    }
                }
            }
        }
    }

    private fun isGranted(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun requestMissingPermissions(withLocation: Boolean) {
        val needed = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
                add(Manifest.permission.BLUETOOTH_SCAN)
            }
            // Pre-31 BLE scanning needs location (no neverForLocation flag there); on every
            // version it also feeds the nearby-charger list. Android 12+ wants COARSE alongside FINE.
            if (withLocation) {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
                add(Manifest.permission.ACCESS_COARSE_LOCATION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filterNot(::isGranted)
        if (needed.isNotEmpty()) requestPermissions.launch(needed.toTypedArray())
    }

    private companion object {
        const val PREFS = "permission_prefs"
        const val LOCATION_ASKED_KEY = "location_asked"
    }
}

@Composable
private fun LocationNote(onAnswer: (allowed: Boolean) -> Unit) {
    AlertDialog(
        onDismissRequest = { onAnswer(false) },
        // Only the buttons or Back answer it: a stray tap beside it shouldn't count as "no".
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text("Show stations near you?") },
        text = {
            Text(
                "Car Companion uses your location to list nearby EV chargers or gas stations on the car screen. " +
                    "It sends your position to public station directories, not to us." +
                    (if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) " This version of Android also needs it to find Bluetooth LE adapters." else "") +
                    "\n\nEverything else works without it. You can change this later in Android's settings.",
            )
        },
        confirmButton = { TextButton(onClick = { onAnswer(true) }) { Text("Continue") } },
        dismissButton = { TextButton(onClick = { onAnswer(false) }) { Text("Not now") } },
    )
}
