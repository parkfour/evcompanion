package com.evcompanion.core.poi

import com.evcompanion.core.vehicle.VehicleProfile.FuelType

/** A fuel station from OpenStreetMap. [fuels]: what it's tagged as selling; empty = not tagged. */
data class GasStation(
    val id: String,
    val name: String,
    val address: String,
    val latitude: Double,
    val longitude: Double,
    val fuels: Set<Fuel> = emptySet(),
    val notSold: Set<Fuel> = emptySet(),
    val distanceMiles: Double? = null,
) {
    enum class Fuel(val label: String) { GASOLINE("Gas"), DIESEL("Diesel"), OTHER("Other") }

    /** Most stations carry no fuel tags at all, so only one known not to sell [fuelType] is ruled out. */
    fun mayServe(fuelType: FuelType): Boolean {
        val wanted = fuelType.fuel
        return wanted in fuels || (wanted !in notSold && fuels != setOf(Fuel.OTHER))
    }

    fun surelyServes(fuelType: FuelType): Boolean = fuelType.fuel in fuels

    private val FuelType.fuel: Fuel get() = if (this == FuelType.DIESEL) Fuel.DIESEL else Fuel.GASOLINE
}
