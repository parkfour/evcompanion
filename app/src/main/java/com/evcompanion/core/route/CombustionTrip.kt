package com.evcompanion.core.route

import com.parkfour.evrouteplanner.ipc.RouteTripPacket

/** The trip without its battery, energy and charging figures, which mean nothing in a combustion car. */
internal fun RouteTripPacket.withoutBattery(): RouteTripPacket = copy(
    isCharging = false,
    expectedEfficiencyWhPerKm = Float.NaN,
    actualEfficiencyWhPerKm = Float.NaN,
    projectedArrivalSocPercent = Float.NaN,
    plannedArrivalSocPercent = Float.NaN,
    nextStopTargetSocPercent = Float.NaN,
    nextStopChargeDurationSeconds = 0L,
    nextStopStallsAvailable = -1,
    nextStopStallsTotal = -1,
    tripStatsNetKwh = Double.NaN,
    tripStatsEfficiencyWhPerKm = Double.NaN,
    tripStatsChargesCount = 0,
    tripStatsChargedKwh = 0.0,
    tripStatsChargingSeconds = 0L,
    rerouteProjectedArrivalSocPercent = Float.NaN,
    lastTripStartSocPercent = Float.NaN,
    lastTripArrivalSocPercent = Float.NaN,
    lastTripPlannedArrivalSocPercent = Float.NaN,
    lastTripChargesCount = 0,
    lastTripChargingSeconds = 0L,
)
