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
) : Parcelable {
    companion object {
        const val CURRENT_VERSION = 1
    }
}
