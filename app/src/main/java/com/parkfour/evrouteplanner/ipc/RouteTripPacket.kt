package com.parkfour.evrouteplanner.ipc

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/**
 * IPC contract streamed by RouteTripBroadcastService from EV Route Planner to EV Companion.
 * Never reorder or remove fields - only append.
 */
@Parcelize
data class RouteTripPacket(
    val timestampMs: Long = 0L,
    val packetVersion: Int = CURRENT_VERSION,
    val hasActiveTrip: Boolean = false,
    val isCharging: Boolean = false,
    val destinationName: String = "",
    val distanceToDestinationMeters: Double = Double.NaN,
    val durationToDestinationSeconds: Long = -1L,
    val etaDestinationEpochMs: Long = 0L,
    val expectedEfficiencyWhPerKm: Float = Float.NaN,
    val actualEfficiencyWhPerKm: Float = Float.NaN,
    val projectedArrivalSocPercent: Float = Float.NaN,
    val plannedArrivalSocPercent: Float = Float.NaN,
    val nextStopName: String = "",
    val distanceToNextStopMeters: Double = Double.NaN,
    val durationToNextStopSeconds: Long = -1L,
    val etaNextStopEpochMs: Long = 0L,
    val nextStopTargetSocPercent: Float = Float.NaN,
    val nextStopChargeDurationSeconds: Long = 0L,
    val nextStopStallsAvailable: Int = -1,
    val nextStopStallsTotal: Int = -1,
    val tripStatsTitle: String = "",
    val tripStatsDistanceKm: Double = Double.NaN,
    val tripStatsNetKwh: Double = Double.NaN,
    val tripStatsEfficiencyWhPerKm: Double = Double.NaN,
    val tripStatsChargesCount: Int = 0,
    val tripStatsChargedKwh: Double = 0.0,
    val tripStatsChargingSeconds: Long = 0L,
    val tripStatsDays: Int = 1,
    val hasRerouteProposal: Boolean = false,
    val rerouteAlertTitle: String = "",
    val rerouteProposedStopName: String = "",
    val rerouteProjectedArrivalSocPercent: Float = Float.NaN,
    val conditionsAhead: String = "",
    // v2: the last completed trip (0 = none). The route planner ends a trip on arrival, so a
    // packet with hasActiveTrip = false and a recent lastTripEndedEpochMs means "just arrived".
    val lastTripEndedEpochMs: Long = 0L,
    // Nullable only in EV Companion's copy (same wire format as the planner's String): reading a
    // v1 parcel runs past its end, where readString() returns null and a non-null String would
    // throw in the constructor, dropping every v1 packet.
    val lastTripDestinationName: String? = "",
    val lastTripDistanceMeters: Double = Double.NaN,
    val lastTripDurationSeconds: Long = 0L,
    val lastTripStartSocPercent: Float = Float.NaN,
    val lastTripArrivalSocPercent: Float = Float.NaN,
    val lastTripPlannedArrivalSocPercent: Float = Float.NaN,
    val lastTripChargesCount: Int = 0,
    val lastTripChargingSeconds: Long = 0L,
) : Parcelable {
    companion object {
        const val CURRENT_VERSION = 2

        /**
         * Activity action (planner 0.5.0+, no extras): opens EV Route Planner on the Trip HUD
         * during a trip, or on the planner when there's no trip (or it has arrived).
         */
        const val ACTION_OPEN_TRIP = "com.parkfour.evrouteplanner.action.OPEN_TRIP"
    }
}
