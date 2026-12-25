package com.evcompanion.core.preset

import com.evcompanion.core.dashboard.DashboardConfig
import com.evcompanion.core.dashboard.TileConditions

enum class TileCompatibilityStatus {
    FULLY_SUPPORTED,
    PARTIALLY_SUPPORTED,
    UNSUPPORTED,
}

data class TileCompatibility(
    val tileId: String,
    val tileLabel: String,
    val pageTitle: String,
    val status: TileCompatibilityStatus,
    val supportedFields: List<String>,
    val missingFields: List<String>,
    val notes: String? = null,
)

data class PresetCompatibilityReport(
    val presetId: String,
    val presetDisplayName: String,
    val totalTiles: Int,
    val fullySupportedTiles: Int,
    val partiallySupportedTiles: Int,
    val unsupportedTiles: Int,
    val tiles: List<TileCompatibility>,
    val extraSensors: List<String>,
) {
    val isFullyCompatible: Boolean get() = unsupportedTiles == 0 && partiallySupportedTiles == 0
    val compatibilityPercentage: Int get() = if (totalTiles == 0) 100 else (fullySupportedTiles * 100) / totalTiles

    val summaryText: String
        get() = when {
            isFullyCompatible -> "100% compatible ($totalTiles / $totalTiles tiles supported)"
            fullySupportedTiles == 0 -> "Incompatible with this dashboard ($unsupportedTiles tiles unsupported)"
            else -> "$fullySupportedTiles / $totalTiles tiles supported ($compatibilityPercentage%) · $partiallySupportedTiles partial · $unsupportedTiles unavailable"
        }
}

object PresetCompatibilityAnalyzer {

    /**
     * Compares [preset] against [dashboardConfig] to determine tile-by-tile compatibility,
     * highlighting missing signals as well as bonus/extra sensors present in the preset.
     */
    fun analyze(preset: Preset, dashboardConfig: DashboardConfig): PresetCompatibilityReport {
        val customRowNames = dashboardConfig.customPids.map { it.name }
        val presetRowNames = preset.rows.map { it.name } + customRowNames
        val tileReports = mutableListOf<TileCompatibility>()
        val referencedNames = mutableSetOf<String>()

        fun isAppVirtualSignal(name: String): Boolean {
            val upper = name.uppercase()
            return upper.startsWith("004_CALC") ||
                upper.contains("TRIP EFFICIENCY") ||
                upper.contains("INSTANT EFFICIENCY") ||
                upper.contains("TRIP DISTANCE") ||
                upper.contains("TRIP ENERGY") ||
                upper.contains("FUEL ECONOMY") ||
                upper.contains("TRIP FUEL") ||
                upper.contains("ENGINE OFF") ||
                upper.contains("DTC CODE COUNT") ||
                upper.contains("DTC SCANNED CLEAN") ||
                // Streamed from EV Route Planner over IPC.
                com.evcompanion.core.route.RoutePlannerRepository.PID_NAMES.any { it.equals(name, ignoreCase = true) } ||
                // Bluetooth sensor values ("BM6 Voltage", "Ruuvi-2 Pressure"...) - not from the preset.
                com.evcompanion.core.sensors.SensorDrivers.all.any { upper.startsWith(it.label.uppercase()) }
        }

        fun isPidAvailable(candidateNames: List<String>): Boolean {
            return candidateNames.any { candidate ->
                isAppVirtualSignal(candidate) ||
                    presetRowNames.any { it.contains(candidate, ignoreCase = true) }
            }
        }

        dashboardConfig.pages.forEach { page ->
            page.tiles.forEach { tile ->
                val supported = mutableListOf<String>()
                val missing = mutableListOf<String>()

                tile.values.forEach { tileValue ->
                    tileValue.pidNames.forEach { referencedNames.add(it) }
                    tileValue.comparePidNames.forEach { referencedNames.add(it) }
                    tileValue.showIfPidName?.let { referencedNames.add(it) }

                    val fieldLabel = tileValue.sublabel ?: tileValue.pidNames.firstOrNull() ?: "Value"
                    if (isPidAvailable(tileValue.pidNames)) {
                        supported.add(fieldLabel)
                    } else {
                        missing.add(fieldLabel)
                    }
                }

                tile.extraNeedles.forEach { referencedNames.add(it) }

                // Not shown on a car that isn't a hybrid, so nothing is missing there.
                if (tile.showWhen == TileConditions.HYBRID && missing.isNotEmpty()) return@forEach

                val status = when {
                    tile.values.isEmpty() -> TileCompatibilityStatus.FULLY_SUPPORTED
                    missing.isEmpty() -> TileCompatibilityStatus.FULLY_SUPPORTED
                    supported.isNotEmpty() -> TileCompatibilityStatus.PARTIALLY_SUPPORTED
                    else -> TileCompatibilityStatus.UNSUPPORTED
                }

                val notes = when (status) {
                    TileCompatibilityStatus.FULLY_SUPPORTED -> null
                    TileCompatibilityStatus.PARTIALLY_SUPPORTED -> "Missing: ${missing.joinToString(", ")}"
                    TileCompatibilityStatus.UNSUPPORTED -> "Missing: ${missing.joinToString(", ")}"
                }

                tileReports.add(
                    TileCompatibility(
                        tileId = tile.id,
                        tileLabel = tile.label,
                        pageTitle = page.title,
                        status = status,
                        supportedFields = supported,
                        missingFields = missing,
                        notes = notes,
                    )
                )
            }
        }

        // Collect extra sensors in preset not referenced in dashboard
        val extraSensors = preset.rows
            .filter { it.category != PidCategory.CELL_VOLTAGES }
            .filterNot { row ->
                val rowName = row.name
                rowName.startsWith("Cell Voltage", ignoreCase = true) ||
                    referencedNames.any { ref ->
                        rowName.contains(ref, ignoreCase = true) || ref.contains(rowName, ignoreCase = true)
                    }
            }
            .map { it.name.removePrefix("000_").removePrefix("001_").removePrefix("002_").removePrefix("004_CALC ") }
            .distinct()
            .sorted()

        val fullCount = tileReports.count { it.status == TileCompatibilityStatus.FULLY_SUPPORTED }
        val partialCount = tileReports.count { it.status == TileCompatibilityStatus.PARTIALLY_SUPPORTED }
        val unsuppCount = tileReports.count { it.status == TileCompatibilityStatus.UNSUPPORTED }

        return PresetCompatibilityReport(
            presetId = preset.id,
            presetDisplayName = preset.displayName,
            totalTiles = tileReports.size,
            fullySupportedTiles = fullCount,
            partiallySupportedTiles = partialCount,
            unsupportedTiles = unsuppCount,
            tiles = tileReports,
            extraSensors = extraSensors,
        )
    }
}
