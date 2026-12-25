package com.evcompanion.core.vehicle

import com.evcompanion.core.poi.EvCharger

/**
 * The vehicle-specific intricacies beyond the PID formulas (those live in the preset CSV) and the
 * layout (dashboard JSON): which PID plays which role, sign conventions, per-ECU polling limits
 * and adapter quirks, and charging-detection thresholds. Loaded from `assets/vehicles/<presetId>.json`,
 * falling back to `vehicles/default.json` - see VehicleProfileRepository.
 *
 * Every field defaults to generic, standards-only behaviour, so a profile only has to state what
 * differs for its car.
 */
data class VehicleProfile(
    val name: String = "Generic",
    /** Decides which half of the app applies: charging, chargers and the planner, or fuel and gas stations. */
    val powertrain: Powertrain = Powertrain.EV,
    /** What an ICE car burns - picks the fuel-economy maths and which stations are listed. */
    val fuelType: FuelType = FuelType.GASOLINE,
    /** ICE: also has a drive battery that charges itself - adds the hybrid tiles. */
    val hybrid: Boolean = false,
    /** ICE: at or below this fuel level the car counts as low on fuel. */
    val lowFuelThresholdPct: Double = 15.0,
    val roles: Roles = Roles(),
    /** True when the BMS reports discharge (driving) current as positive, charge as negative. */
    val packCurrentPositiveIsDischarge: Boolean = true,
    val charging: ChargingDetection = ChargingDetection(),
    val ecus: List<Ecu> = emptyList(),
    val chargerLimits: ChargerLimits = ChargerLimits(),
) {
    enum class Powertrain { EV, ICE }

    enum class FuelType { GASOLINE, DIESEL }

    val isIce: Boolean get() = powertrain == Powertrain.ICE

    /**
     * What this car can actually draw from a charger, so the nearby-charger list shows real
     * speeds (a 250 kW Tesla Supercharger gives an IONIQ 5 about 96 kW) and hides sites it
     * can't use at all.
     */
    data class ChargerLimits(
        /** The car's peak DC charge rate; null = no cap. */
        val maxDcKw: Double? = null,
        /** The car's onboard AC charger rate; null = no cap. */
        val maxAcKw: Double? = null,
        val networks: List<NetworkRule> = emptyList(),
    ) {
        /** Drops excluded sites and caps each charger's power to what this car would get. */
        fun applyTo(chargers: List<EvCharger>): List<EvCharger> = chargers.mapNotNull { c ->
            val text = "${c.network.orEmpty()} ${c.name}"
            val rules = networks.filter { text.contains(it.match, ignoreCase = true) }
            if (rules.any { it.exclude }) return@mapNotNull null
            if (c.maxPowerKw <= 0) return@mapNotNull c // unknown stays unknown
            val carCap = if (c.maxPowerKw <= AC_MAX_KW) maxAcKw else maxDcKw
            val caps = listOfNotNull(carCap, rules.firstNotNullOfOrNull { it.maxKw })
            c.copy(maxPowerKw = (caps + c.maxPowerKw.toDouble()).min().toInt())
        }

        private companion object {
            /** At or below this a public charger is AC in practice (22 kW is the 3-phase AC top). */
            const val AC_MAX_KW = 22
        }
    }

    /** Matches a charger whose operator or name contains [match] (case-insensitive). */
    data class NetworkRule(val match: String, val maxKw: Double? = null, val exclude: Boolean = false)

    /**
     * PID-name candidates for each role, tried in order; each matches a preset row whose name
     * contains it (case-insensitive) - the same lookup convention the dashboard uses.
     */
    data class Roles(
        val speed: List<String> = listOf("Vehicle Speed"),
        val odometer: List<String> = listOf("Odometer"),
        val packPower: List<String> = listOf("Battery Power"),
        val packCurrent: List<String> = listOf("Battery Current"),
        val energyDischarged: List<String> = listOf("Cumulative Energy Discharged"),
        val energyCharged: List<String> = listOf("Cumulative Energy Charged"),
        val soc: List<String> = listOf("State of Charge Display", "State of Charge"),
        /** Coldest HV battery module temperature. */
        val packMinTemp: List<String> = listOf("Battery Min Temperature"),
        val ambientTemp: List<String> = listOf("Outdoor Temperature", "Ambient Air Temperature"),
        val cabinTemp: List<String> = listOf("Indoor Temperature"),
        val cabinHumidity: List<String> = listOf("Indoor Relative Humidity"),
        /** One entry per drive motor; empty means "no motor-speed PIDs" (charging detection off). */
        val motorSpeeds: List<String> = emptyList(),
        /** Hottest HV battery module temperature - what throttles fast charging. */
        val packMaxTemp: List<String> = listOf("Battery Max Temperature"),
        val packVoltage: List<String> = listOf("Battery DC Voltage"),
        val stateOfHealth: List<String> = listOf("State of Health"),
        /** BMS-reported energy left in the pack, kWh. */
        val remainingEnergy: List<String> = listOf("Battery Remaining Energy"),
        /** BMS limit on power into the pack right now (caps both charging and regen), kW. */
        val maxChargePower: List<String> = listOf("Available Charge Power"),
        /** 0/1 flags: AC (Type 1/2) and DC (CCS) charge plug connected. */
        val acChargePort: List<String> = listOf("Normal Charge Port"),
        val dcChargePort: List<String> = listOf("Rapid Charge Port"),
        val cabinHeaterPower: List<String> = listOf("PTC Cabin Heater Power"),
        /** What the BMS asks the charger for: amps, and amps x pack voltage in kW. */
        val requestedChargeCurrent: List<String> = listOf("Requested Charge Current"),
        val requestedChargePower: List<String> = listOf("Requested Charge Power"),
        // Combustion engines (powertrain "ice"); unused on EVs.
        val rpm: List<String> = listOf("Engine RPM"),
        val fuelLevel: List<String> = listOf("Fuel Level"),
        /** Mass air flow, g/s - the fuel-economy fallback when [fuelRate] isn't there. */
        val maf: List<String> = listOf("Mass Air Flow"),
        /** Measured fuel burn, L/h. */
        val fuelRate: List<String> = listOf("Engine Fuel Rate"),
        /** Commanded air-fuel equivalence ratio (lambda) - a diesel's MAF is meaningless without it. */
        val lambda: List<String> = listOf("Commanded Air-Fuel Ratio"),
        val coolantTemp: List<String> = listOf("Engine Coolant Temperature"),
        val oilTemp: List<String> = listOf("Engine Oil Temperature"),
        val transTemp: List<String> = listOf("Transmission Temperature", "Transmission Fluid Temperature"),
        val intakeTemp: List<String> = listOf("Intake Air Temperature"),
        val boostOrMap: List<String> = listOf("Boost Pressure", "Intake Manifold Pressure"),
        val barometricPressure: List<String> = listOf("Barometric Pressure"),
        val batteryVoltage: List<String> = listOf("Control Module Voltage"),
    )

    data class ChargingDetection(
        val minChargeCurrentAmps: Double = 1.5,
        val maxMotorRpm: Double = 50.0,
        val holdSeconds: Int = 30,
    )

    data class Ecu(
        val header: String,
        val name: String? = null,
        /** Minimum time between requests to this ECU; null = the engine's default. */
        val minIntervalMs: Long? = null,
        /** Per-PID overrides of [minIntervalMs], keyed by mode+PID without "0x" (e.g. "220105"). */
        val pidIntervalsMs: Map<String, Long> = emptyMap(),
        /** CAN ID to listen on (ELM327 ATCRA) when replies don't come from header+8. */
        val receiveFilter: String? = null,
        /** Send flow control to [header] itself (ELM327 ATFCSM1) - see Elm327Driver.flowControlHeaders. */
        val flowControl: Boolean = false,
        /** UDS session to open before asking this ECU (e.g. "03", extended) - see Elm327Driver.diagnosticSessions. */
        val diagnosticSession: String? = null,
    )

    private val ecusByHeader: Map<String, Ecu> = ecus.associateBy { it.header.uppercase() }

    fun ecu(header: String?): Ecu? = header?.let { ecusByHeader[it.trim().uppercase()] }

    /** Positive when energy flows into the pack, whatever this car's sign convention. */
    fun chargeCurrent(packCurrent: Double): Double =
        if (packCurrentPositiveIsDischarge) -packCurrent else packCurrent
}
