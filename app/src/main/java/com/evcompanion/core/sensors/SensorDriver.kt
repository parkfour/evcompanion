package com.evcompanion.core.sensors

import com.evcompanion.core.preset.PidCategory
import java.util.UUID

/** One decoded quantity. Published as "<device label> <quantity>", e.g. "BM6 Voltage". */
data class SensorReading(
    val quantity: String,
    val short: String,
    val value: Double,
    val unit: String,
    val category: PidCategory = PidCategory.CLIMATE,
)

/**
 * A GATT sensor: subscribe to [notifyUuid] (looked up in [serviceUuid], or in any service when
 * that's unknown) and, if given, write [startCommand] to [writeUuid] once notifications are on.
 */
class GattSpec(
    val notifyUuid: UUID,
    val serviceUuid: UUID? = null,
    val writeUuid: UUID? = null,
    val startCommand: ByteArray? = null,
)

/**
 * Turns one device type's packets into readings. Knows nothing about the dashboard or Android
 * Bluetooth: [SensorHub] does the radio work and hands [decode] either a GATT notification
 * ([gatt] set) or a raw advertisement ([gatt] null). The bytes passed in are exactly the ones a
 * `SENSOR RX` log line records, so a tester's log replays through the same code.
 */
interface SensorDriver {
    /** Stable id stored with a claimed device and written to logs - never rename. */
    val id: String
    val displayName: String
    /** Default prefix for this device's value names; also the dashboard names, so keep stable. */
    val label: String
    val gatt: GattSpec?

    /** Whether a discovery-scan [advert] looks like this device type. */
    fun recognizes(advert: Advertisement): Boolean

    /** Readings in [packet], or null if it isn't a packet this driver understands. */
    fun decode(packet: ByteArray): List<SensorReading>?
}

object SensorDrivers {
    val all: List<SensorDriver> = listOf(Bm6Driver, Bm2Driver, RuuviDriver, BtHomeDriver)

    fun byId(id: String): SensorDriver? = all.firstOrNull { it.id == id }

    fun recognize(advert: Advertisement): SensorDriver? = all.firstOrNull { it.recognizes(advert) }
}
