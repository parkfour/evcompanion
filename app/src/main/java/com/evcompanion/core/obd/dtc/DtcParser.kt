package com.evcompanion.core.obd.dtc

/**
 * Decodes raw OBD-II (SAE J1979) and UDS (ISO 14229) diagnostic trouble code response bytes
 * into standard alphanumeric DTC codes (Pxxxx, Cxxxx, Bxxxx, Uxxxx).
 */
object DtcParser {

    private const val NON_CAN_FRAME = 7

    /**
     * Parses bytes from a UDS Service 0x19 (ReadDTCInformation) sub-function 0x02 response.
     * Expected positive response payload:
     *   [0x59] [0x02] [DTCStatusAvailabilityMask] [DTC_H] [DTC_M] [DTC_L] [Status] ...
     *
     * Each DTC entry is 4 bytes:
     * - 2 bytes standard DTC number (decoded via [formatDtcBytes])
     * - 1 byte failure type / subtype
     * - 1 byte status mask (bit 0 = testFailed, bit 3 = confirmedDTC, etc.)
     */
    fun parseUdsDtc(bytes: ByteArray, header: String?, ecuName: String? = null): List<DtcCode> {
        if (bytes.size < 3) return emptyList()
        val sid = bytes[0].toInt() and 0xFF
        val subFunc = bytes[1].toInt() and 0xFF
        if (sid != 0x59 || subFunc != 0x02) return emptyList()

        val results = mutableListOf<DtcCode>()
        var offset = 3
        while (offset + 3 < bytes.size) {
            val byte1 = bytes[offset].toInt() and 0xFF
            val byte2 = bytes[offset + 1].toInt() and 0xFF
            val failureType = bytes[offset + 2].toInt() and 0xFF
            val status = bytes[offset + 3].toInt() and 0xFF

            val dtcCode = formatDtcBytes(byte1, byte2)
            if (dtcCode != "P0000") {
                results.add(
                    DtcCode(
                        code = dtcCode,
                        header = header,
                        ecuName = ecuName,
                        statusByte = status,
                        failureTypeByte = failureType,
                    ),
                )
            }
            offset += 4
        }
        return results
    }

    /**
     * Parses bytes from a standard OBD-II Mode 03 (Stored DTCs) or Mode 07 (Pending DTCs) response.
     * Expected positive response payload:
     *   [0x43 or 0x47] [optional Count byte] [DTC1_H] [DTC1_L] [DTC2_H] [DTC2_L] ...
     */
    fun parseStandardObdDtc(bytes: ByteArray, header: String? = "7DF", ecuName: String? = "OBD"): List<DtcCode> {
        if (bytes.isEmpty()) return emptyList()
        val sid = bytes[0].toInt() and 0xFF
        if (sid != 0x43 && sid != 0x47) return emptyList()

        // A broadcast (7DF) query on CAN gets one "[sid] [count] [codes...]" record per ECU, joined
        // together - e.g. five ECUs with nothing stored send 43 00 43 00 43 00 43 00 43 00. Read
        // each record by its count; reading them as one flat payload turned every later "43 00"
        // into a phantom C0300.
        splitCanRecords(bytes, sid)?.let { records ->
            return records.flatMap { decodePairs(it, 0, header, ecuName) }
        }

        // Before CAN there is no count: each ECU sends 7-byte frames, always three codes, zero-padded.
        if (bytes.size % NON_CAN_FRAME == 0 && (bytes.indices step NON_CAN_FRAME).all { (bytes[it].toInt() and 0xFF) == sid }) {
            return bytes.asList().chunked(NON_CAN_FRAME).flatMap { decodePairs(it.toByteArray(), 1, header, ecuName) }
        }

        // If (bytes.size - 1) is odd, offset 1 is the DTC count byte. If even, DTCs start at offset 1.
        val startOffset = if ((bytes.size - 1) % 2 != 0) 2 else 1
        return decodePairs(bytes, startOffset, header, ecuName)
    }

    /** The DTC bytes of each ECU's CAN record, or null when [bytes] isn't exactly a run of them. */
    private fun splitCanRecords(bytes: ByteArray, sid: Int): List<ByteArray>? {
        val records = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < bytes.size) {
            if (offset + 1 >= bytes.size || (bytes[offset].toInt() and 0xFF) != sid) return null
            val end = offset + 2 + (bytes[offset + 1].toInt() and 0xFF) * 2
            if (end > bytes.size) return null
            records.add(bytes.copyOfRange(offset + 2, end))
            offset = end
        }
        return records
    }

    private fun decodePairs(bytes: ByteArray, startOffset: Int, header: String?, ecuName: String?): List<DtcCode> {
        val results = mutableListOf<DtcCode>()
        var offset = startOffset
        while (offset + 1 < bytes.size) {
            val byte1 = bytes[offset].toInt() and 0xFF
            val byte2 = bytes[offset + 1].toInt() and 0xFF
            if (byte1 != 0 || byte2 != 0) {
                val dtcCode = formatDtcBytes(byte1, byte2)
                if (dtcCode != "P0000") {
                    results.add(
                        DtcCode(
                            code = dtcCode,
                            header = header,
                            ecuName = ecuName,
                        ),
                    )
                }
            }
            offset += 2
        }
        return results
    }

    /**
     * Formats two raw DTC bytes into a standard 5-character SAE J2012 / ISO 15031-6 string:
     * - High 2 bits: 00 -> 'P', 01 -> 'C', 10 -> 'B', 11 -> 'U'
     * - Next 2 bits: 0..3
     * - Next 4 bits: hex digit
     * - Low 8 bits: two hex digits
     *
     * Example: 0x01, 0x23 -> "P0123"
     * Example: 0xC1, 0x00 -> "U0100"
     * Example: 0x82, 0x34 -> "B0234"
     * Example: 0x55, 0x67 -> "C1567"
     */
    fun formatDtcBytes(byte1: Int, byte2: Int): String {
        val categoryPrefix = when ((byte1 and 0xC0) ushr 6) {
            0 -> 'P'
            1 -> 'C'
            2 -> 'B'
            3 -> 'U'
            else -> 'P'
        }
        val digit2 = (byte1 and 0x30) ushr 4
        val digit3 = byte1 and 0x0F
        val digit4 = (byte2 and 0xF0) ushr 4
        val digit5 = byte2 and 0x0F
        return "%c%X%X%X%X".format(categoryPrefix, digit2, digit3, digit4, digit5)
    }
}
