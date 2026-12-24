package com.evcompanion.core.poi

/** One row of the car's station list, charger or gas station alike. */
data class NearbyStop(
    val name: String,
    val address: String,
    val latitude: Double,
    val longitude: Double,
    val distanceMiles: Double?,
    /** Operator or address, and what else is worth knowing. */
    val details: List<String>,
    /** Short badge: charging power, or the fuel sold. */
    val pill: String,
    val pillColor: Int,
)
