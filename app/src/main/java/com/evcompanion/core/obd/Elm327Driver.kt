package com.evcompanion.core.obd

/**
 * Sequences ELM327 AT commands and OBD/UDS requests on top of a raw [ObdTransport].
 * Not thread-safe - callers (the polling engine) must serialize access, since a single
 * ELM327 adapter only ever processes one command at a time.
 */
class Elm327Driver(
    private val transport: ObdTransport,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {

    var currentHeader: String? = null
        private set

    private var customCraActive = false

    /**
     * Header -> CAN ID to receive on (ATCRA) for ECUs that don't reply on header+8, e.g. the
     * IONIQ 5 body controller 770 -> 778. From the vehicle profile; set by PollingEngine.
     */
    var receiveFilters: Map<String, String> = emptyMap()

    /**
     * Headers whose multi-frame replies need flow control sent to the request ID itself (ATFCSM1),
     * because the reply doesn't come from the ID the adapter would otherwise derive: non-standard
     * request/reply pairs, extended addressing, most 29-bit OEM modules. From the vehicle profile.
     */
    var flowControlHeaders: Set<String> = emptySet()

    /**
     * Header -> UDS session (e.g. "03", extended) an ECU must be in before some of its PIDs answer.
     * Opened when the ECU is first asked and refreshed before the ECU's session timer (~5 s) lapses.
     */
    var diagnosticSessions: Map<String, String> = emptyMap()
    private val sessionOpenedAtMs = mutableMapOf<String, Long>()

    /**
     * Let the adapter find the car's protocol instead of forcing 11-bit CAN - any combustion car
     * might be on 29-bit CAN, or before 2008 not on CAN at all. Requests without a header then go
     * to the protocol's own broadcast address. Set before [initialize].
     */
    var autoProtocol = false
    private var ownHeaderActive = false
    /** The whole-car address on the protocol the search found; null when that isn't CAN. */
    private var broadcastHeader: String? = null

    private var protocol29Bit = false
    private var extendedAddressActive = false
    private var customFlowControlActive = false

    /**
     * Forces the next [requestPid] call to re-send `ATSH`, even if the header hasn't changed.
     * A garbled or failed response can leave the adapter's own internal state out of sync;
     * re-establishing the header gives the stream a clean resync point.
     */
    fun resetHeaderTracking() {
        currentHeader = null
    }

    suspend fun initialize() {
        currentHeader = null
        customCraActive = false
        protocol29Bit = false
        extendedAddressActive = false
        customFlowControlActive = false
        ownHeaderActive = false
        sessionOpenedAtMs.clear()
        // 1. Reset adapter
        transport.sendRaw("ATZ")
        // 2. Turn off echo
        val e0 = transport.sendRaw("ATE0")
        // 3. Linefeeds off
        transport.sendRaw("ATL0")
        // 4. Spaces off
        transport.sendRaw("ATS0")
        // 5. Headers off
        transport.sendRaw("ATH0")
        // 6. Adaptive timing (mode 2 - more aggressive)
        transport.sendRaw("ATAT2")
        // 7. Tighter timeout (0x32 = ~200ms instead of 1024ms default)
        transport.sendRaw("ATST 32")
        // 8. CAN auto-formatting ON
        transport.sendRaw("ATCAF1")
        // 9. CAN flow control ON
        transport.sendRaw("ATCFC1")
        if (autoProtocol) {
            transport.sendRaw("ATSP0")
            // The first request makes the adapter search every protocol, which can take far longer
            // than a normal reply. Get it over with here; a car that stays silent shows up as no data.
            transport.sendRaw("0100", PROTOCOL_SEARCH_TIMEOUT_MS)
            // e.g. "A6": found automatically, protocol 6. 6/8 are 11-bit CAN, 7/9 29-bit CAN.
            val found = transport.sendRaw("ATDPN").trim().lastOrNull()
            protocol29Bit = found == '7' || found == '9'
            broadcastHeader = when (found) {
                '6', '8' -> "7DF"
                '7', '9' -> "18DB33F1"
                else -> null
            }
            return
        }
        // 10. Protocol 6: ISO 15765-4 CAN (11 bit ID, 500 kbaud) - standard for modern EVs
        val sp6 = transport.sendRaw("ATSP6")
        if (sp6.contains("ERROR", ignoreCase = true) || sp6.contains("?", ignoreCase = true)) {
            // Fallback to auto-detect if ATSP6 is rejected by an older non-CAN vehicle
            transport.sendRaw("ATSP0")
        }
    }

    /**
     * Points the adapter at [header], which is one of:
     * - `7E4`: 11-bit CAN ID (protocol 6) - the common case
     * - `6F1:07`: 11-bit CAN ID plus an extended address byte (BMW), sent as ATCEA
     * - `18DACBF1`: full 29-bit CAN ID (protocol 7), sent as priority (ATCP) + low 24 bits (ATSH)
     */
    suspend fun setHeader(header: String?) {
        if (header == null) {
            if (autoProtocol && ownHeaderActive) restoreBroadcast()
            return
        }
        if (header == currentHeader) return
        // Until every step below succeeds the adapter's state is unknown: never skip the next switch.
        currentHeader = null
        ownHeaderActive = true
        val key = header.uppercase()
        val id = key.substringBefore(':')
        val extendedAddress = key.substringAfter(':', "").ifEmpty { null }
        val is29Bit = id.length == 8

        if (is29Bit != protocol29Bit) {
            sendExpectingOk(if (is29Bit) "ATSP7" else "ATSP6", header)
            protocol29Bit = is29Bit
        }
        if (is29Bit) sendExpectingOk("ATCP ${id.take(2)}", header)
        sendExpectingOk("ATSH ${if (is29Bit) id.drop(2) else id}", header)

        if (extendedAddress != null) {
            sendExpectingOk("ATCEA $extendedAddress", header)
            extendedAddressActive = true
        } else if (extendedAddressActive) {
            runCatching { transport.sendRaw("ATCEA") }
            extendedAddressActive = false
        }

        val filter = receiveFilters[key]
        if (filter != null) {
            runCatching { transport.sendRaw("ATCRA $filter") }
            customCraActive = true
        } else if (customCraActive) {
            runCatching { transport.sendRaw("ATAR") }
            customCraActive = false
        }

        if (key in flowControlHeaders) {
            sendExpectingOk("ATFCSH $id", header)
            sendExpectingOk("ATFCSD ${extendedAddress.orEmpty()}300000", header)
            sendExpectingOk("ATFCSM1", header)
            customFlowControlActive = true
        } else if (customFlowControlActive) {
            runCatching { transport.sendRaw("ATFCSM0") }
            customFlowControlActive = false
        }
        currentHeader = header
    }

    /** Back to asking the whole car, after requests to single modules. */
    private suspend fun restoreBroadcast() {
        broadcastHeader?.let { setHeader(it) }
        ownHeaderActive = false
    }

    private suspend fun openSessionIfNeeded(header: String?) {
        val key = header?.uppercase() ?: return
        val session = diagnosticSessions[key] ?: return
        val now = nowMs()
        val openedAt = sessionOpenedAtMs[key]
        if (openedAt != null && now - openedAt < SESSION_REFRESH_MS) return
        // A refused session shows up as a negative response to the PID request itself.
        runCatching { transport.sendRaw("10$session") }
        sessionOpenedAtMs[key] = now
    }

    /** A rejected addressing command would send requests to the wrong module, so it fails the request. */
    private suspend fun sendExpectingOk(command: String, header: String) {
        val response = transport.sendRaw(command)
        if (!response.contains("OK", ignoreCase = true)) {
            throw ObdTransportException("Failed to set header to $header ($command): $response")
        }
    }

    /**
     * Executes a raw OBD / UDS diagnostic command (e.g. "190209", "03", "14FFFFFF", "04")
     * against [header] and returns the parsed bytes without enforcing DID echo.
     */
    suspend fun executeDiagnosticCommand(command: String, header: String?): ByteArray {
        setHeader(header)
        val cmd = command.removePrefix("0x").removePrefix("0X").uppercase()
        val raw = transport.sendRaw(cmd)
        if (raw.trim().equals("OK", ignoreCase = true)) {
            return byteArrayOf()
        }
        return ObdResponseParser.parseBytes(raw, expectedCommand = null)
    }

    /**
     * Sends [modeAndPid] (e.g. "220102" or "0x220102") against the ECU at [header] (e.g. "7E4"),
     * changing the adapter's target header first only if it differs from the last request's.
     *
     * Validates that the response starts with the expected positive response SID (requested SID + 0x40)
     * and the exact echoed PID/DID, preventing stragglers or misattributed frames from corrupting
     * formula evaluations. Strips the framing bytes and returns data payload only.
     */
    suspend fun requestPid(modeAndPid: String, header: String?): ByteArray {
        setHeader(header)
        openSessionIfNeeded(header)
        val command = modeAndPid.removePrefix("0x").removePrefix("0X").uppercase()
        val raw = transport.sendRaw(command)
        val bytes = ObdResponseParser.parseBytes(raw, expectedCommand = command)

        val prefixLen = command.length / 2
        if (bytes.size < prefixLen) {
            throw ObdTransportException("Response too short (${bytes.size} bytes) for command $command: $raw")
        }

        // Validate positive response SID: request service + 0x40 (e.g. 0x22 -> 0x62, 0x01 -> 0x41)
        val requestedService = command.substring(0, 2).toInt(16)
        val expectedSid = (requestedService + 0x40).toByte()
        if (bytes[0] != expectedSid) {
            throw ObdTransportException(
                "Mismatched SID for command $command: expected 0x${(expectedSid.toInt() and 0xFF).toString(16).uppercase()}, " +
                    "got 0x${(bytes[0].toInt() and 0xFF).toString(16).uppercase()}",
            )
        }

        // Validate echoed PID/DID bytes
        for (i in 1 until prefixLen) {
            val expectedByte = command.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            if (bytes[i] != expectedByte) {
                throw ObdTransportException(
                    "Mismatched DID echo at byte $i for command $command: expected 0x${(expectedByte.toInt() and 0xFF).toString(16).uppercase()}, " +
                        "got 0x${(bytes[i].toInt() and 0xFF).toString(16).uppercase()}",
                )
            }
        }

        return bytes.drop(prefixLen).toByteArray()
    }

    private companion object {
        /** Well inside the usual 5 s UDS S3 session timeout. */
        const val SESSION_REFRESH_MS = 2_000L
        const val PROTOCOL_SEARCH_TIMEOUT_MS = 20_000L
    }
}
