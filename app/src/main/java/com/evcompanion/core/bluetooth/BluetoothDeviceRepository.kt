package com.evcompanion.core.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.util.Log
import com.evcompanion.core.debug.DebugFileLogger
import com.evcompanion.core.sensors.Advertisement
import com.evcompanion.core.sensors.SensorDrivers
import com.evcompanion.core.sensors.SensorHub
import com.evcompanion.core.sensors.toHex
import kotlinx.coroutines.delay

/** [advert] is set for BLE scan results - what sensor drivers recognise devices by. */
data class BondedDevice(
    val name: String,
    val address: String,
    val advert: Advertisement? = null,
    val isLikelyObd: Boolean = false,
    val isNonObdClass: Boolean = false,
)

/**
 * Lists already-paired Bluetooth Classic devices, and can also run a short BLE scan - many
 * cheap BLE ELM327 clones don't support classic Bluetooth pairing/bonding at all, so they never
 * show up in the bonded-devices list and can only be found this way. Users of a Classic SPP
 * dongle still just pair it once via system Bluetooth settings; [listBonded] covers that case.
 *
 * Both methods are safe to call before the relevant runtime permission has been granted (e.g.
 * on first launch, before the permission dialog resolves) - they return an empty list instead
 * of throwing, since Android throws a runtime SecurityException here, not just a lint warning.
 */
class BluetoothDeviceRepository(private val context: Context) {

    @SuppressLint("MissingPermission")
    fun listBonded(): List<BondedDevice> {
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            ?: return emptyList()
        return try {
            adapter.bondedDevices.orEmpty().map { device ->
                val name = device.name ?: device.address
                val major = device.bluetoothClass?.majorDeviceClass
                // A name match wins: some ELM327 clones report a PERIPHERAL/COMPUTER class.
                val obdName = OBD_NAME_HINTS.any { hint -> name.contains(hint, ignoreCase = true) }
                val nonObd = !obdName && major in NON_OBD_MAJOR_CLASSES
                val likelyObd = !nonObd && (
                    obdName ||
                        major == BluetoothClass.Device.Major.UNCATEGORIZED ||
                        major == BluetoothClass.Device.Major.MISC
                    )
                BondedDevice(name, device.address, isLikelyObd = likelyObd, isNonObdClass = nonObd)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "listBonded() called without BLUETOOTH_CONNECT granted yet", e)
            emptyList()
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun scanForBleDevices(durationMillis: Long = 6_000): List<BondedDevice> {
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            ?: return emptyList()

        val found = linkedMapOf<String, BondedDevice>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val device = result.device
                val name = device.name ?: result.scanRecord?.deviceName
                val advert = Advertisement(name, device.address, result.rssi, result.scanRecord?.bytes ?: ByteArray(0))
                found[device.address] = BondedDevice(name ?: device.address, device.address, advert)
            }
        }

        val scanner = try {
            adapter.bluetoothLeScanner
        } catch (e: SecurityException) {
            Log.w(TAG, "scanForBleDevices() called without BLUETOOTH_SCAN granted yet", e)
            null
        } ?: return emptyList()

        try {
            scanner.startScan(callback)
        } catch (e: SecurityException) {
            Log.w(TAG, "scanForBleDevices() called without BLUETOOTH_SCAN granted yet", e)
            return emptyList()
        }

        try {
            delay(durationMillis)
        } finally {
            runCatching { scanner.stopScan(callback) }
        }
        found.values.forEach { it.advert?.let(::logScanResult) }
        return found.values.toList()
    }

    /**
     * One line per device seen, so a "my sensor isn't listed / isn't recognised" report shows
     * what was actually nearby and its raw advertisement - enough to write a driver from.
     */
    private fun logScanResult(advert: Advertisement) {
        val driver = SensorDrivers.recognize(advert)?.id ?: "-"
        DebugFileLogger.i(
            TAG,
            "SCAN: name='${advert.name ?: ""}' addr=${SensorHub.shortAddress(advert.address)} rssi=${advert.rssi} " +
                "driver=$driver adv=${advert.raw.toHex()}",
        )
    }

    companion object {
        private const val TAG = "BluetoothDeviceRepository"

        private val NON_OBD_MAJOR_CLASSES = setOf(
            BluetoothClass.Device.Major.AUDIO_VIDEO,
            BluetoothClass.Device.Major.WEARABLE,
            BluetoothClass.Device.Major.PHONE,
            BluetoothClass.Device.Major.COMPUTER,
            BluetoothClass.Device.Major.IMAGING,
            BluetoothClass.Device.Major.HEALTH,
            BluetoothClass.Device.Major.TOY,
            BluetoothClass.Device.Major.PERIPHERAL,
        )

        private val OBD_NAME_HINTS = listOf(
            "OBD", "ELM", "VLINK", "V-LINK", "VEEPEAK", "SCANTOOL",
            "KONNWEI", "CARISTA", "BAFX", "FIXD", "BLUEDRIVER", "ICAR",
            "VGATE", "NEXAS", "TONWON",
        )
    }
}
