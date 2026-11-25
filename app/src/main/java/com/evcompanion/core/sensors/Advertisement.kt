package com.evcompanion.core.sensors

/**
 * One BLE advertisement, kept as its raw bytes (the same bytes a `SENSOR RX`/`SCAN:` log line
 * records) and parsed here rather than via Android's ScanRecord, so drivers decode identically
 * live, in replay, and in plain JVM unit tests.
 */
class Advertisement(val name: String?, val address: String, val rssi: Int, raw: ByteArray) {
    /**
     * Cut after the last complete AD structure, dropping the zero padding of Android's fixed
     * 62-byte buffer. (Not "trailing zeros": a final value of 0, e.g. a BTHome button, is data.)
     */
    val raw: ByteArray = raw.copyOf(structuresEnd(raw))

    private val structures: List<Pair<Int, ByteArray>> = parseStructures(this.raw)

    /** Service data for a 16-bit UUID (e.g. 0xFCD2 for BTHome), without the UUID bytes. */
    fun serviceData16(uuid: Int): ByteArray? = payload(AD_SERVICE_DATA_16, uuid)

    /** Manufacturer data for a Bluetooth SIG company id (e.g. 0x0499 for Ruuvi), without the id bytes. */
    fun manufacturerData(companyId: Int): ByteArray? = payload(AD_MANUFACTURER, companyId)

    /** Both structure types start with a little-endian 16-bit id, stripped from the result. */
    private fun payload(adType: Int, id: Int): ByteArray? =
        structures.firstOrNull { (type, data) -> type == adType && data.size >= 2 && data.u16le(0) == id }
            ?.second?.let { it.copyOfRange(2, it.size) }

    companion object {
        private const val AD_SERVICE_DATA_16 = 0x16
        private const val AD_MANUFACTURER = 0xFF

        /** AD structures are `[length][type][length-1 bytes]...`; a zero length ends the list. */
        fun parseStructures(raw: ByteArray): List<Pair<Int, ByteArray>> {
            val out = mutableListOf<Pair<Int, ByteArray>>()
            forEachStructure(raw) { start, len -> out += raw.u8(start + 1) to raw.copyOfRange(start + 2, start + 1 + len) }
            return out
        }

        private fun structuresEnd(raw: ByteArray): Int {
            var end = 0
            forEachStructure(raw) { start, len -> end = start + 1 + len }
            return end
        }

        private inline fun forEachStructure(raw: ByteArray, onStructure: (start: Int, len: Int) -> Unit) {
            var i = 0
            while (i < raw.size) {
                val len = raw.u8(i)
                if (len == 0 || i + 1 + len > raw.size) break // end marker, or truncated structure
                onStructure(i, len)
                i += 1 + len
            }
        }
    }
}

internal fun ByteArray.u8(i: Int): Int = this[i].toInt() and 0xFF
internal fun ByteArray.u16le(i: Int): Int = u8(i) or (u8(i + 1) shl 8)
internal fun ByteArray.u16be(i: Int): Int = (u8(i) shl 8) or u8(i + 1)
internal fun ByteArray.s16be(i: Int): Int = u16be(i).toShort().toInt()
internal fun ByteArray.toHex(): String = joinToString("") { "%02X".format(it) }
internal fun String.hexToByteArray(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
