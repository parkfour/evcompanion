package com.evcompanion.core.polling

import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.IntentCompat
import com.evcompanion.App

/**
 * A Bluetooth link came up. In the manifest, so it also works after a reboot, an app update or
 * Android closing the app; this broadcast is one of the few that may start a foreground service
 * from the background.
 */
class CarBluetoothReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
        val container = (context.applicationContext as App).container
        // Already running but gave up after the last drive: any link is reason enough to look again.
        container.pollingEngine.retryIfGaveUp()

        if (!isCarClass(deviceClass(intent)) || container.pollingEngine.isConnecting) return
        val starting = container.reconnectLastDeviceIfPermitted(waitForCar = true) ?: return
        val pending = goAsync()
        starting.invokeOnCompletion { pending.finish() }
    }

    private fun deviceClass(intent: Intent): Int? = try {
        IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            ?.bluetoothClass?.deviceClass
    } catch (e: SecurityException) {
        null // Bluetooth permission not granted - nothing to connect with anyway
    }

    companion object {
        /** Head units report as hands-free or car audio; earbuds normally as headset/headphones. */
        internal fun isCarClass(deviceClass: Int?): Boolean =
            deviceClass == BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE ||
                deviceClass == BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO
    }
}
