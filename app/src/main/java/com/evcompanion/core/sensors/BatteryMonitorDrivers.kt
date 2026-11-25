package com.evcompanion.core.sensors

import com.evcompanion.core.bm6.Bm6Protocol
import com.evcompanion.core.preset.PidCategory
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

private val FFF0: UUID = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
private val FFF3: UUID = UUID.fromString("0000fff3-0000-1000-8000-00805f9b34fb")
private val FFF4: UUID = UUID.fromString("0000fff4-0000-1000-8000-00805f9b34fb")

/** BM6 / ANCEL BM200 12V monitor - protocol in [Bm6Protocol]. Verified on real hardware. */
object Bm6Driver : SensorDriver {
    override val id = "bm6"
    override val displayName = "BM6 / ANCEL BM200"
    override val label = "BM6"
    override val gatt = GattSpec(notifyUuid = FFF4, serviceUuid = FFF0, writeUuid = FFF3, startCommand = Bm6Protocol.startCommand)

    override fun recognizes(advert: Advertisement) = advert.name?.contains("BM6", ignoreCase = true) == true

    override fun decode(packet: ByteArray): List<SensorReading>? = Bm6Protocol.parse(packet)?.let {
        listOf(
            SensorReading("Voltage", "V", it.voltage, "V", PidCategory.BATTERY),
            SensorReading("SOC", "SOC", it.socPercent, "%", PidCategory.BATTERY),
            SensorReading("Temperature", "TEMP", it.temperatureC, "°C", PidCategory.BATTERY),
        )
    }
}

/**
 * BM2 (Leagend "Battery Monitor") 12V monitor, per github.com/KrystianD/bm2-battery-monitor:
 * notifications on FFF4 stream by themselves (no start command), each 16-byte block AES-128
 * encrypted with a fixed key (their code restarts CBC with a zero IV per block, i.e. ECB).
 * Decrypted voltage packets start 0xF5; volts = (big-endian u16 at bytes 1-2 >> 4) / 100.
 * Voltage only - the BM2 doesn't report SOC or temperature. UNTESTED on hardware: the advertised
 * name and service UUID aren't documented, hence the loose [recognizes] and no [GattSpec.serviceUuid].
 */
object Bm2Driver : SensorDriver {
    override val id = "bm2"
    override val displayName = "BM2 (Leagend)"
    override val label = "BM2"
    override val gatt = GattSpec(notifyUuid = FFF4)

    private val KEY = "6C656167656E64FFFE31383832343636".hexToByteArray()

    override fun recognizes(advert: Advertisement): Boolean {
        val name = advert.name ?: return false
        return name.contains("BM2", ignoreCase = true) || name.contains("Battery Monitor", ignoreCase = true)
    }

    override fun decode(packet: ByteArray): List<SensorReading>? {
        if (packet.isEmpty() || packet.size % 16 != 0) return null
        val plain = crypt(Cipher.DECRYPT_MODE, packet)
        if (plain.u8(0) != 0xF5) return null
        val volts = (plain.u16be(1) shr 4) / 100.0
        return listOf(SensorReading("Voltage", "V", volts, "V", PidCategory.BATTERY))
    }

    internal fun crypt(mode: Int, data: ByteArray): ByteArray =
        Cipher.getInstance("AES/ECB/NoPadding").run {
            init(mode, SecretKeySpec(KEY, "AES"))
            doFinal(data)
        }
}
