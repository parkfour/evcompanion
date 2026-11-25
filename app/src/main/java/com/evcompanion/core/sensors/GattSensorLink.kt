package com.evcompanion.core.sensors

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import com.evcompanion.core.debug.DebugFileLogger
import java.util.UUID

enum class SensorState { OFF, SEARCHING, CONNECTED, RECEIVING }

/**
 * Background GATT link to one sensor (generalised from the old BM6-only monitor). Uses
 * autoConnect, so Android reconnects by itself whenever the device is back in range, and a
 * missing sensor never blocks or errors anything else. On connect it logs the device's whole
 * GATT table, so a "connected but no data" report shows what the device actually offers.
 */
@SuppressLint("MissingPermission") // BLUETOOTH_CONNECT is checked by the caller first
internal class GattSensorLink(
    private val context: Context,
    private val address: String,
    private val spec: GattSpec,
    private val logName: String,
    private val onState: (SensorState) -> Unit,
    private val onPacket: (ByteArray) -> Unit,
) {
    @Volatile private var gatt: BluetoothGatt? = null
    /** Set by [stop]; Android can still deliver callbacks afterwards - they must not revive the sensor. */
    @Volatile private var closed = false

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (closed) return
            DebugFileLogger.i(TAG, "$logName connection state=$newState status=$status")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                onState(SensorState.CONNECTED)
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                onState(SensorState.SEARCHING) // autoConnect keeps the request alive
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (closed) return
            DebugFileLogger.i(TAG, "GATT $logName status=$status: ${describe(g)}")
            if (status != BluetoothGatt.GATT_SUCCESS) return
            val notify = find(g, spec.notifyUuid)
            if (notify == null) {
                DebugFileLogger.w(TAG, "$logName has no ${spec.notifyUuid} characteristic - wrong device type?")
                return
            }
            g.setCharacteristicNotification(notify, true)
            val cccd = notify.getDescriptor(CCCD_UUID) ?: return sendStart(g)
            val enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(cccd, enable)
            } else {
                @Suppress("DEPRECATION")
                cccd.value = enable
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
        }

        // The start command has to wait for the CCCD write - GATT allows one outstanding op.
        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (closed) return
            DebugFileLogger.i(TAG, "$logName notifications enabled status=$status")
            sendStart(g)
        }

        @Deprecated("Pre-33 callback", ReplaceWith(""))
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            if (!closed) onPacket(characteristic.value ?: return)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (!closed) onPacket(value)
        }
    }

    private fun find(g: BluetoothGatt, uuid: UUID): BluetoothGattCharacteristic? =
        spec.serviceUuid?.let { g.getService(it)?.getCharacteristic(uuid) }
            ?: g.services.firstNotNullOfOrNull { it.getCharacteristic(uuid) }

    private fun sendStart(g: BluetoothGatt) {
        val command = spec.startCommand ?: return
        val write = spec.writeUuid?.let { find(g, it) } ?: return
        val type = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(write, command, type)
        } else {
            @Suppress("DEPRECATION")
            write.value = command
            write.writeType = type
            @Suppress("DEPRECATION")
            g.writeCharacteristic(write)
        }
    }

    /** "fff0[fff1(R,N) fff3(W)] 180a[...]" - short UUIDs where they're SIG-base UUIDs. */
    private fun describe(g: BluetoothGatt): String = g.services.joinToString(" ") { service ->
        val chars = service.characteristics.joinToString(" ") { c -> "${short(c.uuid)}(${props(c.properties)})" }
        "${short(service.uuid)}[$chars]"
    }

    private fun short(uuid: UUID): String {
        val s = uuid.toString()
        return if (s.endsWith("-0000-1000-8000-00805f9b34fb") && s.startsWith("0000")) s.substring(4, 8) else s
    }

    private fun props(p: Int): String = buildList {
        if (p and BluetoothGattCharacteristic.PROPERTY_READ != 0) add("R")
        if (p and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) add("W")
        if (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) add("Wn")
        if (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) add("N")
        if (p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) add("I")
    }.joinToString(",")

    fun start() {
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return
        val device = runCatching { adapter.getRemoteDevice(address) }.getOrNull() ?: return
        DebugFileLogger.i(TAG, "starting link to $logName")
        onState(SensorState.SEARCHING)
        gatt = try {
            device.connectGatt(context, true, callback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            DebugFileLogger.w(TAG, "no BLUETOOTH_CONNECT permission: ${e.message}")
            onState(SensorState.OFF)
            null
        }
    }

    fun stop() {
        closed = true
        val g = gatt ?: return
        gatt = null
        runCatching { g.disconnect() }
        runCatching { g.close() }
    }

    companion object {
        private const val TAG = "SensorLink"
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
