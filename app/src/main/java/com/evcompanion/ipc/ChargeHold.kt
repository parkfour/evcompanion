package com.evcompanion.ipc

/**
 * Last good charge readings for one car, so a subscriber (the route planner) keeps seeing them
 * while the adapter is away - end of drive, the reconnect window at the next start - instead of
 * NaN or whatever the first post-reconnect reading is. Only readings from a fresh packet
 * ([EvTelemetryPacket.obdConnected]) are remembered; while not fresh, held values always win.
 *
 * After a reconnect, obdConnected is reported false until every held field has been read live
 * again (or [LIVE_WAIT_MS] passes, in case one never comes back), so "connected" always means
 * the whole charge dataset is live, not partly held.
 */
internal data class ChargeHold(
    val presetId: String = "",
    val values: Map<String, Double> = emptyMap(),
    private val liveKeys: Set<String> = emptySet(),
    private val freshSinceMs: Long? = null,
) {

    /** The packet with held values filled in, and the hold updated from it. */
    fun apply(packet: EvTelemetryPacket): Pair<EvTelemetryPacket, ChargeHold> {
        val sameCar = packet.vehicleProfileId == presetId
        val held = if (sameCar) values else emptyMap() // other car: start over
        val live = FIELDS.mapValues { (_, f) -> f.get(packet) }.filter { (k, v) -> v.isFinite() && plausible(k, v) }
        if (!packet.obdConnected) {
            val out = (live + held).entries.fold(packet) { p, (k, v) -> FIELDS.getValue(k).set(p, v) }
            return out to ChargeHold(packet.vehicleProfileId, held)
        }
        val since = freshSinceMs?.takeIf { sameCar } ?: packet.timestampMs
        val seen = (if (sameCar) liveKeys else emptySet()) + live.keys
        val complete = seen.containsAll(held.keys) || packet.timestampMs - since >= LIVE_WAIT_MS
        val out = (held + live).entries.fold(packet.copy(obdConnected = complete)) { p, (k, v) -> FIELDS.getValue(k).set(p, v) }
        return out to ChargeHold(packet.vehicleProfileId, held + live, seen, since)
    }

    private class Field(val get: (EvTelemetryPacket) -> Double, val set: (EvTelemetryPacket, Double) -> EvTelemetryPacket)

    companion object {
        /** Longest obdConnected waits for the full dataset; held fields are medium-tier (2 s) polled. */
        const val LIVE_WAIT_MS = 30_000L

        private val FIELDS = mapOf(
            "soc" to Field({ it.socPercent.toDouble() }, { p, v -> p.copy(socPercent = v.toFloat()) }),
            "remainingEnergy" to Field({ it.remainingEnergyKwh.toDouble() }, { p, v -> p.copy(remainingEnergyKwh = v.toFloat()) }),
            "soh" to Field({ it.stateOfHealthPercent.toDouble() }, { p, v -> p.copy(stateOfHealthPercent = v.toFloat()) }),
            "discharged" to Field({ it.cumulativeDischargedKwh }, { p, v -> p.copy(cumulativeDischargedKwh = v) }),
            "charged" to Field({ it.cumulativeRegenKwh }, { p, v -> p.copy(cumulativeRegenKwh = v) }),
            "odometer" to Field({ it.odometerKm }, { p, v -> p.copy(odometerKm = v) }),
        )

        // ponytail: range check only; a garbage reading inside the range still gets through.
        private fun plausible(key: String, v: Double) = when (key) {
            "soc" -> v > 0.0 && v <= 100.0
            "soh" -> v > 0.0 && v <= 120.0 // new packs can read a bit over 100
            else -> v > 0.0
        }
    }
}
