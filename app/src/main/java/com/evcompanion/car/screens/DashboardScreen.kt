package com.evcompanion.car.screens

import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.view.Surface
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Pane
import androidx.car.app.model.PaneTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.MapController
import androidx.car.app.navigation.model.MapWithContentTemplate
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.evcompanion.AppContainer
import com.evcompanion.R
import com.evcompanion.car.screens.dashboard.ChargingDetector
import com.evcompanion.car.screens.dashboard.GaugeDrawing
import com.evcompanion.car.screens.dashboard.GraphHistoryTracker
import com.evcompanion.car.screens.dashboard.LineChartDrawing
import com.evcompanion.car.screens.dashboard.MotorDriveTypeTracker
import com.evcompanion.core.route.RoutePlannerRepository
import com.evcompanion.core.route.withoutBattery
import com.evcompanion.core.dashboard.DashboardConfig
import com.evcompanion.core.dashboard.ColorRules
import com.evcompanion.core.debug.DebugFileLogger
import com.evcompanion.core.dashboard.DetailPanelDef
import com.evcompanion.core.dashboard.DetailPanelType
import com.evcompanion.core.dashboard.DetailViewDef
import com.evcompanion.core.dashboard.HeroType
import com.evcompanion.core.dashboard.TileDef
import com.evcompanion.core.dashboard.TileConditions
import com.evcompanion.core.dashboard.resolveTiles
import com.evcompanion.core.dashboard.findValue
import com.evcompanion.core.units.UnitPreferences
import com.evcompanion.core.units.Units
import com.evcompanion.core.units.Units.inUnits
import com.evcompanion.core.vehicle.VehicleProfile
import com.evcompanion.core.obd.ObdConnectionState
import com.evcompanion.core.obd.dtc.DtcScanState
import com.evcompanion.core.poi.EvCharger
import com.evcompanion.core.poi.GasStation
import com.evcompanion.core.poi.NearbyStop
import com.evcompanion.core.poi.EvChargerRepository
import com.evcompanion.core.polling.DecodedValue
import com.evcompanion.core.settings.MotorDriveType
import com.evcompanion.core.theme.DashboardTheme
import com.evcompanion.core.theme.DefaultDashboardTheme
import kotlin.math.abs
import kotlin.math.roundToInt
import java.util.Locale
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Promote the tile at [slot] (0-based index into the secondary grid, row-major) to the big slot.
 * The tile currently in the big slot swaps back into the grid slot that was tapped, so every tile
 * of the page stays visible. A tap outside the grid's slots is a no-op.
 */
fun promoteAt(order: MutableList<Int>, slot: Int) {
    val pos = slot + 1
    if (pos in 1 until order.size) {
        val promoted = order[pos]
        order[pos] = order[0]
        order[0] = promoted
    }
}

/**
 * Hand-drawn dashboard, rendered directly onto the Car App Library's map surface via
 * [MapWithContentTemplate] (Car API 7+), which the host grants to POI-category apps holding
 * MAP_TEMPLATES (see AndroidManifest.xml). That template requires a content panel, so the host
 * always shows a native list of nearby chargers (OpenStreetMap) beside the drawing; the host
 * reports the uncovered part via onVisibleAreaChanged and the dashboard lays itself out inside
 * it. Tapping a charger hands off to the driver's navigation app (Google Maps, Waze).
 *
 * Modeled on the real IONIQ 5 Companion iOS app's CarPlay screens: one big primary tile sitting
 * on the driver's side of the screen, plus a static 2-row grid of smaller tiles filling the rest -
 * no swiping needed, every tile of the page is always on screen at once, tap one to promote it and
 * the previous big tile swaps back into that slot. Tapping the *already-promoted* big tile again
 * pushes a combined detail screen if it defines one - see [TileDef.detail].
 * [com.evcompanion.core.settings.DashboardLayoutConfig] remembers which side the driver's seat is
 * on so the big tile sits under the driver's eye either way; the action-strip's swap icon flips it.
 *
 * The whole layout - pages, tiles, gauge ranges/colors, detail views - comes from
 * [com.evcompanion.core.dashboard.DashboardConfigRepository] instead of being hardcoded here; see
 * `assets/dashboards/default.json` for the bundled layout and
 * [com.evcompanion.core.dashboard.DashboardConfigParser] for the file format.
 *
 * Visual appearance is styled by [DashboardTheme] (e.g. Classic Dark vs. IONIQ 5 Companion
 * CarPlay style), configurable via the action strip, home screen, or phone UI.
 *
 * Taps ([SurfaceCallback.onClick]) report surface-pixel coordinates, and every rect here is laid
 * out in the same absolute surface space as it is drawn, so hit-testing aligns with what's on
 * screen by construction.
 */
class DashboardScreen(carContext: CarContext, private val container: AppContainer) : Screen(carContext) {

    /** Fixed layout: a big tile on the driver's side, a static 2-row grid filling the rest. */
    private class PageLayout(
        val bigRect: Rect,
        val gridLeft: Int,
        val gridTop: Int,
        val cardW: Int,
        val cardH: Int,
        val gapX: Int,
        val gapY: Int,
        val cols: Int,
    )

    private var surface: Surface? = null
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var visibleArea: Rect? = null
    private var isStarted = false

    private var config: DashboardConfig? = null
    private var activeTheme: DashboardTheme = DefaultDashboardTheme
    private var page = 0
    private var driverOnRight = false
    private var motorDriveType: MotorDriveType = MotorDriveType.UNKNOWN
    private var motorDriveTracker = MotorDriveTypeTracker()
    /** The car [motorDriveTracker] is about; null while switching cars. */
    private var motorDrivePresetId: String? = null
    private var chargingDetector = ChargingDetector()
    private var chargingDetectorProfile: VehicleProfile? = null
    private var motorFrontFadeProgress = 1f
    private var motorFadeJob: Job? = null
    private var subscribedNames: Set<String> = emptySet()
    private var subscribedMediumNames: Set<String> = emptySet()
    private var subscribedSlowNames: Set<String> = emptySet()
    private var latestValues: Map<String, DecodedValue> = emptyMap()
    @Volatile
    private var connectionState: ObdConnectionState = container.pollingEngine.connectionState.value
    private var autoScanDtcOnHero = false
    private var unitPrefs = UnitPreferences.IMPERIAL
    private var dtcScanState: DtcScanState = DtcScanState.Idle
    private var clearDtcArmedUntilMillis = 0L
    private var socFastChargeThresholdPercent = 30
    private var minFastChargePowerKw = 100
    private var nearbyChargers: List<EvCharger> = emptyList()
    private var gasStations: List<GasStation> = emptyList()
    private var gasLookupFailed = false
    private val stopHitBoxes = mutableListOf<Pair<Rect, NearbyStop>>()
    private var plannerPacket: com.parkfour.evrouteplanner.ipc.RouteTripPacket? = null
    private val isIceCar: Boolean get() = container.pollingEngine.vehicleProfile.value.isIce
    private val routeTripPacket: com.parkfour.evrouteplanner.ipc.RouteTripPacket?
        get() = plannerPacket?.let { if (isIceCar) it.withoutBattery() else it }

    // Smallest number size each multi-value tile has needed, per slot size - see drawTileContent.
    // ponytail: never grows back within a session; reset on config reload if that ever bites.
    private val gridTextSizes = mutableMapOf<String, Float>()

    // Per-page display order of catalog indices into that page's tiles: index 0 is the promoted
    // big value, the rest fill the secondary grid row-major. Keyed by page index (not a fixed enum
    // any more, since pages/tiles now come from config) and reset whenever the config reloads.
    private val orderByPage = mutableMapOf<Int, MutableList<Int>>()

    // Every GRAPH-hero tile across every page - recorded regardless of which page is showing (so
    // promoting one isn't an empty graph). Recomputed only when the config reloads (see the
    // activeConfig collector below), not on every values tick.
    private var graphTiles: List<TileDef> = emptyList()
    private val graphHistory = GraphHistoryTracker()

    // Detail-view mode: tapping an already-promoted hero tile a second time used to push a
    // separate TileDetailScreen - but this host (confirmed on both headlessunit and a real head
    // unit over aawireless2+) never hands a pushed Screen a lockable surface: lockCanvas() threw
    // on every single poll tick for the screen's entire life, with no recovery no matter how long
    // it was left running. Rendering the detail view as a mode switch on this screen's own
    // surface - which has always worked - sidesteps the host limitation entirely instead of
    // working around it.
    private var activeDetail: DetailViewDef? = null
    private val detailGraphHistory = GraphHistoryTracker()
    private var detailSubscribedNames: Set<String> = emptySet()

    private var titleVisibilityProgress = 1.0f
    private var titleHideJob: Job? = null
    private var titleAnimJob: Job? = null

    private fun showTitle(autoHideDelayMillis: Long = 4000L) {
        titleHideJob?.cancel()
        titleAnimJob?.cancel()

        if (titleVisibilityProgress < 1.0f) {
            titleAnimJob = lifecycleScope.launch {
                val startProgress = titleVisibilityProgress
                val animDuration = 180L
                val startTime = System.currentTimeMillis()
                while (true) {
                    val elapsed = System.currentTimeMillis() - startTime
                    val frac = (elapsed.toFloat() / animDuration).coerceIn(0f, 1f)
                    val eased = frac * frac * (3f - 2f * frac)
                    titleVisibilityProgress = startProgress + (1.0f - startProgress) * eased
                    redraw()
                    if (frac >= 1f) break
                    delay(16L)
                }
                titleVisibilityProgress = 1.0f
                redraw()
                scheduleTitleHide(autoHideDelayMillis)
            }
        } else {
            redraw()
            scheduleTitleHide(autoHideDelayMillis)
        }
    }

    private fun scheduleTitleHide(autoHideDelayMillis: Long) {
        titleHideJob?.cancel()
        titleHideJob = lifecycleScope.launch {
            delay(autoHideDelayMillis)
            val startProgress = titleVisibilityProgress
            val animDuration = 350L
            val startTime = System.currentTimeMillis()
            while (true) {
                val elapsed = System.currentTimeMillis() - startTime
                val frac = (elapsed.toFloat() / animDuration).coerceIn(0f, 1f)
                val eased = frac * frac * (3f - 2f * frac)
                titleVisibilityProgress = startProgress * (1.0f - eased)
                redraw()
                if (frac >= 1f) break
                delay(16L)
            }
            titleVisibilityProgress = 0.0f
            redraw()
        }
    }

    private val surfaceCallback = object : SurfaceCallback {
        override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
            // Every delivery is a new Surface object, often onto the same buffer queue (the host
            // delivers twice when onStart and onResume both register). A queue accepts one CPU
            // producer, and the old object stays connected until released - left to the garbage
            // collector, lockCanvas failed on the new one for minutes and the dashboard froze.
            val previous = surface
            surface = surfaceContainer.surface
            if (previous !== surface) previous?.release()
            surfaceWidth = surfaceContainer.width
            surfaceHeight = surfaceContainer.height
            surfaceDensity = surfaceContainer.dpi / 160f
            DebugFileLogger.i(TAG, "onSurfaceAvailable surfaceWidth=$surfaceWidth surfaceHeight=$surfaceHeight dpi=${surfaceContainer.dpi}")
            showTitle(4000L)
            redraw()
        }

        override fun onVisibleAreaChanged(visibleArea: Rect) {
            this@DashboardScreen.visibleArea = visibleArea
            DebugFileLogger.i(TAG, "onVisibleAreaChanged visibleArea=$visibleArea titleRowHeight=${titleRowHeight(visibleArea)}")
            redraw()
        }

        override fun onClick(x: Float, y: Float) {
            super.onClick(x, y)
            DebugFileLogger.i(TAG, "onClick x=$x y=$y")

            if (activeDetail != null) {
                DebugFileLogger.i(TAG, "onClick -> exit detail view")
                activeDetail = null
                updateDetailSubscriptions()
                invalidate()
                redraw()
                return
            }

            val area = currentArea() ?: return
            val cfg = config ?: return

            val titleH = currentTitleHeight(area)
            val isTitleVisible = titleH > titleRowHeight(area) * 0.2f

            // Left cell is ~70% width of the top row (buttons occupy the right 30%). The title row
            // collapses as it fades so the grid gets the space back; the hit box tracks its drawn
            // height so a tap on the grid mid-fade isn't caught here.
            val leftCellRight = area.left + area.width() * 0.70f
            val hitTop = area.top.toFloat()
            val hitBottom = area.top + titleH + 12f

            if (isTitleVisible && x in area.left.toFloat()..leftCellRight && y in hitTop..hitBottom) {
                DebugFileLogger.i(TAG, "onClick -> cyclePage (title hit zone)")
                cyclePage()
                return
            }

            // Any user tap inside the drawable area shows/resets the title timer
            if (area.contains(x.toInt(), y.toInt())) {
                showTitle(4000L)
            }

            val tiles = tilesForPage(cfg, page)
            if (tiles.isEmpty()) return
            val order = currentOrder(tiles)
            val secondaryCount = order.size - 1

            val contentArea = Rect(area.left, area.top + titleH.toInt(), area.right, area.bottom)
            val layout = pageLayout(contentArea, secondaryCount)
            DebugFileLogger.i(
                TAG,
                "onClick area=$area titleH=${titleH.toInt()} bigRect=${layout.bigRect} " +
                    "gridLeft=${layout.gridLeft} gridTop=${layout.gridTop} cardW=${layout.cardW} cardH=${layout.cardH} cols=${layout.cols}",
            )

            if (layout.bigRect.contains(x.toInt(), y.toInt())) {
                val heroTile = tiles[order[0]]
                if (heroTile.id == "diagnostics") {
                    handleDiagnosticsHeroClick()
                    return
                }
                if (heroTile.id == "route_planner" && routeTripPacket?.hasActiveTrip != true) {
                    openPlannerTrip()
                    return
                }
                if (isSocHeroTile(heroTile) || heroTile.id == GAS_STATIONS_TILE) {
                    if (handleStopListClick(x.toInt(), y.toInt())) {
                        return
                    }
                }
                val detailId = heroTile.detail
                if (detailId == null) {
                    DebugFileLogger.w(TAG, "onClick -> hero tap but tile ${heroTile.id} has no detail set")
                    return
                }
                val detail = cfg.detailViews[detailId]
                if (detail == null) {
                    DebugFileLogger.w(TAG, "onClick -> hero tap but detailViews has no entry for '$detailId'")
                    return
                }
                DebugFileLogger.i(TAG, "onClick -> show detail view for '$detailId'")
                activeDetail = detail
                updateDetailSubscriptions()
                invalidate()
                redraw()
                return
            }

            if (secondaryCount < 1 || x < layout.gridLeft || y < layout.gridTop) {
                DebugFileLogger.i(TAG, "onClick -> no-op (secondaryCount=$secondaryCount outsideGrid=${x < layout.gridLeft || y < layout.gridTop})")
                return
            }
            val col = ((x - layout.gridLeft) / (layout.cardW + layout.gapX)).toInt()
            val row = ((y - layout.gridTop) / (layout.cardH + layout.gapY)).toInt()
            if (col !in 0 until layout.cols || row !in 0..1) {
                DebugFileLogger.i(TAG, "onClick -> no-op (col=$col row=$row out of range)")
                return
            }
            val slot = row * layout.cols + col
            if (slot >= secondaryCount) {
                DebugFileLogger.i(TAG, "onClick -> no-op (slot=$slot >= secondaryCount=$secondaryCount)")
                return
            }
            val navHit = nearestStopNavHit
            if (tiles[order[slot + 1]].id in STOP_TILES && navHit != null && navHit.first.contains(x.toInt(), y.toInt())) {
                navigateTo(navHit.second)
                return
            }
            if (tiles[order[slot + 1]].id == "route_planner" && routeTripPacket?.hasActiveTrip != true) {
                openPlannerTrip()
                return
            }
            DebugFileLogger.i(TAG, "onClick -> promoteAt(slot=$slot)")
            promoteAt(order, slot)
            invalidate()
            val newlyPromoted = tiles[order[0]]
            if (newlyPromoted.id == "diagnostics" && autoScanDtcOnHero && dtcScanState is DtcScanState.Idle) {
                container.pollingEngine.startDtcScan()
            }
            redraw()
        }

        override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
            // Deliberately keeps `surface`: at startup the host can deliver a new surface before
            // destroying the old one, and each IPC delivery is a new Surface object, so a late
            // destroy can't be told apart from the current one - nulling here froze the dashboard
            // for good. redraw() skips an invalid surface, and the next onSurfaceAvailable replaces it.
            DebugFileLogger.i(TAG, "onSurfaceDestroyed stillValid=${surface?.isValid}")
        }
    }

    init {
        // Registered synchronously here too, not only in onStart below - onStart is dispatched
        // via the lifecycle event queue, but the host can deliver its very first
        // onSurfaceAvailable immediately on this screen's creation, before that dispatch runs.
        // A surface only reports "available" once, so missing it here would leave this screen
        // with no content ever drawn.
        isStarted = true
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(surfaceCallback)

        lifecycle.addObserver(object : DefaultLifecycleObserver {
            // AppManager's surface callback is shared across every Screen in this CarContext, not
            // per-screen - onStart/onStop (not onCreate/onDestroy) are what actually track this
            // screen's real visibility, since it's only ever stopped (covered by HomeScreen when
            // pushed via the menu action), never destroyed. HomeScreen itself never touches the
            // surface callback (it's a plain ListTemplate screen), so re-registering here on
            // return is just reclaiming whatever the host did with the shared slot in the
            // meantime - no symmetric partner screen needed.
            override fun onStart(owner: LifecycleOwner) {
                DebugFileLogger.i(TAG, "onStart - re-registering surfaceCallback")
                isStarted = true
                carContext.getCarService(AppManager::class.java).setSurfaceCallback(surfaceCallback)
                redraw()
            }

            override fun onResume(owner: LifecycleOwner) {
                // STARTED (visible, surfaces connected) isn't the same as RESUMED (actually
                // focused for input) - re-registering again here in case this host only hands
                // back click/input routing at resume, not at start, after a child screen pops.
                DebugFileLogger.i(TAG, "onResume - re-registering surfaceCallback")
                carContext.getCarService(AppManager::class.java).setSurfaceCallback(surfaceCallback)
            }

            override fun onPause(owner: LifecycleOwner) {
                DebugFileLogger.i(TAG, "onPause")
            }

            override fun onStop(owner: LifecycleOwner) {
                // Deliberately NOT nulling the surface callback here - whichever screen becomes
                // visible always re-registers its own callback in its own onStart, so nulling
                // here was never load-bearing. An earlier design that pushed a second
                // NavigationTemplate screen for the tile-detail view showed it was harmful:
                // nulling in onStop here raced that other screen's own registration and could wipe
                // it out before it ever got an onSurfaceAvailable.
                //
                // isStarted = false IS load-bearing, though: this screen's poll-tick collectors
                // (see init) run for its whole lifetime, not just while visible, so without this
                // gate redraw() would keep calling surface.lockCanvas() every tick even while
                // genuinely not visible.
                DebugFileLogger.i(TAG, "onStop")
                isStarted = false
            }

            override fun onDestroy(owner: LifecycleOwner) {
                // Frees the buffer queue for the next session's screen - see onSurfaceAvailable.
                surface?.release()
                surface = null
                container.pollingEngine.unsubscribeNames(subscribedNames)
                container.pollingEngine.unsubscribeMediumNames(subscribedMediumNames)
                container.pollingEngine.unsubscribeSlowNames(subscribedSlowNames)
                container.pollingEngine.unsubscribeNames(detailSubscribedNames)
                subscribedNames = emptySet()
                subscribedMediumNames = emptySet()
                subscribedSlowNames = emptySet()
                detailSubscribedNames = emptySet()
            }
        })

        lifecycleScope.launch {
            container.dashboardLayoutConfig.driverOnRight.collect {
                driverOnRight = it
                redraw()
            }
        }

        lifecycleScope.launch {
            container.dashboardLayoutConfig.activeTheme.collect { theme ->
                activeTheme = theme
                redraw()
            }
        }

        lifecycleScope.launch {
            container.dashboardLayoutConfig.autoScanDtcOnHero.collect {
                autoScanDtcOnHero = it
            }
        }

        lifecycleScope.launch {
            container.dashboardLayoutConfig.unitPreferences.collect {
                unitPrefs = it
                invalidate()
                redraw()
            }
        }

        lifecycleScope.launch {
            container.pollingEngine.connectionState.collect {
                connectionState = it
                redraw()
            }
        }

        lifecycleScope.launch {
            container.pollingEngine.dtcScanState.collect {
                dtcScanState = it
                redraw()
            }
        }

        lifecycleScope.launch {
            container.dashboardLayoutConfig.socFastChargeThresholdPercent.collect {
                socFastChargeThresholdPercent = it
                redraw()
            }
        }

        lifecycleScope.launch {
            container.dashboardLayoutConfig.minFastChargePowerKw.collect {
                minFastChargePowerKw = it
                redraw()
            }
        }


        lifecycleScope.launch {
            container.evChargerRepository.nearbyChargers.collect {
                nearbyChargers = it
                redraw()
            }
        }

        lifecycleScope.launch {
            combine(container.gasStationRepository.nearby, container.gasStationRepository.lookupFailed, ::Pair).collect { (stations, failed) ->
                gasStations = stations
                gasLookupFailed = failed
                redraw()
            }
        }

        lifecycleScope.launch {
            // Seeds the already-known AWD/RWD-only determination once per car, so a re-pushed screen
            // doesn't have to re-run the 30s detection from scratch - see MotorDriveTypeTracker.
            container.pollingEngine.activePresetState.map { it?.id }.distinctUntilChanged().filterNotNull().collectLatest { id ->
                motorDrivePresetId = null
                val persisted = container.dashboardLayoutConfig.motorDriveType(id).first()
                motorDriveType = persisted
                motorDriveTracker = MotorDriveTypeTracker(persisted)
                motorDrivePresetId = id
                motorFadeJob?.cancel()
                motorFrontFadeProgress = if (persisted == MotorDriveType.RWD_ONLY) 0f else 1f
                redraw()
            }
        }

        lifecycleScope.launch {
            // A reloaded config can have a different page/tile count than before - stale order
            // indices would be out of range, so start fresh rather than trying to carry them over.
            container.dashboardConfigRepository.activeConfig.collect { newConfig ->
                config = newConfig
                orderByPage.clear()
                page = 0
                graphTiles = newConfig?.pages.orEmpty().flatMap { it.tiles }.filter { it.hero.type == HeroType.GRAPH }
                graphHistory.clear()
                updateSubscriptionsForPage()
                showTitle(4000L)
                redraw()
            }
        }

        lifecycleScope.launch {
            // Re-derives which PIDs to poll whenever the active preset (re)loads, since tile
            // values are looked up by name against it - see neededPidNames().
            // An imported profile can turn the hybrid tiles on without the preset changing.
            combine(container.pollingEngine.activePresetState, container.pollingEngine.vehicleProfile.map { it.hybrid }.distinctUntilChanged(), ::Pair)
                .collect { updateSubscriptionsForPage() }
        }

        lifecycleScope.launch {
            container.pollingEngine.values.collect { values ->
                latestValues = values
                invalidateHeroPanelThrottled()
                recordGraphHistory(values)
                recordDetailGraphHistory(values)
                updateMotorDriveType(values)
                checkAutoSwitchToCharging(values)
                redraw()
            }
        }

        lifecycleScope.launch {
            container.routePlannerRepository.tripPacket.collect { packet ->
                val linkChanged = (packet == null) != (plannerPacket == null)
                plannerPacket = packet
                // Planner link came or went: route tiles swap in/out, so the polled PIDs change too.
                if (linkChanged) updateSubscriptionsForPage()
                invalidateHeroPanelThrottled()
                redraw()
            }
        }
    }

    private fun updateMotorDriveType(values: Map<String, DecodedValue>) {
        val presetId = motorDrivePresetId ?: return
        val motorTile = config?.pages.orEmpty().flatMap { it.tiles }.firstOrNull { it.id == "motor_rpm" } ?: return
        val frontValue = motorTile.values.getOrNull(0)?.resolve(values)?.value
        val previous = motorDriveTracker.driveType
        val updated = motorDriveTracker.update(frontValue, System.currentTimeMillis())
        if (updated == previous) return

        motorDriveType = updated
        lifecycleScope.launch { container.dashboardLayoutConfig.setMotorDriveType(presetId, updated) }
        animateMotorFrontFade(target = if (updated == MotorDriveType.RWD_ONLY) 0f else 1f)
    }

    private fun animateMotorFrontFade(target: Float) {
        motorFadeJob?.cancel()
        motorFadeJob = lifecycleScope.launch {
            val start = motorFrontFadeProgress
            val animDuration = 800L
            val startTime = System.currentTimeMillis()
            while (true) {
                val elapsed = System.currentTimeMillis() - startTime
                val frac = (elapsed.toFloat() / animDuration).coerceIn(0f, 1f)
                val eased = frac * frac * (3f - 2f * frac)
                motorFrontFadeProgress = start + (target - start) * eased
                redraw()
                if (frac >= 1f) break
                delay(16L)
            }
            motorFrontFadeProgress = target
            redraw()
        }
    }

    override fun onGetTemplate(): Template {
        activeDetail?.let {
            return mapTemplate(

                    ActionStrip.Builder()
                        .addAction(
                            Action.Builder()
                                .setIcon(CarIcon.BACK)
                                .setOnClickListener {
                                    activeDetail = null
                                    updateDetailSubscriptions()
                                    invalidate()
                                    redraw()
                                }
                                .build()
                        )
                        .build()
            )
        }

        val cycleAction = Action.Builder()
            .setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ic_dashboard_switch)).build())
            .setOnClickListener { cyclePage() }
            .build()
        val menuAction = Action.Builder()
            .setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ic_menu)).build())
            .setOnClickListener { screenManager.push(HomeScreen(carContext, container)) }
            .build()

        return mapTemplate(
            ActionStrip.Builder()
                .addAction(cycleAction)
                .addAction(menuAction)
                .build()
        )
    }

    private fun mapTemplate(actionStrip: ActionStrip): Template =
        MapWithContentTemplate.Builder()
            .setContentTemplate(heroPaneTemplate())
            .setActionStrip(actionStrip)
            // Experiment: does a MapController make the host forward surface taps (onClick)?
            .setMapController(
                MapController.Builder()
                    .setMapActionStrip(ActionStrip.Builder().addAction(Action.PAN).build())
                    .setPanModeListener { DebugFileLogger.i(TAG, "panMode=$it") }
                    .build()
            )
            .build()

    private var lastHeroPanelMillis = 0L

    /** Re-sends the hero panel at most once per [HERO_PANEL_REFRESH_MS] - the host throttles template updates. */
    private fun invalidateHeroPanelThrottled() {
        val now = System.currentTimeMillis()
        if (now - lastHeroPanelMillis >= HERO_PANEL_REFRESH_MS) {
            lastHeroPanelMillis = now
            invalidate()
        }
    }

    private fun currentHeroTile(): TileDef? {
        val cfg = config ?: return null
        val tiles = tilesForPage(cfg, page)
        if (tiles.isEmpty()) return null
        return tiles[currentOrder(tiles)[0]]
    }

    /**
     * POI's MapWithContentTemplate always shows a host-owned content card on the driver's side.
     * The host drops a Pane's image there, so the card carries only the hero's label/value and
     * its actions; the hero itself is drawn on the surface underneath the card (see [heroRect]).
     */
    private fun heroPaneTemplate(): PaneTemplate {
        val tile = currentHeroTile()
        val pane = Pane.Builder()
        if (tile == null) return PaneTemplate.Builder(pane.setLoading(true).build()).build()
        val value = tile.values.firstOrNull()?.resolve(latestValues)
        val detail = activeDetail
        val titleText = when {
            detail != null -> detail.label
            tile.id == "route_planner" -> {
                val packet = routeTripPacket
                if (packet?.hasActiveTrip == true) packet.destinationName.ifEmpty { tile.label }
                else if (RoutePlannerRepository.hasRecentCompletedTrip(packet, System.currentTimeMillis())) "Arrived"
                else packet?.tripStatsTitle?.takeIf { it.isNotBlank() } ?: tile.label
            }
            else -> tile.label
        }
        val subtext = when {
            detail != null -> formatGaugeValue(value, true, decimals(value))
            tile.id == "route_planner" -> {
                val packet = routeTripPacket
                if (packet?.hasActiveTrip == true) {
                    val (d, u) = Units.convert(packet.distanceToDestinationMeters / 1000.0, "km", unitPrefs)
                    val distStr = "${d.toInt()} $u"
                    if (!packet.projectedArrivalSocPercent.isNaN()) {
                        "$distStr · arrive ~${packet.projectedArrivalSocPercent.toInt()}%"
                    } else distStr
                } else if (packet != null && RoutePlannerRepository.hasRecentCompletedTrip(packet, System.currentTimeMillis())) {
                    arrivedSummary(packet)
                } else if (packet != null && !packet.tripStatsDistanceKm.isNaN() && packet.tripStatsDistanceKm > 0) {
                    val (d, u) = Units.convert(packet.tripStatsDistanceKm, "km", unitPrefs)
                    "${String.format(Locale.US, "%.1f", d)} $u${kwhText(packet.tripStatsNetKwh)}"
                } else formatGaugeValue(value, true, decimals(value))
            }
            else -> formatGaugeValue(value, true, decimals(value))
        }
        pane.addRow(Row.Builder().setTitle(titleText).addText(subtext).build())
        // In a detail view the card is just a caption - no buttons keeps it short (row-only height),
        // so the detail panels get the full width below it (see detailRect). Back is in the strip.
        val actions = if (detail != null) emptyList() else heroActions(tile).take(2)
        actions.forEach { pane.addAction(it) }
        heroCardHasActions = actions.isNotEmpty()
        return PaneTemplate.Builder(pane.build()).build()
    }

    private var heroCardHasActions = false
    private var surfaceDensity = 1f // the car display's, from SurfaceContainer.dpi - not carContext's (the phone's)

    /**
     * Surface rect for the hero: the left column (which the host excludes from visibleArea for its
     * content card) below that card, down to the visible bottom.
     * ponytail: the card's height isn't reported by the host - these dp heights were measured on
     * the DHU (row-only vs row+button). Re-measure on the real head unit; a wrong guess only
     * overlaps or wastes a strip, it can't hide the card.
     */
    private fun heroRect(): Rect? {
        val area = visibleArea ?: return null
        val density = surfaceDensity
        val margin = (12 * density).toInt()
        val cardBottom = ((if (heroCardHasActions) HERO_CARD_WITH_ACTIONS_DP else HERO_CARD_ROW_ONLY_DP) * density).toInt()
        val r = Rect(margin, cardBottom + margin, area.left - margin, area.bottom)
        DebugFileLogger.i(TAG, "heroRect=$r density=$density area=$area")
        return r.takeIf { it.width() > 80 * density && it.height() > 80 * density }
    }

    /** Detail view: the full surface width below the (row-only) host card - not just the visible column. */
    private fun detailRect(area: Rect): Rect =
        heroRect()?.let { Rect(it.left, it.top, area.right, it.bottom) } ?: area

    private fun heroActions(tile: TileDef): List<Action> {
        fun action(title: String, onClick: () -> Unit) =
            Action.Builder().setTitle(title).setOnClickListener { onClick() }.build()
        val actions = mutableListOf<Action>()
        when {
            tile.id == "diagnostics" -> {
                if (connectionState is ObdConnectionState.Connected) {
                    val label = when (val st = dtcScanState) {
                        is DtcScanState.Completed -> if (st.result.codes.isEmpty()) "Re-scan"
                            else if (System.currentTimeMillis() < clearDtcArmedUntilMillis) "Confirm clear" else "Clear codes"
                        is DtcScanState.Error -> "Retry"
                        is DtcScanState.Scanning, is DtcScanState.Clearing -> null
                        is DtcScanState.Idle -> "Scan"
                    }
                    if (label != null) actions += action(label) { handleDiagnosticsHeroClick(); invalidate() }
                }
            }
            tile.id == "route_planner" && routeTripPacket?.hasActiveTrip == true ->
                actions += action("Next leg") { openPlannerTrip() }
            isSocHeroTile(tile) -> {
                val nearest = EvChargerRepository.filterChargers(
                    chargersForThisCar(), findValue(latestValues, SOC_PID_NAMES)?.value,
                    socFastChargeThresholdPercent, minFastChargePowerKw, limit = 1,
                ).chargers.firstOrNull()
                if (nearest != null) actions += action("Nearest charger") { navigateTo(nearest.toStop()) }
            }
            tile.id == GAS_STATIONS_TILE -> stationsForThisCar().firstOrNull()?.let { nearest ->
                actions += action("Nearest gas station") { navigateTo(nearest) }
            }
        }
        val detail = tile.detail?.let { config?.detailViews?.get(it) }
        if (detail != null) {
            actions += action("Full screen") {
                activeDetail = detail
                updateDetailSubscriptions()
                invalidate()
                redraw()
            }
        }
        return actions
    }

    private fun cyclePage() {
        val pageCount = config?.pages?.size ?: return
        if (pageCount == 0) return
        // The host-drawn hero card follows a page switch even when the surface doesn't - this line
        // in a shared debug log says which part of the surface path is stuck.
        val s = surface
        DebugFileLogger.i(TAG, "cyclePage isStarted=$isStarted surface=${s != null} valid=${s?.isValid} " +
            "lockFailuresInARow=$lockFailuresInARow framesPosted=$framesPosted")
        showPage((page + 1) % pageCount)
    }

    /**
     * Jumps to the charging page (the one holding the "charging_power" tile) once per charging
     * session - see [ChargingDetector]. Skipped while a full-screen detail view is open.
     */
    private fun checkAutoSwitchToCharging(values: Map<String, DecodedValue>) {
        // PID roles, sign convention and thresholds all come from the vehicle profile.
        val profile = container.pollingEngine.vehicleProfile.value
        if (profile.isIce) return
        if (profile !== chargingDetectorProfile) {
            chargingDetectorProfile = profile
            chargingDetector = ChargingDetector(
                minChargeCurrentAmps = profile.charging.minChargeCurrentAmps,
                stoppedRpm = profile.charging.maxMotorRpm,
                holdMillis = profile.charging.holdSeconds * 1000L,
            )
        }
        val chargeAmps = findValue(values, profile.roles.packCurrent)?.value?.let(profile::chargeCurrent)
        val rpms = profile.roles.motorSpeeds.map { findValue(values, listOf(it))?.value }
        if (!chargingDetector.update(chargeAmps, rpms, System.currentTimeMillis())) return
        val chargingPage = config?.pages?.indexOfFirst { p -> p.tiles.any { it.id == "charging_power" } } ?: -1
        if (chargingPage >= 0 && chargingPage != page && activeDetail == null) showPage(chargingPage)
    }

    private fun showPage(index: Int) {
        page = index
        orderByPage.clear()
        gridTextSizes.clear()
        updateSubscriptionsForPage()
        showTitle(4000L)
        checkAutoScanDiagnostics()
        invalidate()
        redraw()
    }

    private fun checkAutoScanDiagnostics() {
        val cfg = config ?: return
        val tiles = tilesForPage(cfg, page)
        if (tiles.isEmpty()) return
        val order = currentOrder(tiles)
        val heroTile = tiles[order[0]]
        if (heroTile.id == "diagnostics" && autoScanDtcOnHero && dtcScanState is DtcScanState.Idle) {
            container.pollingEngine.startDtcScan()
        }
    }

    /**
     * Subscribes the current page's tiles on the fast tier - see [neededPidNames] - the next page
     * in the cycle order on the medium tier, and every other page combined on the slow tier. Not
     * just a fixed three pages any more (a loaded config can define any number) - graduated rates
     * instead of blasting every PID on the fast tier keep the active page snappy while still
     * avoiding a "--" moment when the driver switches to the next page, without crowding out the
     * vehicle's own CAN bus traffic the way querying everything at once would.
     */
    private fun updateSubscriptionsForPage() {
        val cfg = config
        val pageCount = cfg?.pages?.size ?: 0
        val needed = if (cfg != null) neededPidNames(cfg, page) else emptySet()
        val toRemove = subscribedNames - needed
        val toAdd = needed - subscribedNames
        if (toRemove.isNotEmpty()) container.pollingEngine.unsubscribeNames(toRemove)
        if (toAdd.isNotEmpty()) container.pollingEngine.subscribeNames(toAdd)
        subscribedNames = needed

        if (cfg == null || pageCount < 2) {
            if (subscribedMediumNames.isNotEmpty()) container.pollingEngine.unsubscribeMediumNames(subscribedMediumNames)
            if (subscribedSlowNames.isNotEmpty()) container.pollingEngine.unsubscribeSlowNames(subscribedSlowNames)
            subscribedMediumNames = emptySet()
            subscribedSlowNames = emptySet()
            return
        }

        val nextPage = (page + 1) % pageCount
        val neededMedium = neededPidNames(cfg, nextPage) - needed
        val toRemoveMedium = subscribedMediumNames - neededMedium
        val toAddMedium = neededMedium - subscribedMediumNames
        if (toRemoveMedium.isNotEmpty()) container.pollingEngine.unsubscribeMediumNames(toRemoveMedium)
        if (toAddMedium.isNotEmpty()) container.pollingEngine.subscribeMediumNames(toAddMedium)
        subscribedMediumNames = neededMedium

        val otherPages = (0 until pageCount).filter { it != page && it != nextPage }
        val neededSlow = otherPages.flatMap { neededPidNames(cfg, it) }.toSet() - needed - neededMedium
        val toRemoveSlow = subscribedSlowNames - neededSlow
        val toAddSlow = neededSlow - subscribedSlowNames
        if (toRemoveSlow.isNotEmpty()) container.pollingEngine.unsubscribeSlowNames(toRemoveSlow)
        if (toAddSlow.isNotEmpty()) container.pollingEngine.subscribeSlowNames(toAddSlow)
        subscribedSlowNames = neededSlow
    }

    /**
     * Derived from the tile definitions themselves rather than hand-listed: every tile value names
     * the PIDs it reads, so the exact rows to poll fall out of looking those names up in the
     * active preset's rows. Adding or moving a tile can never leave its subscription out of sync
     * with what it actually displays.
     */
    private fun neededPidNames(cfg: DashboardConfig, pageIndex: Int): Set<String> {
        val preset = container.pollingEngine.activePresetState.value ?: return emptySet()
        val tiles = tilesForPage(cfg, pageIndex)
        val needles = tiles.flatMap { it.values }.flatMap { it.pidNames } + tiles.flatMap { it.extraNeedles }
        return preset.rows
            .filter { row -> needles.any { needle -> row.name.contains(needle, ignoreCase = true) } }
            .map { it.name }
            .toSet()
    }

    private fun tilesForPage(cfg: DashboardConfig, pageIndex: Int): List<TileDef> =
        resolveTiles(cfg.pages.getOrNull(pageIndex)?.tiles ?: emptyList(), activeTileConditions())

    private fun activeTileConditions(): Set<String> = setOfNotNull(
        TileConditions.ROUTE_PLANNER.takeIf { routeTripPacket != null },
        TileConditions.HYBRID.takeIf { container.pollingEngine.vehicleProfile.value.hybrid },
    )

    private fun currentOrder(tiles: List<TileDef>): MutableList<Int> =
        orderByPage.getOrPut(page) { tiles.indices.toMutableList() }

    // ---- Layout ----

    private fun currentArea(): Rect? =
        visibleArea ?: if (surfaceWidth > 0 && surfaceHeight > 0) Rect(0, 0, surfaceWidth, surfaceHeight) else null

    /**
     * Both the drawing and hit-testing derive their rects from this, so they agree. The big tile
     * sits on [driverOnRight]'s side; the rest of the width holds a static 2-row grid sized to fit
     * every one of [secondaryCount] tiles at once - no scrolling.
     */
    private fun pageLayout(area: Rect, secondaryCount: Int): PageLayout {
        // The hero sits under the host's content card, outside visibleArea (see heroRect); the
        // grid gets all of the visible area. driverOnRight is moot - the host places the card.
        val bigRect = heroRect() ?: Rect()
        val gridLeft = area.left
        val gridRight = area.right
        val gridWidth = (gridRight - gridLeft).coerceAtLeast(1)

        val cols = ((secondaryCount + 1) / 2).coerceAtLeast(1)
        val gapX = (gridWidth * 0.01f).toInt().coerceAtLeast(4)
        val gapY = (area.height() * 0.015f).toInt().coerceAtLeast(4)
        val cardW = ((gridWidth - (cols - 1) * gapX) / cols).coerceAtLeast(2)
        val cardH = ((area.height() - gapY) / 2).coerceAtLeast(2)
        return PageLayout(bigRect, gridLeft, area.top, cardW, cardH, gapX, gapY, cols)
    }

    private var lockFailuresInARow = 0
    private var framesPosted = 0L

    private fun redraw() {
        if (!isStarted) return
        val s = surface ?: return
        if (!s.isValid) { DebugFileLogger.w(TAG, "redraw: surface invalid"); return }
        val canvas = try {
            s.lockCanvas(null).also { lockFailuresInARow = 0 }
        } catch (e: Exception) {
            // Skip just this frame and keep the surface: the next redraw retries. Dropping the
            // surface here used to freeze the dashboard on its first frame for good.
            // Logged at 1, 10, 100... so a surface that never recovers still shows up in the log.
            val n = ++lockFailuresInARow
            if (n.toString().trimEnd('0') == "1") DebugFileLogger.w(TAG, "lockCanvas failed x$n: $e")
            null
        } ?: return
        try {
            canvas.drawColor(activeTheme.backgroundColor)
            val area = currentArea()
            val cfg = config
            val detail = activeDetail
            if (area != null && area.width() > 0 && area.height() > 0) {
                if (detail != null) {
                    drawDetailPanels(canvas, detailRect(area), detail)
                } else if (cfg != null) {
                    drawMasterDetail(canvas, area, cfg)
                }
            }
        } finally {
            // The surface can be torn down concurrently (e.g. the host tearing down for a config
            // change right as a poll-tick redraw was in flight, see onSurfaceDestroyed) between
            // lockCanvas and here - losing this one frame is harmless, crashing isn't.
            try {
                s.unlockCanvasAndPost(canvas)
                framesPosted++
            } catch (e: Exception) {
                // Ignored - surface already gone.
            }
        }
    }

    // Sized to visually match the host's own ActionStrip button row above it (its exact height
    // isn't exposed to the surface callback, so this is a best estimate from on-device screenshots
    // - confirm/adjust next time this ships, since AA only shows a NAVIGATION-category app
    // through a Play Store build, not a quick adb install). Capped to a fraction of the actual
    // available height so a host granting a smaller usable area than assumed here can never have
    // this crowd out most of the content area below it - a fixed pixel floor alone can't do that.
    private fun titleRowHeight(area: Rect): Float =
        (area.height() * 0.22f).coerceIn(90f, 140f).coerceAtMost(area.height() * 0.35f)

    /** Drawn title height: collapses with the fade, but stays open while the adapter status needs showing. */
    private fun currentTitleHeight(area: Rect): Float {
        val progress = if (connectionState is ObdConnectionState.Connected) titleVisibilityProgress else 1f
        return titleRowHeight(area) * progress
    }

    // ---- Rendering: 1 big value on the driver's side + a static 2-row grid of secondary tiles ----

    private fun drawMasterDetail(canvas: Canvas, area: Rect, cfg: DashboardConfig) {
        val tiles = tilesForPage(cfg, page)
        if (tiles.isEmpty()) return

        val titleH = currentTitleHeight(area)
        val contentArea = Rect(area.left, area.top + titleH.toInt(), area.right, area.bottom)

        val order = currentOrder(tiles)
        val layout = pageLayout(contentArea, order.size - 1)
        if (!layout.bigRect.isEmpty) drawPrimary(canvas, layout, tiles[order[0]])
        drawSecondaryGrid(canvas, layout, order.drop(1).map { tiles[it] })

        if (titleH > 0f) {
            val titleRect = Rect(area.left, area.top, area.right, (area.top + titleH).toInt())
            val pageDef = cfg.pages.getOrNull(page)
            val labelText = pageDef?.title?.takeIf { it.isNotBlank() } ?: pageDef?.label ?: ""
            drawDashboardTitle(canvas, titleRect, labelText, titleVisibilityProgress, cfg.pages.size)
        }
    }

    // ---- Detail view: ported from the former TileDetailScreen, now rendered in-place on this
    // screen's own surface instead of a pushed Screen - see activeDetail's doc for why. ----

    /**
     * Records every detail view's graphs on every tick, not just the open one, so opening "Full
     * screen" mid-charge shows the last few minutes instead of an empty chart. Keyed by the
     * view's label, since panel indices repeat across views.
     */
    private fun recordDetailGraphHistory(values: Map<String, DecodedValue>) {
        config?.detailViews?.values?.forEach { detail ->
            detail.panels.forEachIndexed { panelIndex, panel ->
                if (panel.type != DetailPanelType.GRAPH) return@forEachIndexed
                detailGraphHistory.record("${detail.label}:$panelIndex", panel.series, panel.windowSeconds, values)
            }
        }
    }

    private fun neededDetailPidNames(detail: DetailViewDef): Set<String> {
        val preset = container.pollingEngine.activePresetState.value ?: return emptySet()
        val needles = detail.panels.flatMap { it.pidNames } + detail.panels.flatMap { it.series }.flatMap { it.pidNames }
        return preset.rows
            .filter { row -> needles.any { needle -> row.name.contains(needle, ignoreCase = true) } }
            .map { it.name }
            .toSet()
    }

    private fun updateDetailSubscriptions() {
        val needed = activeDetail?.let { neededDetailPidNames(it) } ?: emptySet()
        if (needed == detailSubscribedNames) return
        container.pollingEngine.unsubscribeNames(detailSubscribedNames - needed)
        container.pollingEngine.subscribeNames(needed - detailSubscribedNames)
        detailSubscribedNames = needed
    }

    private fun drawDetailPanels(canvas: Canvas, area: Rect, detail: DetailViewDef) {
        val pad = (minOf(area.width(), area.height()) * 0.02f).toInt().coerceAtLeast(4)
        val inset = Rect(area.left + pad, area.top + pad, area.right - pad, area.bottom - pad)
        GaugeDrawing.gridCells(inset, detail.panels.size).forEachIndexed { i, cell ->
            val panel = detail.panels[i]
            val cardPad = (minOf(cell.rect.width(), cell.rect.height()) * 0.04f).toInt()
            val cardRect = Rect(cell.rect.left + cardPad, cell.rect.top + cardPad, cell.rect.right - cardPad, cell.rect.bottom - cardPad)
            GaugeDrawing.drawCard(canvas, cardRect, activeTheme.defaultCardColor, theme = activeTheme)
            drawDetailPanel(canvas, cardRect, panel, i)
        }
    }

    private fun drawDetailPanel(canvas: Canvas, rect: Rect, panel: DetailPanelDef, panelIndex: Int) {
        when (panel.type) {
            DetailPanelType.GRAPH -> drawDetailGraphPanel(canvas, rect, panel, panelIndex)
            DetailPanelType.DIAL -> drawDetailDialPanel(canvas, rect, panel)
            DetailPanelType.VALUE -> drawDetailValuePanel(canvas, rect, panel)
        }
    }

    private fun detailResolvedValue(panel: DetailPanelDef): DecodedValue? =
        findValue(latestValues, panel.pidNames)?.let { if (panel.negate) it.copy(value = -it.value) else it }

    private fun drawDetailDialPanel(canvas: Canvas, rect: Rect, panel: DetailPanelDef) {
        val value = detailResolvedValue(panel)
        val gauge = panel.gaugeRange
        val fraction = gauge?.let { r -> value?.value?.let { v -> ((v - r.start) / (r.endInclusive - r.start)).coerceIn(0.0, 1.0) } }
        val radius = minOf(rect.width(), rect.height()) * 0.4f
        GaugeDrawing.drawBigGauge(
            canvas, rect.exactCenterX(), rect.exactCenterY(), radius, fraction,
            valueText = value?.inUnits(unitPrefs)?.let { "${it.value.toInt()}${if (panel.showUnits) it.unit else ""}" } ?: "--",
            label = panel.label ?: "",
            ringColor = { frac -> panel.gaugeColorRules?.resolve(value?.value, latestValues) ?: activeTheme.resolveGaugeColor(frac) },
            theme = activeTheme,
        )
    }

    private fun drawDetailValuePanel(canvas: Canvas, rect: Rect, panel: DetailPanelDef) {
        val value = detailResolvedValue(panel)?.inUnits(unitPrefs)
        val unit = if (panel.showUnits) value?.unit ?: "" else ""
        val decimals = if (unit.isBlank() || unit == "%") 0 else 1
        val textSize = (rect.width() * 0.16f).coerceIn(16f, 48f).coerceAtMost(rect.height() * 0.3f)
        GaugeDrawing.drawReadout(
            canvas, rect.exactCenterX(), rect.exactCenterY().toFloat(), textSize,
            panel.label ?: "", GaugeDrawing.formatValue(value?.value, unit, decimals),
            maxWidth = rect.width() * 0.9f,
            theme = activeTheme,
        )
    }

    private fun drawDetailGraphPanel(canvas: Canvas, rect: Rect, panel: DetailPanelDef, panelIndex: Int) {
        val key = "${activeDetail?.label}:$panelIndex"
        val series = panel.series.mapIndexed { i, s ->
            LineChartDrawing.Series(
                label = s.label ?: s.pidNames.firstOrNull().orEmpty(),
                color = s.color ?: activeTheme.defaultGraphColor,
                unit = Units.convert(0.0, detailGraphHistory.unitFor(key, i).orEmpty(), unitPrefs).second,
                samples = detailGraphHistory.samplesFor(key, i).map { (t, v) ->
                    t to Units.convert(v, detailGraphHistory.unitFor(key, i).orEmpty(), unitPrefs).first
                },
            )
        }
        if (series.none { it.samples.size >= 2 }) {
            GaugeDrawing.drawReadout(
                canvas, rect.exactCenterX(), rect.exactCenterY().toFloat(), rect.width() * 0.08f,
                panel.label ?: "", "--", theme = activeTheme,
            )
            return
        }
        LineChartDrawing.draw(canvas, rect, panel.label ?: "", series, panel.windowSeconds, System.currentTimeMillis(), activeTheme)
    }

    private fun connectionStatusLabel(state: ObdConnectionState): Pair<String, Int>? = when (state) {
        ObdConnectionState.Connected -> null
        ObdConnectionState.Disconnected -> "Adapter not connected" to activeTheme.textSecondaryColor
        ObdConnectionState.Connecting -> "Connecting to adapter\u2026" to activeTheme.textSecondaryColor
        ObdConnectionState.Initializing -> "Initializing adapter\u2026" to activeTheme.textSecondaryColor
        is ObdConnectionState.Error -> "Adapter: ${state.message}" to Color.parseColor("#EF5350")
    }

    private fun drawDashboardTitle(
        canvas: Canvas,
        rect: Rect,
        label: String,
        visibilityProgress: Float,
        pageCount: Int,
    ) {
        val status = connectionStatusLabel(connectionState)
        if ((visibilityProgress <= 0f || label.isBlank()) && status == null) return

        val alphaFrac = visibilityProgress.coerceIn(0f, 1f)
        val textC = activeTheme.textPrimaryColor

        // Top row layout: left cell is ~70% width, right cell is ~30% width (ActionStrip buttons sit there).
        val leftCellW = rect.width() * 0.70f
        val padX = (rect.width() * 0.025f).coerceIn(16f, 28f)
        val labelLeft = rect.left + padX
        val cellRight = rect.left + leftCellW - padX
        val maxUsableW = (cellRight - labelLeft).coerceAtLeast(40f)

        // Reserve space for page indicator dots if multiple dashboards exist
        val dotRadius = (rect.height() * 0.055f).coerceIn(3.5f, 9.0f)
        val dotSpacing = dotRadius * 3.5f
        val totalDotsW = if (pageCount > 1) (pageCount - 1) * dotSpacing + dotRadius * 2 else 0f
        val dotsReserve = if (pageCount > 1) totalDotsW + padX else 0f
        val availableTextW = (maxUsableW - dotsReserve).coerceAtLeast(40f)

        var dotsEndX = labelLeft
        if (alphaFrac > 0f && label.isNotBlank()) {
            // Left-justified title typography scaled to fit cell height and width
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = activeTheme.valueTypeface ?: Typeface.DEFAULT_BOLD
                textAlign = Paint.Align.LEFT
            }

            var textSize = (rect.height() * 0.65f).coerceIn(28f, 96f)
            textPaint.textSize = textSize
            val measuredW = textPaint.measureText(label)
            if (measuredW > availableTextW && measuredW > 0f) {
                textSize = (textSize * (availableTextW / measuredW)).coerceAtLeast(14f)
                textPaint.textSize = textSize
            }

            textPaint.color = Color.argb(
                (255 * alphaFrac).toInt(),
                Color.red(textC),
                Color.green(textC),
                Color.blue(textC),
            )

            val centerY = rect.exactCenterY()
            val fontMetrics = textPaint.fontMetrics
            val textBaseline = centerY - (fontMetrics.descent + fontMetrics.ascent) / 2f
            canvas.drawText(label, labelLeft, textBaseline, textPaint)

            val finalLabelW = textPaint.measureText(label)
            dotsEndX = labelLeft + finalLabelW + padX

            // Page indicator dots placed right after the label if multiple dashboards exist
            if (pageCount > 1) {
                val dotStartX = dotsEndX
                val activeDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = Color.argb(
                        (240 * alphaFrac).toInt(),
                        Color.red(textC),
                        Color.green(textC),
                        Color.blue(textC),
                    )
                }
                val inactiveDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = Color.argb(
                        (70 * alphaFrac).toInt(),
                        Color.red(textC),
                        Color.green(textC),
                        Color.blue(textC),
                    )
                }

                for (p in 0 until pageCount) {
                    val dx = dotStartX + p * dotSpacing
                    val r = if (p == page) dotRadius * 1.15f else dotRadius
                    canvas.drawCircle(dx, centerY, r, if (p == page) activeDotPaint else inactiveDotPaint)
                }
                dotsEndX = dotStartX + totalDotsW + padX
            }
        }

        if (status != null) {
            val (statusText, statusColor) = status
            val statusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textAlign = Paint.Align.LEFT
                textSize = (rect.height() * 0.24f).coerceIn(14f * surfaceDensity, 24f * surfaceDensity)
                color = statusColor
            }
            val statusLeft = if (alphaFrac > 0f && label.isNotBlank()) dotsEndX else labelLeft
            val statusAvailW = (cellRight - statusLeft).coerceAtLeast(40f)
            val drawnStatus = ellipsize(statusPaint, statusText, statusAvailW)
            val fm = statusPaint.fontMetrics
            val statusBaseline = rect.exactCenterY() - (fm.descent + fm.ascent) / 2f
            canvas.drawText(drawnStatus, statusLeft, statusBaseline, statusPaint)
        } else if (alphaFrac > 0f) {
            val hintAvailW = cellRight - dotsEndX
            if (hintAvailW > 80f) {
                val secC = activeTheme.textSecondaryColor
                val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    textAlign = Paint.Align.LEFT
                    textSize = (rect.height() * 0.20f).coerceIn(12f * surfaceDensity, 18f * surfaceDensity)
                    color = Color.argb((180 * alphaFrac).toInt(), Color.red(secC), Color.green(secC), Color.blue(secC))
                }
                val hint = ellipsize(hintPaint, "Tap title: next page \u00B7 Tap tile: swap", hintAvailW)
                val fm = hintPaint.fontMetrics
                val hintBaseline = rect.exactCenterY() - (fm.descent + fm.ascent) / 2f
                canvas.drawText(hint, dotsEndX, hintBaseline, hintPaint)
            }
        }
    }

    private fun resolveCardColor(tile: TileDef): Int {
        val rules = tile.backgroundColorRules ?: return activeTheme.defaultCardColor
        if (tile.id == "tires" && !tile.values.all { it.resolve(latestValues) != null }) {
            return activeTheme.defaultCardColor
        }
        val matched = rules.rules.firstOrNull { it.matches(null, latestValues) }?.color
        if (matched != null) return matched
        return if (rules.defaultColor == 0xFF1C1C1C.toInt()) activeTheme.defaultCardColor else rules.defaultColor
    }

    private fun drawPrimary(canvas: Canvas, layout: PageLayout, tile: TileDef) {
        val pad = minOf(layout.bigRect.width(), layout.bigRect.height()) * 0.05f
        val inner = Rect(
            (layout.bigRect.left + pad).toInt(),
            (layout.bigRect.top + pad).toInt(),
            (layout.bigRect.right - pad).toInt(),
            (layout.bigRect.bottom - pad).toInt(),
        )
        val cardColor = resolveCardColor(tile)
        GaugeDrawing.drawCard(canvas, inner, cardColor, theme = activeTheme)
        when {
            tile.id == "diagnostics" -> drawDiagnosticsHero(canvas, inner, tile)
            tile.id == "route_planner" -> drawTileContent(canvas, inner, tile, big = true)
            isSocHeroTile(tile) -> drawSocChargersHero(canvas, inner, tile)
            tile.id == GAS_STATIONS_TILE -> drawGasStationsHero(canvas, inner)
            tile.id == "motor_rpm" && tile.values.size > 2 -> drawMotorsPedalHero(canvas, inner, tile)
            tile.hero.type == HeroType.GRAPH -> drawGraphHero(canvas, inner, tile)
            tile.hero.type == HeroType.DIAL && tile.values.size > 1 -> {
                // Motor RPM shows the front motor (index 0) by default - once this vehicle is
                // found to be RWD-only, the front reading is never meaningful, so show rear
                // (index 1) instead. See MotorDriveTypeTracker.
                val valueIndex = if (tile.id == "motor_rpm" && motorDriveType == MotorDriveType.RWD_ONLY) 1 else 0
                drawPrimaryValueDialHero(canvas, inner, tile, valueIndex)
            }
            else -> drawTileContent(canvas, inner, tile, big = true)
        }
    }

    private fun drawSecondaryGrid(canvas: Canvas, layout: PageLayout, tiles: List<TileDef>) {
        tiles.forEachIndexed { i, tile ->
            val row = i / layout.cols
            val col = i % layout.cols
            val left = layout.gridLeft + col * (layout.cardW + layout.gapX)
            val top = layout.gridTop + row * (layout.cardH + layout.gapY)
            val rect = Rect(left, top, left + layout.cardW, top + layout.cardH)
            val cardColor = resolveCardColor(tile)
            GaugeDrawing.drawCard(canvas, rect, cardColor, theme = activeTheme)
            drawTileContent(canvas, rect, tile, big = false)
        }
    }

    /**
     * A HeroType.DIAL tile with more than one value (e.g. MOTOR RPM, VOLTAGE / CURRENT) shows only
     * its first value as one big ring gauge when promoted - the rest are still visible in the
     * small/grid card, and in full via [TileDef.detail] if set. A single-value DIAL tile never
     * reaches here - [drawTileContent]'s own size==1 branch already draws it as a gauge.
     */
    private fun drawPrimaryValueDialHero(canvas: Canvas, inner: Rect, tile: TileDef, valueIndex: Int = 0) {
        val value = tile.values.getOrNull(valueIndex)?.resolve(latestValues)
        val gauge = tile.gaugeRange
        val fraction = gauge?.let { r -> value?.value?.let { v -> ((v - r.start) / (r.endInclusive - r.start)).coerceIn(0.0, 1.0) } }
        val radius = minOf(inner.width(), inner.height()) * 0.42f
        val valueText = formatGaugeValue(value, tile.showUnits, decimals(value))
        GaugeDrawing.drawBigGauge(
            canvas, inner.exactCenterX(), inner.exactCenterY(), radius, fraction,
            valueText = valueText,
            label = tile.label,
            ringColor = { frac -> tile.gaugeColorRules?.resolve(value?.value, latestValues) ?: activeTheme.resolveGaugeColor(frac) },
            theme = activeTheme,
        )
        if (tile.id == "efficiency") {
            val packet = routeTripPacket
            if (packet != null && !packet.expectedEfficiencyWhPerKm.isNaN()) {
                val (planVal, planUnit) = Units.convert(packet.expectedEfficiencyWhPerKm.toDouble(), "Wh/km", unitPrefs)
                val planText = "Plan: ${String.format(Locale.US, "%.1f", planVal)} $planUnit"
                val planPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = activeTheme.textSecondaryColor
                    textAlign = Paint.Align.CENTER
                    textSize = (inner.height() * 0.055f).coerceIn(12f, 22f)
                    typeface = activeTheme.labelTypeface
                }
                canvas.drawText(planText, inner.exactCenterX(), inner.bottom - planPaint.textSize * 0.8f, planPaint)
            }
        }
    }

    /**
     * Combined MOTORS / PEDAL tile as hero: accelerator dial (values[2], 0-100%) on the left, motor
     * RPM readouts on the right - front over rear, or rear alone once known RWD-only.
     */
    private fun drawMotorsPedalHero(canvas: Canvas, inner: Rect, tile: TileDef) {
        val half = inner.left + inner.width() / 2
        val left = Rect(inner.left, inner.top, half, inner.bottom)
        val right = Rect(half, inner.top, inner.right, inner.bottom)

        val accel = tile.values[2]
        val pedal = accel.resolve(latestValues)
        val fraction = pedal?.value?.let { (it / 100.0).coerceIn(0.0, 1.0) }
        GaugeDrawing.drawBigGauge(
            canvas, left.exactCenterX(), left.exactCenterY(), minOf(left.width(), left.height()) * 0.40f, fraction,
            valueText = formatGaugeValue(pedal, tile.showUnits, 0),
            label = accel.sublabel ?: "ACCEL",
            ringColor = { frac -> tile.gaugeColorRules?.resolve(pedal?.value, latestValues) ?: activeTheme.resolveGaugeColor(frac) },
            theme = activeTheme,
        )

        val motors = if (motorDriveType == MotorDriveType.RWD_ONLY) listOf(tile.values[1]) else tile.values.take(2)
        val cellH = right.height() / motors.size
        val textSize = (right.width() * 0.16f).coerceIn(18f, 72f).coerceAtMost(cellH * 0.38f)
        motors.forEachIndexed { i, sub ->
            val shown = sub.resolve(latestValues)?.inUnits(unitPrefs)
            val text = GaugeDrawing.formatValue(shown?.value, if (tile.showUnits) shown?.unit ?: "" else "", decimals(shown))
            GaugeDrawing.drawReadout(
                canvas, right.exactCenterX(), right.top + cellH * i + cellH / 2f, textSize,
                sub.sublabel ?: "", text, maxWidth = right.width() * 0.9f, theme = activeTheme,
            )
        }
    }

    /** A time-series line graph instead of the usual grid - see [graphHistory]. */
    private fun drawGraphHero(canvas: Canvas, inner: Rect, tile: TileDef) {
        val seriesData = tile.hero.series.mapIndexed { i, s ->
            val points = graphHistory.pointsFor(tile.id, i)
            val rawUnit = graphHistory.unitFor(tile.id, i).orEmpty()
            val converted = if (rawUnit.isNotEmpty()) {
                points.map { Units.convert(it.toDouble(), rawUnit, unitPrefs).first.toFloat() }
            } else {
                points
            }
            converted to (s.color ?: activeTheme.defaultGraphColor)
        }
        if (seriesData.all { it.first.size < 2 }) {
            drawTileContent(canvas, inner, tile, big = true)
            return
        }
        val unit = tile.hero.series.indices.firstNotNullOfOrNull { i ->
            val rawUnit = graphHistory.unitFor(tile.id, i).orEmpty()
            if (rawUnit.isNotEmpty()) Units.convert(0.0, rawUnit, unitPrefs).second else null
        }
        GaugeDrawing.drawLineGraph(canvas, inner, tile.label, seriesData, theme = activeTheme, unit = unit)
    }

    private fun recordGraphHistory(values: Map<String, DecodedValue>) {
        graphTiles.forEach { tile -> graphHistory.record(tile.id, tile.hero.series, tile.hero.windowSeconds, values) }
    }

    /**
     * A single-value tile with [TileDef.gaugeRange] always draws as a ring gauge (sized to fit
     * whichever slot it's in); other single-value tiles render as one readout; multi-value ones
     * get a heading plus a small grid.
     */
    private fun drawTileContent(canvas: Canvas, rect: Rect, tile: TileDef, big: Boolean) {
        if (tile.id == "diagnostics") {
            drawDiagnosticsSecondary(canvas, rect, tile)
            return
        }
        if (tile.id == "lights") {
            drawLightsIndicator(canvas, rect, tile)
            return
        }
        if (tile.id == "route_planner") {
            val packet = routeTripPacket
            if (packet != null && RoutePlannerRepository.hasRecentCompletedTrip(packet, System.currentTimeMillis())) {
                drawCompletedTrip(canvas, rect, packet, big)
            } else if (big) {
                drawRoutePlannerHero(canvas, rect, tile)
            } else {
                drawRoutePlannerSecondary(canvas, rect, tile)
            }
            return
        }
        if (tile.id == "efficiency" && !big) {
            val packet = routeTripPacket
            if (packet?.hasActiveTrip == true && !packet.expectedEfficiencyWhPerKm.isNaN()) {
                drawEfficiencyTileWithPlan(canvas, rect, tile, packet)
                return
            }
        }
        if (tile.id in STOP_TILES && !big) {
            drawNearestStopTile(canvas, rect, tile)
            return
        }
        if (tile.id == "motor_rpm" && motorDriveType == MotorDriveType.RWD_ONLY && tile.values.size > 2) {
            // Combined motors + pedal tile: drop the front cell, keep the rest as a normal grid.
            drawTileContent(canvas, rect, tile.copy(id = "motor_rpm_rwd", values = tile.values.drop(1)), big)
            return
        }
        if (tile.id == "motor_rpm" && motorDriveType == MotorDriveType.RWD_ONLY) {
            // Front motor is never meaningful once this vehicle is known to be RWD-only (see
            // MotorDriveTypeTracker) - instead of a half-faded two-cell grid, show just the rear
            // value centered in the whole tile, same readout style a grid cell would use.
            val rear = tile.values.getOrNull(1)
            val value = rear?.resolve(latestValues)
            val formatted = value?.inUnits(unitPrefs).let { shown -> GaugeDrawing.formatValue(shown?.value, if (tile.showUnits) shown?.unit ?: "" else "", decimals(shown)) }
            val textSize = (rect.width() * (if (big) 0.12f else 0.20f)).coerceIn(14f, 60f).coerceAtMost(rect.height() * 0.34f)
            GaugeDrawing.drawReadout(
                canvas, rect.exactCenterX(), rect.exactCenterY().toFloat(), textSize,
                rear?.sublabel ?: tile.label, formatted,
                maxWidth = rect.width() * 0.9f, theme = activeTheme,
            )
            return
        }
        if (tile.values.size == 1) {
            val value = tile.values[0].resolve(latestValues)
            val gauge = tile.gaugeRange
            if (gauge != null) {
                val fraction = value?.value?.let { v -> ((v - gauge.start) / (gauge.endInclusive - gauge.start)).coerceIn(0.0, 1.0) }
                val radius = minOf(rect.width(), rect.height()) * (if (big) 0.42f else 0.36f)
                val arrival = if (isSocHeroTile(tile)) socDialArrival(gauge) else null
                val valueText = formatGaugeValue(value, tile.showUnits, decimals(value))
                GaugeDrawing.drawBigGauge(
                    canvas, rect.exactCenterX(), rect.exactCenterY(), radius, fraction,
                    valueText = valueText,
                    label = tile.label,
                    ringColor = { frac -> tile.gaugeColorRules?.resolve(value?.value, latestValues) ?: activeTheme.resolveGaugeColor(frac) },
                    theme = activeTheme,
                    markerFraction = arrival?.fraction,
                    subText = arrival?.text,
                    subColor = arrival?.color ?: activeTheme.textSecondaryColor,
                )
                return
            }
            val text = value?.inUnits(unitPrefs).let { shown -> GaugeDrawing.formatValue(shown?.value, if (tile.showUnits) shown?.unit ?: "" else "", decimals(shown)) }
            if (big) {
                GaugeDrawing.drawBigReadout(canvas, rect.exactCenterX(), rect.exactCenterY(), rect.width().toFloat(), tile.label, text, theme = activeTheme)
            } else {
                val textSize = (rect.width() * 0.20f).coerceIn(14f, 44f).coerceAtMost(rect.height() * 0.34f)
                GaugeDrawing.drawReadout(
                    canvas, rect.exactCenterX(), rect.exactCenterY().toFloat() + rect.height() * 0.03f, textSize,
                    tile.label, text, maxWidth = rect.width() * 0.9f, theme = activeTheme,
                )
            }
            return
        }
        val minLabelPx = 14f * surfaceDensity
        val minValuePx = 24f * surfaceDensity
        val headingSize = (rect.height() * (if (big) 0.06f else 0.13f))
            .coerceAtMost(rect.width() * 0.08f)
            .coerceAtLeast(minLabelPx)
            .coerceAtMost(rect.height() * 0.25f)
        val headingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeTheme.headingColor
            textAlign = Paint.Align.CENTER
            textSize = headingSize
            typeface = activeTheme.labelTypeface
        }
        canvas.drawText(tile.label, rect.exactCenterX(), rect.top + headingSize * 1.4f, headingPaint)
        val gridArea = Rect(rect.left, (rect.top + headingSize * 2f).toInt(), rect.right, rect.bottom)
        val cells = GaugeDrawing.gridCells(gridArea, tile.values.size)
        val texts = tile.values.map { sub ->
            val shown = sub.resolve(latestValues)?.inUnits(unitPrefs)
            val compare = sub.resolveCompare(latestValues)?.inUnits(unitPrefs)
            val unit = if (tile.showUnits) (shown ?: compare)?.unit ?: "" else ""
            if (compare == null) {
                GaugeDrawing.formatValue(shown?.value, unit, decimals(shown))
            } else {
                "${GaugeDrawing.formatValue(shown?.value, "", decimals(compare))} / ${GaugeDrawing.formatValue(compare.value, unit, decimals(compare))}"
            }
        }
        // One number size for the whole tile - the smallest any cell needs to fit - so the numbers
        // line up instead of each cell shrinking on its own to make room for its unit.
        // Words like REGEN fit their own cell (drawReadout shrinks them) - letting them set the
        // shared size would shrink every number, and the ratchet below would keep it shrunk.
        val fitted = cells.indices.filter { texts[it].firstOrNull()?.isLetter() != true }.minOfOrNull { i ->
            val base = (cells[i].rect.height() * (if (big) 0.34f else 0.42f)).coerceIn(minValuePx, 60f * surfaceDensity)
                .coerceAtMost(cells[i].rect.height() * 0.6f) // 4-value tiles: the dp floor must not overflow the cell
            GaugeDrawing.fitReadoutSize(base, texts[i], cells[i].rect.width() * 0.98f, activeTheme)
        } ?: minValuePx
        // Only ever shrink while the slot stays the same size - otherwise "9.9" -> "10.2" -> "9.8"
        // makes the whole tile pulse as the extra digit comes and goes.
        val slotKey = "${tile.id}:${rect.width()}x${rect.height()}"
        val cellTextSize = minOf(fitted, gridTextSizes[slotKey] ?: Float.MAX_VALUE).also { gridTextSizes[slotKey] = it }
        cells.forEachIndexed { i, cell ->
            val sub = tile.values[i]
            val formatted = texts[i]
            // The Motor RPM tile's front cell (index 0) fades out in place once this vehicle is
            // found to be RWD-only, instead of relayouting - see MotorDriveTypeTracker.
            val alpha = if (tile.id == "motor_rpm" && i == 0) motorFrontFadeProgress else 1f
            GaugeDrawing.drawReadout(
                canvas, cell.cx, cell.cy, cellTextSize, sub.sublabel ?: "",
                formatted,
                maxWidth = cell.rect.width() * 0.98f,
                theme = activeTheme,
                alpha = alpha,
                minLabelSize = minLabelPx,
            )
            if (tile.id.startsWith("motor_rpm") && sub.pidNames.any { it.contains("Accel", ignoreCase = true) }) {
                drawPedalBar(canvas, cell.rect, sub.resolve(latestValues)?.value, tile.gaugeColorRules)
            }
        }
    }

    /** Thin horizontal bar along the bottom of the ACCEL cell - pedal % at a glance. */
    private fun drawPedalBar(canvas: Canvas, cell: Rect, percent: Double?, rules: ColorRules?) {
        val frac = ((percent ?: 0.0) / 100.0).coerceIn(0.0, 1.0)
        val barH = (cell.height() * 0.08f).coerceIn(5f, 12f)
        val bottom = cell.bottom - cell.height() * 0.06f
        val track = RectF(cell.left + cell.width() * 0.1f, bottom - barH, cell.right - cell.width() * 0.1f, bottom)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = activeTheme.gaugeTrackColor }
        canvas.drawRoundRect(track, barH / 2f, barH / 2f, paint)
        if (frac <= 0.0) return
        paint.color = rules?.resolve(percent, latestValues) ?: activeTheme.resolveGaugeColor(frac)
        val fill = RectF(track.left, track.top, track.left + (track.width() * frac).toFloat().coerceAtLeast(barH), track.bottom)
        canvas.drawRoundRect(fill, barH / 2f, barH / 2f, paint)
    }

    /** Where the small stations tile drew its NAV button, so a tap there navigates instead of promoting. */
    private var nearestStopNavHit: Pair<Rect, NearbyStop>? = null

    /**
     * The chargers (or gas stations) tile when it is NOT the hero: just the nearest one (same filter
     * as the hero's list) with its badge and a NAV button - no second SoC dial beside the SoC tile.
     */
    private fun drawNearestStopTile(canvas: Canvas, rect: Rect, tile: TileDef) {
        nearestStopNavHit = null
        val w = rect.width().toFloat()
        val h = rect.height().toFloat()
        val pad = w * 0.07f
        val headingSize = (h * 0.13f).coerceAtMost(w * 0.08f)
        val headingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeTheme.headingColor
            textAlign = Paint.Align.CENTER
            textSize = headingSize
            typeface = activeTheme.labelTypeface
        }
        canvas.drawText(tile.label, rect.exactCenterX(), rect.top + headingSize * 1.4f, headingPaint)

        val stop = if (tile.id == GAS_STATIONS_TILE) stationsForThisCar().firstOrNull() else EvChargerRepository.filterChargers(
            chargers = chargersForThisCar(),
            currentSocPercent = tile.values.firstOrNull()?.resolve(latestValues)?.value,
            socThresholdPercent = socFastChargeThresholdPercent,
            minPowerKw = minFastChargePowerKw,
            limit = 1,
        ).chargers.firstOrNull()?.toStop()
        val textW = w - 2 * pad
        if (stop == null) {
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = activeTheme.textSecondaryColor
                textAlign = Paint.Align.CENTER
                textSize = (h * 0.08f).coerceIn(11f, 18f)
                typeface = activeTheme.labelTypeface
            }
            canvas.drawText(ellipsize(p, if (tile.id == GAS_STATIONS_TILE && gasLookupFailed) "Lookup failed" else "Searching...", textW), rect.exactCenterX(), rect.exactCenterY(), p)
            return
        }

        // Name on up to two lines, then distance.
        val namePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeTheme.textPrimaryColor
            textSize = (h * 0.11f).coerceIn(13f, 26f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val words = stop.name.split(' ')
        var split = words.size
        while (split > 1 && namePaint.measureText(words.take(split).joinToString(" ")) > textW) split--
        val line1 = ellipsize(namePaint, words.take(split).joinToString(" "), textW)
        val line2 = ellipsize(namePaint, words.drop(split).joinToString(" "), textW)
        var y = rect.top + headingSize * 2f + namePaint.textSize
        canvas.drawText(line1, rect.left + pad, y, namePaint)
        if (line2.isNotEmpty()) {
            y += namePaint.textSize * 1.15f
            canvas.drawText(line2, rect.left + pad, y, namePaint)
        }
        val detailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeTheme.textSecondaryColor
            textSize = (h * 0.085f).coerceIn(11f, 20f)
            typeface = activeTheme.labelTypeface
        }
        val dist = stop.distanceMiles?.let { val (d, u) = Units.convert(it, "mi", unitPrefs); String.format(Locale.US, "%.1f %s", d, u) }
        if (dist != null) canvas.drawText(ellipsize(detailPaint, dist, textW), rect.left + pad, y + detailPaint.textSize * 1.4f, detailPaint)

        // Bottom row: badge | NAV button.
        val btnH = (h * 0.22f).coerceIn(28f, 60f)
        val btnBottom = rect.bottom - h * 0.06f
        val btnTop = btnBottom - btnH
        val gap = w * 0.04f
        val half = (textW - gap) / 2f
        val btnText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = (btnH * 0.42f).coerceIn(12f, 24f)
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        val pillRect = RectF(rect.left + pad, btnTop, rect.left + pad + half, btnBottom)
        val navRect = RectF(pillRect.right + gap, btnTop, rect.right - pad, btnBottom)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val baseline = pillRect.centerY() - (btnText.descent() + btnText.ascent()) / 2f
        fill.color = stop.pillColor
        canvas.drawRoundRect(pillRect, 8f, 8f, fill)
        btnText.color = Color.BLACK
        btnText.textSize = minOf(btnText.textSize, btnText.textSize * pillRect.width() * 0.9f / btnText.measureText(stop.pill))
        canvas.drawText(stop.pill, pillRect.centerX(), baseline, btnText)
        fill.color = activeTheme.textAccentColor
        canvas.drawRoundRect(navRect, 8f, 8f, fill)
        btnText.color = Color.WHITE
        canvas.drawText("NAV ➔", navRect.centerX(), baseline, btnText)
        nearestStopNavHit = Rect(navRect.left.toInt(), navRect.top.toInt(), navRect.right.toInt(), navRect.bottom.toInt()) to stop
    }

    private fun ellipsize(paint: Paint, text: String, maxW: Float): String {
        if (paint.measureText(text) <= maxW) return text
        var t = text
        while (t.isNotEmpty() && paint.measureText("$t…") > maxW) t = t.dropLast(1)
        return "$t…"
    }

    private fun kwPillColor(kw: Int): Int = when {
        kw >= 250 -> Color.rgb(0, 229, 255) // Cyan ultra fast
        kw >= 150 -> Color.rgb(60, 200, 100) // Fast green
        kw >= 100 -> Color.rgb(60, 210, 120) // Green
        else -> Color.rgb(180, 185, 195) // Standard / Level 2 gray
    }

    private class SocArrival(val fraction: Double, val text: String, val color: Int)

    /**
     * Where the Route Planner's projected arrival SoC sits on a SoC dial, plus the small
     * "arrive 35%" line under the SoC value. The line is dim while projected is within
     * [ARRIVAL_ON_PLAN_POINTS] of the planned arrival SoC, then brightens toward blue (more charge
     * than planned) or yellow (less), reaching full color [ARRIVAL_FULL_COLOR_POINTS] off plan.
     */
    private fun socDialArrival(gauge: ClosedFloatingPointRange<Double>): SocArrival? {
        val packet = routeTripPacket ?: return null
        val arrive = packet.projectedArrivalSocPercent.toDouble()
        if (!packet.hasActiveTrip || arrive.isNaN()) return null
        val fraction = ((arrive - gauge.start) / (gauge.endInclusive - gauge.start)).coerceIn(0.0, 1.0)
        val planned = packet.plannedArrivalSocPercent.toDouble()
        val delta = if (planned.isNaN()) 0.0 else arrive - planned
        val dim = ARRIVAL_ON_PLAN_COLOR
        val color = if (abs(delta) <= ARRIVAL_ON_PLAN_POINTS) {
            dim
        } else {
            val t = ((abs(delta) - ARRIVAL_ON_PLAN_POINTS) / (ARRIVAL_FULL_COLOR_POINTS - ARRIVAL_ON_PLAN_POINTS)).coerceIn(0.0, 1.0)
            val target = if (delta > 0) ARRIVAL_MORE_COLOR else ARRIVAL_LESS_COLOR
            android.animation.ArgbEvaluator().evaluate(0.35f + 0.65f * t.toFloat(), dim, target) as Int
        }
        return SocArrival(fraction, "arrive ${arrive.roundToInt()}%", color)
    }

    /** Green / amber / red for a projected arrival SoC. */
    private fun arrivalSocColor(soc: Int): Int = when {
        soc >= 20 -> Color.rgb(60, 200, 100)
        soc >= 10 -> Color.rgb(230, 180, 40)
        else -> Color.rgb(220, 60, 60)
    }

    /**
     * Distance to go / arrival time / arrival SoC as three big readouts with small captions, in the
     * box ([left], [top], [width], [height]). Captions shrink to fit rather than push the numbers.
     */
    private fun drawRouteNumbers(
        canvas: Canvas,
        packet: com.parkfour.evrouteplanner.ipc.RouteTripPacket,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
    ) {
        if (height <= 0f) return
        val (dist, distU) = Units.convert(packet.distanceToDestinationMeters / 1000.0, "km", unitPrefs)
        val hasEta = packet.etaDestinationEpochMs > 0
        val cells = buildList {
            add(Triple("${dist.roundToInt()} $distU", "to go", activeTheme.textPrimaryColor))
            add(
                if (hasEta) Triple(formatClockTime(packet.etaDestinationEpochMs, unitPrefs), "arrive", activeTheme.textPrimaryColor)
                else Triple("${packet.durationToDestinationSeconds / 60} min", "drive", activeTheme.textPrimaryColor),
            )
            if (!packet.projectedArrivalSocPercent.isNaN()) {
                val arrive = packet.projectedArrivalSocPercent.roundToInt()
                val caption = if (packet.plannedArrivalSocPercent.isNaN()) {
                    "at arrival"
                } else {
                    val diff = (packet.projectedArrivalSocPercent - packet.plannedArrivalSocPercent).roundToInt()
                    when { diff == 0 -> "on plan"; diff > 0 -> "+$diff% vs plan"; else -> "$diff% vs plan" }
                }
                add(Triple("$arrive%", caption, arrivalSocColor(arrive)))
            }
        }
        // Value baseline sits at top + size; its caption hangs 0.6 * size below that.
        // Lay out side by side or stacked, whichever gives the bigger numbers (a tall narrow
        // tile squeezes a row of three down to almost nothing).
        fun fit(cellW: Float, cellH: Float) = cells.minOf {
            GaugeDrawing.fitReadoutSize((cellH / 1.75f).coerceAtMost(60f), it.first, cellW * 0.94f, activeTheme)
        }
        val rowSize = fit(width / cells.size, height)
        val stackH = height / cells.size
        val stackSize = fit(width, stackH)
        val stacked = stackSize > rowSize
        val size = if (stacked) stackSize else rowSize
        cells.forEachIndexed { i, (value, caption, color) ->
            val (cx, cy, maxW) = if (stacked) {
                Triple(left + width / 2f, top + stackH * i + (stackH - size * 1.6f) / 2f + size, width * 0.94f)
            } else {
                Triple(left + width / cells.size * (i + 0.5f), top + size, width / cells.size * 0.94f)
            }
            GaugeDrawing.drawReadout(
                canvas, cx, cy, size, caption, value,
                maxWidth = maxW, theme = activeTheme, valueColor = color,
            )
        }
    }

    /** Destination, then distance · duration, battery start → arrival (vs plan), charging. */
    private fun completedTripLines(packet: com.parkfour.evrouteplanner.ipc.RouteTripPacket): List<String> {
        val dest = packet.lastTripDestinationName?.ifBlank { null } ?: "Destination"
        val dist = packet.lastTripDistanceMeters.takeUnless { it.isNaN() }?.let {
            val (d, u) = Units.convert(it / 1000.0, "km", unitPrefs)
            "${d.roundToInt()} $u"
        }
        val secs = packet.lastTripDurationSeconds
        val duration = if (secs > 0) String.format(Locale.US, "%dh %02dm", secs / 3600, secs / 60 % 60) else null
        fun pct(v: Float) = if (v.isNaN()) "?" else "${v.roundToInt()}%"
        val battery = if (packet.lastTripStartSocPercent.isNaN() && packet.lastTripArrivalSocPercent.isNaN()) null else buildString {
            append("Battery ${pct(packet.lastTripStartSocPercent)} → ${pct(packet.lastTripArrivalSocPercent)}")
            if (!packet.lastTripPlannedArrivalSocPercent.isNaN()) append(" · plan ${pct(packet.lastTripPlannedArrivalSocPercent)}")
        }
        val charging = when (val n = packet.lastTripChargesCount) {
            0 -> "No charging stops".takeUnless { isIceCar }
            else -> "$n charge${if (n == 1) "" else "s"} · ${packet.lastTripChargingSeconds / 60}m charging"
        }
        return listOfNotNull(dest, listOfNotNull(dist, duration).joinToString(" · ").ifEmpty { null }, battery, charging)
    }

    /** Card line after arrival: destination, then arrival SoC vs the plan's. */
    private fun arrivedSummary(packet: com.parkfour.evrouteplanner.ipc.RouteTripPacket): String {
        val dest = packet.lastTripDestinationName?.ifBlank { null } ?: "Destination"
        val arrive = packet.lastTripArrivalSocPercent.takeUnless { it.isNaN() } ?: return dest
        val plan = packet.lastTripPlannedArrivalSocPercent
        return "$dest · ${arrive.roundToInt()}%" + if (plan.isNaN()) "" else " (plan ${plan.roundToInt()}%)"
    }

    /** The route-planner tile/hero after the planner ended a trip on arrival. */
    private fun drawCompletedTrip(canvas: Canvas, rect: Rect, packet: com.parkfour.evrouteplanner.ipc.RouteTripPacket, big: Boolean) {
        val w = rect.width().toFloat()
        val h = rect.height().toFloat()
        val pad = w * (if (big) 0.05f else 0.07f)
        val textW = w - 2 * pad
        val headingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeTheme.headingColor
            textSize = if (big) (h * 0.065f).coerceIn(14f, 26f) else (h * 0.13f).coerceAtMost(w * 0.08f)
            typeface = activeTheme.labelTypeface
        }
        canvas.drawText("ARRIVED", rect.left + pad, rect.top + headingPaint.textSize * 1.4f, headingPaint)
        var y = rect.top + headingPaint.textSize * 2f

        val lines = completedTripLines(packet)
        val destPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeTheme.textPrimaryColor
            textSize = if (big) (h * 0.09f).coerceIn(18f, 34f) else (h * 0.12f).coerceIn(13f, 24f)
            typeface = Typeface.DEFAULT_BOLD
        }
        canvas.drawText(ellipsize(destPaint, lines.first(), textW), rect.left + pad, y + destPaint.textSize, destPaint)
        y += destPaint.textSize * 1.35f

        val detailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeTheme.textSecondaryColor
            textSize = if (big) (h * 0.065f).coerceIn(13f, 24f) else (h * 0.09f).coerceIn(11f, 18f)
            typeface = activeTheme.labelTypeface
        }
        for (line in lines.drop(1)) {
            if (y + detailPaint.textSize > rect.bottom) break
            canvas.drawText(ellipsize(detailPaint, line, textW), rect.left + pad, y + detailPaint.textSize, detailPaint)
            y += detailPaint.textSize * 1.3f
        }
    }

    /** The tile's one small supporting line: next stop, else distance/energy since home. */
    private fun routeFooterText(packet: com.parkfour.evrouteplanner.ipc.RouteTripPacket): String? = when {
        packet.nextStopName.isNotBlank() -> buildString {
            append("Stop: ")
            append(packet.nextStopName)
            if (packet.nextStopStallsAvailable >= 0) append(" (${packet.nextStopStallsAvailable}/${packet.nextStopStallsTotal} free)")
        }
        !packet.tripStatsDistanceKm.isNaN() && packet.tripStatsDistanceKm > 0 -> {
            val (shD, shU) = Units.convert(packet.tripStatsDistanceKm, "km", unitPrefs)
            "Since home: ${shD.roundToInt()} $shU${kwhText(packet.tripStatsNetKwh)}"
        }
        else -> null
    }

    /** " · 12.3 kWh", or nothing when the planner has no figure (or the car no drive battery). */
    private fun kwhText(kwh: Double): String = if (kwh.isNaN()) "" else String.format(Locale.US, " · %.1f kWh", kwh)

    private fun formatClockTime(epochMs: Long, units: UnitPreferences): String {
        val pattern = if (units.distance == com.evcompanion.core.units.DistanceUnit.KILOMETERS) "HH:mm" else "h:mm a"
        return java.time.format.DateTimeFormatter.ofPattern(pattern, Locale.US)
            .format(java.time.Instant.ofEpochMilli(epochMs).atZone(java.time.ZoneId.systemDefault()))
    }

    private fun drawEfficiencyTileWithPlan(
        canvas: Canvas,
        rect: Rect,
        tile: TileDef,
        packet: com.parkfour.evrouteplanner.ipc.RouteTripPacket,
    ) {
        val headingSize = (rect.height() * 0.13f).coerceAtMost(rect.width() * 0.08f)
        val headingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeTheme.headingColor
            textAlign = Paint.Align.CENTER
            textSize = headingSize
            typeface = activeTheme.labelTypeface
        }
        canvas.drawText(tile.label, rect.exactCenterX(), rect.top + headingSize * 1.4f, headingPaint)

        val gridArea = Rect(rect.left, (rect.top + headingSize * 2f).toInt(), rect.right, rect.bottom)
        val cells = GaugeDrawing.gridCells(gridArea, 4)

        // Cell 0: TRIP AVG
        val tripAvg = tile.values.getOrNull(0)?.resolve(latestValues)?.inUnits(unitPrefs)
        val tripAvgText = GaugeDrawing.formatValue(tripAvg?.value, tripAvg?.unit ?: "", decimals(tripAvg))

        // Cell 1: PLAN (from Route Planner)
        val (planVal, planUnit) = Units.convert(packet.expectedEfficiencyWhPerKm.toDouble(), "Wh/km", unitPrefs)
        val planText = GaugeDrawing.formatValue(planVal, planUnit, decimals(planVal, planUnit))

        // Cell 2: INSTANT
        val instant = tile.values.getOrNull(1)?.resolve(latestValues)?.inUnits(unitPrefs)
        val instantText = GaugeDrawing.formatValue(instant?.value, instant?.unit ?: "", decimals(instant))

        // Cell 3: TRIP DISTANCE
        val tripDist = tile.values.getOrNull(2)?.resolve(latestValues)?.inUnits(unitPrefs)
        val tripDistText = GaugeDrawing.formatValue(tripDist?.value, tripDist?.unit ?: "", decimals(tripDist))

        val items = listOf(
            (tile.values.getOrNull(0)?.sublabel ?: "TRIP AVG") to tripAvgText,
            "PLAN" to planText,
            (tile.values.getOrNull(1)?.sublabel ?: "INSTANT") to instantText,
            (tile.values.getOrNull(2)?.sublabel ?: "TRIP") to tripDistText,
        )

        // Same sizing as the plain grid (drawTileContent): fitReadoutSize measures the unit at its
        // small drawn size, and the size only ratchets down while the slot stays the same.
        val fitted = cells.indices.minOfOrNull { i ->
            val base = (cells[i].rect.height() * 0.42f).coerceIn(10f, 60f)
            GaugeDrawing.fitReadoutSize(base, items[i].second, cells[i].rect.width() * 0.98f, activeTheme)
        } ?: 10f
        val key = "${rect.width()}x${rect.height()}:${tile.id}_plan"
        val textSize = minOf(fitted, gridTextSizes[key] ?: Float.MAX_VALUE).also { gridTextSizes[key] = it }

        items.forEachIndexed { i, (sublabel, text) ->
            val cell = cells.getOrNull(i) ?: return@forEachIndexed
            GaugeDrawing.drawReadout(
                canvas, cell.cx, cell.cy, textSize,
                sublabel, text, maxWidth = cell.rect.width() * 0.98f, theme = activeTheme,
            )
        }
    }

    private fun drawRoutePlannerSecondary(canvas: Canvas, rect: Rect, tile: TileDef) {
        val w = rect.width().toFloat()
        val h = rect.height().toFloat()
        val pad = w * 0.07f
        val headingSize = (h * 0.13f).coerceAtMost(w * 0.08f)
        val headingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeTheme.headingColor
            textAlign = Paint.Align.CENTER
            textSize = headingSize
            typeface = activeTheme.labelTypeface
        }
        val packet = routeTripPacket
        val headingTitle = if (packet?.hasActiveTrip == true) {
            tile.label
        } else {
            packet?.tripStatsTitle?.takeIf { it.isNotBlank() } ?: tile.label
        }
        canvas.drawText(headingTitle, rect.exactCenterX(), rect.top + headingSize * 1.4f, headingPaint)

        val textW = w - 2 * pad
        var y = rect.top + headingSize * 2.1f

        if (packet?.hasActiveTrip == true) {
            // Line 1: Destination
            val destPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = activeTheme.textPrimaryColor
                textSize = (h * 0.12f).coerceIn(13f, 24f)
                typeface = Typeface.DEFAULT_BOLD
            }
            val destText = ellipsize(destPaint, packet.destinationName.ifEmpty { "Destination" }, textW)
            canvas.drawText(destText, rect.left + pad, y + destPaint.textSize, destPaint)
            y += destPaint.textSize * 1.3f

            // Numbers prominent, captions small; one small clipped line for the next stop.
            val footerSize = (h * 0.08f).coerceIn(10f, 16f)
            val numbersBottom = rect.bottom - footerSize * 1.6f
            drawRouteNumbers(canvas, packet, rect.left + pad, y, textW, numbersBottom - y)

            val footer = routeFooterText(packet)
            if (footer != null) {
                val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = activeTheme.textSecondaryColor
                    textSize = footerSize
                    typeface = activeTheme.labelTypeface
                }
                canvas.drawText(ellipsize(footerPaint, footer, textW), rect.left + pad, rect.bottom - footerSize * 0.6f, footerPaint)
            }
        } else {
            // No active trip: show Trip Stats since home
            if (packet != null && !packet.tripStatsDistanceKm.isNaN() && packet.tripStatsDistanceKm > 0) {
                val (d, u) = Units.convert(packet.tripStatsDistanceKm, "km", unitPrefs)
                val (eff, effU) = if (!packet.tripStatsEfficiencyWhPerKm.isNaN()) {
                    Units.convert(packet.tripStatsEfficiencyWhPerKm, "Wh/km", unitPrefs)
                } else (0.0 to "")

                val line1Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = activeTheme.textPrimaryColor
                    textSize = (h * 0.12f).coerceIn(13f, 24f)
                    typeface = Typeface.DEFAULT_BOLD
                }
                val distLine = "${String.format(Locale.US, "%.1f", d)} $u"
                canvas.drawText(ellipsize(line1Paint, distLine, textW), rect.left + pad, y + line1Paint.textSize, line1Paint)
                y += line1Paint.textSize * 1.25f

                if (effU.isNotEmpty()) {
                    val effLine = "${String.format(Locale.US, "%.1f", eff)} $effU"
                    canvas.drawText(ellipsize(line1Paint, effLine, textW), rect.left + pad, y + line1Paint.textSize, line1Paint)
                    y += line1Paint.textSize * 1.25f
                }

                val line2Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = activeTheme.textSecondaryColor
                    textSize = (h * 0.09f).coerceIn(11f, 18f)
                    typeface = activeTheme.labelTypeface
                }
                if (!packet.tripStatsNetKwh.isNaN()) {
                    val line2 = "${String.format(Locale.US, "%.1f", packet.tripStatsNetKwh)} kWh used"
                    canvas.drawText(ellipsize(line2Paint, line2, textW), rect.left + pad, y + line2Paint.textSize, line2Paint)
                    y += line2Paint.textSize * 1.25f
                }

                val line3 = if (isIceCar) "" else if (packet.tripStatsChargesCount > 0) {
                    val mins = packet.tripStatsChargingSeconds / 60
                    "${packet.tripStatsChargesCount} charges · +${packet.tripStatsChargedKwh.roundToInt()} kWh · ${mins}m"
                } else {
                    "No charges since home"
                }
                canvas.drawText(ellipsize(line2Paint, line3, textW), rect.left + pad, y + line2Paint.textSize, line2Paint)
            } else {
                val idlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = activeTheme.textSecondaryColor
                    textAlign = Paint.Align.CENTER
                    textSize = (h * 0.09f).coerceIn(11f, 18f)
                    typeface = activeTheme.labelTypeface
                }
                canvas.drawText(ellipsize(idlePaint, "Route Planner Idle", textW), rect.exactCenterX(), rect.exactCenterY(), idlePaint)
            }
        }
    }

    private fun drawRoutePlannerHero(canvas: Canvas, inner: Rect, tile: TileDef) {
        val w = inner.width().toFloat()
        val h = inner.height().toFloat()
        val pad = w * 0.05f
        val packet = routeTripPacket

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeTheme.headingColor
            textSize = (h * 0.065f).coerceIn(14f, 26f)
            typeface = activeTheme.labelTypeface
        }
        val headerTitle = if (packet?.hasActiveTrip == true) "ACTIVE ROUTE" else (packet?.tripStatsTitle?.takeIf { it.isNotBlank() } ?: "TRIP STATS")
        canvas.drawText(headerTitle, inner.left + pad, inner.top + titlePaint.textSize * 1.2f, titlePaint)

        var y = inner.top + titlePaint.textSize * 1.8f
        val contentW = w - 2 * pad

        if (packet?.hasActiveTrip == true) {
            // Destination Name
            val destPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = activeTheme.textPrimaryColor
                textSize = (h * 0.09f).coerceIn(18f, 34f)
                typeface = Typeface.DEFAULT_BOLD
            }
            canvas.drawText(ellipsize(destPaint, packet.destinationName.ifEmpty { "Destination" }, contentW), inner.left + pad, y + destPaint.textSize, destPaint)
            y += destPaint.textSize * 1.35f

            // Numbers row (same as the tile, more room), then full-length detail below.
            val rowH = (h * 0.2f).coerceIn(50f, 130f)
            drawRouteNumbers(canvas, packet, inner.left + pad, y, contentW, rowH)
            y += rowH + 6f

            // Divider
            val divPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = activeTheme.cardBorderColor ?: Color.argb(40, 255, 255, 255)
                strokeWidth = 1.5f
            }
            canvas.drawLine(inner.left + pad, y, inner.right - pad, y, divPaint)
            y += 8f

            // Next Charging Stop (if any)
            if (packet.nextStopName.isNotBlank()) {
                val stopPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = activeTheme.textPrimaryColor
                    textSize = (h * 0.06f).coerceIn(12f, 22f)
                    typeface = Typeface.DEFAULT_BOLD
                }
                val stalls = if (packet.nextStopStallsAvailable >= 0) " (${packet.nextStopStallsAvailable}/${packet.nextStopStallsTotal} stalls free)" else ""
                val stopText = "Next stop: ${packet.nextStopName}$stalls"
                canvas.drawText(ellipsize(stopPaint, stopText, contentW), inner.left + pad, y + stopPaint.textSize, stopPaint)
                y += stopPaint.textSize * 1.3f

                val dwell = if (packet.nextStopChargeDurationSeconds > 0) " · charge ${packet.nextStopChargeDurationSeconds / 60}m to ${packet.nextStopTargetSocPercent.toInt()}%" else ""
                val nextDetailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = activeTheme.textSecondaryColor
                    textSize = (h * 0.05f).coerceIn(11f, 18f)
                    typeface = activeTheme.labelTypeface
                }
                val (nsDist, nsDistU) = Units.convert(packet.distanceToNextStopMeters / 1000.0, "km", unitPrefs)
                val nsEta = if (packet.etaNextStopEpochMs > 0) formatClockTime(packet.etaNextStopEpochMs, unitPrefs) else "${packet.durationToNextStopSeconds / 60}m"
                canvas.drawText(ellipsize(nextDetailPaint, "${nsDist.roundToInt()} $nsDistU · arrive $nsEta$dwell", contentW), inner.left + pad, y + nextDetailPaint.textSize, nextDetailPaint)
                y += nextDetailPaint.textSize * 1.35f
            }

            // Efficiency comparison: Plan vs Actual
            if (!packet.expectedEfficiencyWhPerKm.isNaN()) {
                val (pVal, pU) = Units.convert(packet.expectedEfficiencyWhPerKm.toDouble(), "Wh/km", unitPrefs)
                val effStr = buildString {
                    append("Expected: ")
                    append(String.format(Locale.US, "%.1f %s", pVal, pU))
                    if (!packet.actualEfficiencyWhPerKm.isNaN()) {
                        val (aVal, aU) = Units.convert(packet.actualEfficiencyWhPerKm.toDouble(), "Wh/km", unitPrefs)
                        append(" · Actual: ")
                        append(String.format(Locale.US, "%.1f %s", aVal, aU))
                    }
                }
                val effPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = activeTheme.textSecondaryColor
                    textSize = (h * 0.05f).coerceIn(11f, 18f)
                    typeface = activeTheme.labelTypeface
                }
                canvas.drawText(ellipsize(effPaint, effStr, contentW), inner.left + pad, y + effPaint.textSize, effPaint)
                y += effPaint.textSize * 1.35f
            }

            // Conditions ahead banner
            if (packet.conditionsAhead.isNotBlank()) {
                val condPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.rgb(255, 179, 0) // Amber
                    textSize = (h * 0.05f).coerceIn(11f, 18f)
                    typeface = Typeface.DEFAULT_BOLD
                }
                canvas.drawText(ellipsize(condPaint, "☁ ${packet.conditionsAhead}", contentW), inner.left + pad, y + condPaint.textSize, condPaint)
            }
        } else {
            // No active trip: Rich Since Home stats
            if (packet != null && !packet.tripStatsDistanceKm.isNaN() && packet.tripStatsDistanceKm > 0) {
                val (d, u) = Units.convert(packet.tripStatsDistanceKm, "km", unitPrefs)
                val (eff, effU) = if (!packet.tripStatsEfficiencyWhPerKm.isNaN()) {
                    Units.convert(packet.tripStatsEfficiencyWhPerKm, "Wh/km", unitPrefs)
                } else (0.0 to "")

                val distPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = activeTheme.textAccentColor
                    textSize = (h * 0.12f).coerceIn(24f, 48f)
                    typeface = activeTheme.valueTypeface
                }
                val distStr = "${String.format(Locale.US, "%.1f", d)} $u"
                canvas.drawText(distStr, inner.left + pad, y + distPaint.textSize, distPaint)
                y += distPaint.textSize * 1.35f

                val statPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = activeTheme.textPrimaryColor
                    textSize = (h * 0.065f).coerceIn(13f, 24f)
                    typeface = Typeface.DEFAULT_BOLD
                }
                val stat1 = listOfNotNull(
                    packet.tripStatsNetKwh.takeUnless { it.isNaN() }?.let { String.format(Locale.US, "%.1f kWh used", it) },
                    if (effU.isNotEmpty()) "${String.format(Locale.US, "%.1f", eff)} $effU" else null,
                ).joinToString(" · ")
                if (stat1.isNotEmpty()) {
                    canvas.drawText(ellipsize(statPaint, stat1, contentW), inner.left + pad, y + statPaint.textSize, statPaint)
                    y += statPaint.textSize * 1.35f
                }

                val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = activeTheme.textSecondaryColor
                    textSize = (h * 0.055f).coerceIn(11f, 20f)
                    typeface = activeTheme.labelTypeface
                }
                val chargeSummary = if (isIceCar) null else if (packet.tripStatsChargesCount > 0) {
                    val mins = packet.tripStatsChargingSeconds / 60
                    "${packet.tripStatsChargesCount} charges · +${packet.tripStatsChargedKwh.roundToInt()} kWh · ${mins}m charging"
                } else "No charging stops"
                if (chargeSummary != null) {
                    canvas.drawText(ellipsize(subPaint, chargeSummary, contentW), inner.left + pad, y + subPaint.textSize, subPaint)
                    y += subPaint.textSize * 1.35f
                }

                if (packet.tripStatsDays > 1) {
                    canvas.drawText("Road trip across ${packet.tripStatsDays} days", inner.left + pad, y + subPaint.textSize, subPaint)
                }
            } else {
                val idlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = activeTheme.textSecondaryColor
                    textAlign = Paint.Align.CENTER
                    textSize = (h * 0.07f).coerceIn(13f, 22f)
                    typeface = activeTheme.labelTypeface
                }
                canvas.drawText("Route Planner Idle", inner.exactCenterX(), inner.exactCenterY() - 10f, idlePaint)
                val subIdlePaint = Paint(idlePaint).apply {
                    textSize = (h * 0.05f).coerceIn(11f, 16f)
                }
                canvas.drawText("Plan a trip in EV Route Planner to see live progress", inner.exactCenterX(), inner.exactCenterY() + 20f, subIdlePaint)
            }
        }
    }

    /**
     * A two-segment vertical indicator in place of the lights tile's usual value grid - mirrors
     * the real car's stacked headlight cluster rather than showing HEAD/HIGH/BRAKE as text.
     * Bottom segment fills white when the headlights are on (red instead if the brake lights are
     * also on, since that's the same physical light position seen from behind); the top segment
     * only fills - also white - once the high beams are on too. An off segment draws nothing,
     * same as the lights being physically unlit.
     */
    /**
     * In place of the lights tile's usual value grid - a fixed four-light cluster mirroring the
     * real car's layout: a headlight pair up top, a tail/brake-light pair below, each pair's two
     * lights spaced apart so they read as distinct left/right fixtures. Always fully drawn (even
     * fully "off"), rather than fading in/out, since this is meant to be read at a glance like the
     * physical lights themselves - a dark fixture is still a visible fixture.
     */
    private fun drawLightsIndicator(canvas: Canvas, rect: Rect, tile: TileDef) {
        val headVal = tile.values.getOrNull(0)?.resolve(latestValues)?.value
        val brakeVal = tile.values.getOrNull(2)?.resolve(latestValues)?.value
        if (headVal == null && brakeVal == null) {
            val textSize = (rect.width() * 0.20f).coerceIn(14f * surfaceDensity, 44f * surfaceDensity).coerceAtMost(rect.height() * 0.34f)
            GaugeDrawing.drawReadout(
                canvas, rect.exactCenterX(), rect.exactCenterY().toFloat() + rect.height() * 0.03f, textSize,
                tile.label, "--", maxWidth = rect.width() * 0.9f, theme = activeTheme,
            )
            return
        }
        val head = (headVal ?: 0.0) > 0.0
        // ponytail: high beam disabled - 0x22BC03 {e:1} turned out to be a parked/stopped flag (set
        // for the whole of a charge stop in the 2026-11-08 capture). Restore once a controlled
        // high-beam toggle capture identifies the real bit.
        val high = false
        val brake = (brakeVal ?: 0.0) > 0.0

        val headingSize = (rect.height() * 0.1f).coerceAtMost(rect.width() * 0.1f)
        val headingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeTheme.headingColor
            textAlign = Paint.Align.CENTER
            textSize = headingSize
            typeface = activeTheme.labelTypeface
        }
        canvas.drawText(tile.label, rect.exactCenterX(), rect.top + headingSize * 1.4f, headingPaint)

        // The light boxes ran flush to the card's left/right/bottom edges with zero margin,
        // looking oversized next to every other tile's natural text padding - insetting them
        // here matches that same breathing room.
        val hPad = rect.width() * 0.1f
        val bodyLeft = (rect.left + hPad).toInt()
        val bodyRight = (rect.right - hPad).toInt()
        val bodyTop = rect.top + headingSize * 2f
        val bodyBottom = rect.bottom - rect.height() * 0.06f
        val bodyHeight = bodyBottom - bodyTop
        val halfGap = bodyHeight * 0.08f
        val halfHeight = (bodyHeight - halfGap) / 2f

        val headlightHalf = Rect(bodyLeft, bodyTop.toInt(), bodyRight, (bodyTop + halfHeight).toInt())
        val taillightHalf = Rect(bodyLeft, (bodyTop + halfHeight + halfGap).toInt(), bodyRight, bodyBottom.toInt())

        drawHeadlightPair(canvas, headlightHalf, head, high)
        drawTaillightPair(canvas, taillightHalf, brake)
    }

    /** Two side-by-side lights, each itself split bottom (low beam, white when on) / top (high beam, blue when on). */
    private fun drawHeadlightPair(canvas: Canvas, rect: Rect, head: Boolean, high: Boolean) {
        val bottomColor = if (head) Color.WHITE else Color.BLACK
        val topColor = if (high) Color.rgb(0x40, 0x90, 0xFF) else Color.BLACK
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        forEachLightSlot(rect) { lightRect ->
            val segGap = lightRect.height() * 0.08f
            val segHeight = (lightRect.height() - segGap) / 2f
            val topSeg = RectF(lightRect.left, lightRect.top, lightRect.right, lightRect.top + segHeight)
            val bottomSeg = RectF(lightRect.left, lightRect.top + segHeight + segGap, lightRect.right, lightRect.bottom)
            val radius = minOf(lightRect.width(), segHeight) * 0.18f
            canvas.drawRoundRect(topSeg, radius, radius, paint.apply { color = topColor })
            canvas.drawRoundRect(bottomSeg, radius, radius, paint.apply { color = bottomColor })
        }
    }

    /** Two side-by-side lights, solid red when the brake lights are on, otherwise unlit. */
    private fun drawTaillightPair(canvas: Canvas, rect: Rect, brake: Boolean) {
        val color = if (brake) Color.rgb(0xDC, 0x28, 0x28) else Color.BLACK
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }

        forEachLightSlot(rect) { lightRect ->
            val radius = minOf(lightRect.width(), lightRect.height()) * 0.18f
            canvas.drawRoundRect(lightRect, radius, radius, paint)
        }
    }

    /** Splits [rect] into a left and right light slot with a margin between them. */
    private fun forEachLightSlot(rect: Rect, draw: (RectF) -> Unit) {
        val pairGap = rect.width() * 0.1f
        val lightW = (rect.width() - pairGap) / 2f
        draw(RectF(rect.left.toFloat(), rect.top.toFloat(), rect.left + lightW, rect.bottom.toFloat()))
        draw(RectF(rect.left + lightW + pairGap, rect.top.toFloat(), rect.right.toFloat(), rect.bottom.toFloat()))
    }

    private fun handleDiagnosticsHeroClick() {
        // The canvas hero is tappable too - no scan/clear without an adapter (F13 hides the button).
        if (connectionState !is ObdConnectionState.Connected) return
        when (val state = dtcScanState) {
            is DtcScanState.Idle -> {
                DebugFileLogger.i(TAG, "Diagnostics hero clicked -> startDtcScan()")
                container.pollingEngine.startDtcScan()
            }
            is DtcScanState.Completed -> {
                if (state.result.codes.isNotEmpty()) {
                    val canClear = isSafeToClearDtcs()
                    val now = System.currentTimeMillis()
                    DebugFileLogger.i(TAG, "Diagnostics clear clicked: canClear=$canClear armed=${now < clearDtcArmedUntilMillis}")
                    when {
                        !canClear -> return
                        // Clearing wipes every ECU's codes and freeze frames - one accidental tap
                        // on a car touchscreen must not do it, so the first tap only arms it.
                        now >= clearDtcArmedUntilMillis -> {
                            clearDtcArmedUntilMillis = now + CLEAR_DTC_CONFIRM_WINDOW_MS
                            redraw()
                        }
                        else -> {
                            clearDtcArmedUntilMillis = 0L
                            container.pollingEngine.clearDtc(isCarParkedOrStopped = true)
                        }
                    }
                } else {
                    DebugFileLogger.i(TAG, "Diagnostics clean hero clicked -> re-scan")
                    container.pollingEngine.startDtcScan()
                }
            }
            is DtcScanState.Error -> {
                DebugFileLogger.i(TAG, "Diagnostics error clicked -> retry scan")
                container.pollingEngine.startDtcScan()
            }
            is DtcScanState.Scanning, is DtcScanState.Clearing -> {
                // In progress
            }
        }
    }

    /**
     * Fail-closed: clearing needs a known speed at/near zero, and Park when the preset has a gear
     * PID. The diagnostics tile subscribes both via extraNeedles so they're live on its page.
     */
    private fun isSafeToClearDtcs(): Boolean {
        val speed = findValue(latestValues, SPEED_PID_NAMES)?.value ?: return false
        val gearP = findValue(latestValues, GEAR_P_PID_NAMES)?.value
        return speed <= 1.0 && (gearP == null || gearP > 0.5)
    }

    private fun formatGaugeValue(raw: DecodedValue?, showUnits: Boolean, decimals: Int): String {
        val value = raw?.inUnits(unitPrefs)
        if (value?.value == null) return "--"
        if (value.unit.equals("REGEN", ignoreCase = true)) return "REGEN"
        val num = if (decimals == 0) "${value.value.toInt()}" else String.format(Locale.US, "%.${decimals}f", value.value)
        if (value.unit == GaugeDrawing.ON_OFF_UNIT) return GaugeDrawing.formatValue(value.value, value.unit)
        return if (showUnits && value.unit.isNotBlank()) "$num ${value.unit}" else num
    }

    /** Nearby chargers as this car sees them: unusable sites hidden, power capped (vehicle profile). */
    private fun chargersForThisCar(): List<EvCharger> =
        container.pollingEngine.vehicleProfile.value.chargerLimits.applyTo(nearbyChargers)

    private fun EvCharger.toStop() = NearbyStop(
        name, address, latitude, longitude, distanceMiles,
        details = listOfNotNull((network ?: address).ifBlank { null }, plugCount.takeIf { it > 0 }?.let { "$it stalls" }),
        pill = if (maxPowerKw > 0) "${maxPowerKw}kW" else "?kW",
        pillColor = kwPillColor(maxPowerKw),
    )

    /** Gas stations that (as far as OpenStreetMap knows) sell what this car burns, nearest first. */
    private fun stationsForThisCar(): List<NearbyStop> {
        val fuel = container.pollingEngine.vehicleProfile.value.fuelType
        return gasStations.filter { it.mayServe(fuel) }.map { station ->
            val sure = station.surelyServes(fuel)
            val label = if (fuel == VehicleProfile.FuelType.DIESEL) "Diesel" else "Gas"
            NearbyStop(
                station.name, station.address, station.latitude, station.longitude, station.distanceMiles,
                details = listOfNotNull(
                    station.address.ifBlank { null },
                    station.fuels.filter { it != GasStation.Fuel.OTHER }.joinToString("/") { it.label }.ifEmpty { null },
                ),
                // Diesel isn't sold everywhere, so say when the map doesn't confirm it.
                pill = if (sure || fuel == VehicleProfile.FuelType.GASOLINE) label else "$label?",
                pillColor = if (sure) Color.rgb(60, 200, 100) else Color.rgb(180, 185, 195),
            )
        }
    }

    private fun isSocHeroTile(tile: TileDef): Boolean {
        if (tile.id == "state_of_charge" || tile.id == "soc") return true
        if (tile.id.startsWith("state_of_charge") && tile.id != "state_of_charge_charging") return true
        return tile.values.any { v ->
            v.pidNames.any { it.contains("State of Charge", ignoreCase = true) || it.equals("SOC", ignoreCase = true) } &&
                tile.id != "state_of_charge_charging"
        }
    }

    private fun handleStopListClick(x: Int, y: Int): Boolean {
        val hit = synchronized(stopHitBoxes) { stopHitBoxes.firstOrNull { it.first.contains(x, y) } } ?: return false
        navigateTo(hit.second)
        return true
    }

    /**
     * Has the planner post its in-car alert; tapping that opens the planner's car app (trip view
     * during a trip, "Where to?" otherwise). startCarApp can't do it: Android Auto rejects an
     * explicit component for another app ("Explicitly starting a separate app is not supported").
     */
    private fun openPlannerTrip() {
        val sent = container.routePlannerRepository.requestOpenTrip()
        DebugFileLogger.i(TAG, "openPlannerTrip -> requestOpenTrip sent=$sent")
    }

    private fun navigateTo(stop: NearbyStop) {
        DebugFileLogger.i(TAG, "navigateTo -> ${stop.name} at (${stop.latitude}, ${stop.longitude})")
        val label = listOf(stop.name, stop.address).filter { it.isNotBlank() }.joinToString(", ")
        val geoUri = Uri.parse("geo:${stop.latitude},${stop.longitude}?q=${Uri.encode(label)}")
        val navIntent = Intent(CarContext.ACTION_NAVIGATE, geoUri)
        try {
            carContext.startCarApp(navIntent)
        } catch (e: Exception) {
            DebugFileLogger.e(TAG, "navigateTo failed to start navigation: ${e.message}")
        }
    }

    private fun drawSocChargersHero(canvas: Canvas, inner: Rect, tile: TileDef) {
        synchronized(stopHitBoxes) { stopHitBoxes.clear() }

        val totalH = inner.height().toFloat()
        val totalW = inner.width().toFloat()

        val value = tile.values.firstOrNull()?.resolve(latestValues)
        val currentSoc = value?.value

        // The "nearby_chargers" tile is the list alone (SoC has its own tile on that page); any
        // other SoC tile promoted to hero gets the SoC dial on top (~36% of card height).
        val dividerY = if (tile.id == "nearby_chargers") {
            inner.top.toFloat()
        } else {
            val dialH = (totalH * 0.55f).toInt()
            val dialRect = Rect(inner.left, inner.top, inner.right, inner.top + dialH)
            val gauge = tile.gaugeRange ?: (0.0..100.0)
            val fraction = currentSoc?.let { v -> ((v - gauge.start) / (gauge.endInclusive - gauge.start)).coerceIn(0.0, 1.0) }
            val radius = minOf(dialRect.width(), dialRect.height()) * 0.38f
            val arrival = socDialArrival(gauge)
            GaugeDrawing.drawBigGauge(
                canvas, dialRect.exactCenterX(), dialRect.exactCenterY(), radius, fraction,
                valueText = formatGaugeValue(value, tile.showUnits, 0),
                subText = arrival?.text,
                subColor = arrival?.color ?: activeTheme.textSecondaryColor,
                label = tile.label,
                ringColor = { frac -> tile.gaugeColorRules?.resolve(currentSoc, latestValues) ?: activeTheme.resolveGaugeColor(frac) },
                theme = activeTheme,
                markerFraction = arrival?.fraction,
            )
            val y = inner.top + dialH + 2f
            val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = activeTheme.cardBorderColor ?: Color.argb(40, 255, 255, 255)
                strokeWidth = 2f
            }
            canvas.drawLine(inner.left + totalW * 0.05f, y, inner.right - totalW * 0.05f, y, dividerPaint)
            y
        }

        // Lower section: Nearby EV Chargers List
        val filterResult = EvChargerRepository.filterChargers(
            chargers = chargersForThisCar(),
            currentSocPercent = currentSoc,
            socThresholdPercent = socFastChargeThresholdPercent,
            minPowerKw = minFastChargePowerKw,
            limit = if (tile.id == "nearby_chargers") 3 else 1
        )

        val contentTop = dividerY + 8f
        val headerH = (totalH * 0.08f).coerceIn(28f, 40f)

        // Header Title
        val headerTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (filterResult.isSmartFilterActive) Color.rgb(255, 179, 0) else activeTheme.headingColor
            textSize = (headerH * 0.62f).coerceIn(14f, 24f)
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.LEFT
        }

        val headerLeft = inner.left + totalW * 0.04f
        val headerY = contentTop + headerH * 0.65f
        val boltPrefix = if (filterResult.isSmartFilterActive) "⚡ " else "⚡ "
        val headerText = "$boltPrefix${filterResult.title}"
        canvas.drawText(headerText, headerLeft, headerY, headerTitlePaint)
        val headerRight = headerLeft + headerTitlePaint.measureText(headerText)

        val tripPkt = routeTripPacket
        if (tripPkt?.hasActiveTrip == true && !tripPkt.projectedArrivalSocPercent.isNaN()) {
            val arriveSoc = tripPkt.projectedArrivalSocPercent.toInt()
            val diff = if (!tripPkt.plannedArrivalSocPercent.isNaN()) (tripPkt.projectedArrivalSocPercent - tripPkt.plannedArrivalSocPercent).roundToInt() else 0
            val vsPlan = when { diff == 0 -> "on plan"; diff > 0 -> "+$diff%"; else -> "$diff%" }
            val arrivalText = "Arrive ~$arriveSoc% ($vsPlan)"
            val arrivalPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = arrivalSocColor(arriveSoc)
                textSize = (headerH * 0.50f).coerceIn(12f, 20f)
                typeface = Typeface.DEFAULT_BOLD
                textAlign = Paint.Align.RIGHT
            }
            val arrLeft = inner.right - totalW * 0.04f - arrivalPaint.measureText(arrivalText)
            if (arrLeft > headerRight + 12f) canvas.drawText(arrivalText, inner.right - totalW * 0.04f, headerY, arrivalPaint)
        } else if (filterResult.subtitle != null) {
            val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(255, 196, 64)
                textSize = (headerH * 0.45f).coerceIn(12f, 18f)
                typeface = Typeface.DEFAULT
                textAlign = Paint.Align.RIGHT
            }
            // Only when it fits beside the title - the title is already amber while auto-filtering.
            val subLeft = inner.right - totalW * 0.04f - subPaint.measureText(filterResult.subtitle)
            if (subLeft > headerRight + 12f) canvas.drawText(filterResult.subtitle, inner.right - totalW * 0.04f, headerY, subPaint)
        }

        // Charger items
        val listTop = contentTop + headerH
        val availableListH = inner.bottom - listTop - 8f
        val msg = if (filterResult.isSmartFilterActive) {
            "No DC fast chargers (≥${minFastChargePowerKw} kW) nearby"
        } else {
            "Searching for nearby EV chargers..."
        }
        drawStopList(canvas, inner, listTop, availableListH, filterResult.chargers.map { it.toStop() }, msg)
    }

    private fun drawGasStationsHero(canvas: Canvas, inner: Rect) {
        synchronized(stopHitBoxes) { stopHitBoxes.clear() }
        val profile = container.pollingEngine.vehicleProfile.value
        val stops = stationsForThisCar()
        val fuelPct = findValue(latestValues, profile.roles.fuelLevel)?.value
        val isLow = fuelPct != null && fuelPct <= profile.lowFuelThresholdPct
        val totalH = inner.height().toFloat()
        val totalW = inner.width().toFloat()

        val headerH = (totalH * 0.08f).coerceIn(28f, 40f)
        val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isLow) Color.rgb(255, 179, 0) else activeTheme.headingColor
            textSize = (headerH * 0.62f).coerceIn(14f, 24f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val header = if (isLow) "LOW FUEL · GAS STATIONS" else "NEARBY GAS STATIONS"
        canvas.drawText(ellipsize(headerPaint, header, totalW * 0.92f), inner.left + totalW * 0.04f, inner.top + 8f + headerH * 0.65f, headerPaint)

        // OpenStreetMap's license asks for this credit wherever its data is shown.
        val creditPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeTheme.textSecondaryColor
            textSize = 12f * surfaceDensity
            textAlign = Paint.Align.CENTER
        }
        val creditY = inner.bottom - 6f * surfaceDensity
        canvas.drawText(ellipsize(creditPaint, OSM_CREDIT, totalW * 0.94f), inner.exactCenterX(), creditY, creditPaint)

        val listTop = inner.top + 8f + headerH
        val listH = creditY - creditPaint.textSize - 6f - listTop
        val msg = if (gasLookupFailed) "Couldn't reach the gas station service - will retry" else "Searching for nearby gas stations..."
        drawStopList(canvas, inner, listTop, listH, stops.take(3), msg)
    }

    /** Station rows with a badge and a NAV button; every row is a tap target (see [stopHitBoxes]). */
    private fun drawStopList(canvas: Canvas, inner: Rect, listTop: Float, availableListH: Float, stops: List<NearbyStop>, emptyMessage: String) {
        val totalH = inner.height().toFloat()
        val totalW = inner.width().toFloat()
        if (stops.isEmpty()) {
            val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = activeTheme.textSecondaryColor
                textSize = (totalH * 0.038f).coerceIn(12f, 18f)
                typeface = activeTheme.labelTypeface
                textAlign = Paint.Align.CENTER
            }
            canvas.drawText(ellipsize(emptyPaint, emptyMessage, totalW * 0.94f), inner.exactCenterX(), listTop + availableListH * 0.4f, emptyPaint)
            return
        }

        // Only as many rows as fit at a readable height - the last one used to spill out of the
        // tile when the card's height left less than 3 x 36px for the list.
        val rowGap = 6f
        val minRowH = 48f
        val rowsThatFit = ((availableListH + rowGap) / (minRowH + rowGap)).toInt().coerceAtLeast(1)
        val shownStops = stops.take(rowsThatFit)
        val rowCount = shownStops.size
        val rowH = ((availableListH - (rowCount - 1) * rowGap) / rowCount).coerceIn(minRowH, 90f)

        val cardBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(45, 255, 255, 255)
            style = Paint.Style.FILL
        }
        val cardBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeTheme.cardBorderColor ?: Color.argb(25, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
        }
        val namePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeTheme.textPrimaryColor
            textSize = (rowH * 0.34f).coerceIn(14f, 28f)
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.LEFT
        }
        val detailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeTheme.textSecondaryColor
            textSize = (rowH * 0.26f).coerceIn(12f, 21f)
            typeface = activeTheme.labelTypeface
            textAlign = Paint.Align.LEFT
        }
        val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = (rowH * 0.28f).coerceIn(12f, 22f)
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        val navBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeTheme.textAccentColor
            style = Paint.Style.FILL
        }
        val navTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = (rowH * 0.28f).coerceIn(12f, 22f)
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }

        shownStops.forEachIndexed { index, stop ->
            val rowTop = listTop + index * (rowH + rowGap)
            val rowRectF = RectF(
                inner.left + totalW * 0.03f,
                rowTop,
                inner.right - totalW * 0.03f,
                rowTop + rowH
            )
            val rowRect = Rect(rowRectF.left.toInt(), rowRectF.top.toInt(), rowRectF.right.toInt(), rowRectF.bottom.toInt())

            synchronized(stopHitBoxes) { stopHitBoxes.add(rowRect to stop) }

            canvas.drawRoundRect(rowRectF, 10f, 10f, cardBgPaint)
            canvas.drawRoundRect(rowRectF, 10f, 10f, cardBorderPaint)

            // Right side: NAV button and badge
            val btnH = rowH * 0.65f
            val btnTop = rowRectF.centerY() - btnH / 2f

            // NAV ➔ button
            val navBtnW = navTextPaint.measureText("NAV ➔") + btnH * 0.5f
            val navBtnRight = rowRectF.right - 8f
            val navBtnLeft = navBtnRight - navBtnW
            val navRectF = RectF(navBtnLeft, btnTop, navBtnRight, btnTop + btnH)
            canvas.drawRoundRect(navRectF, 8f, 8f, navBgPaint)
            val navBaseline = navRectF.centerY() - (navTextPaint.descent() + navTextPaint.ascent()) / 2f
            canvas.drawText("NAV ➔", navRectF.centerX(), navBaseline, navTextPaint)

            // Badge: charging power or fuel
            val pillW = maxOf(pillTextPaint.measureText("350kW"), pillTextPaint.measureText(stop.pill)) + btnH * 0.4f
            val pillRight = navBtnLeft - 6f
            val pillLeft = pillRight - pillW
            val pillRectF = RectF(pillLeft, btnTop, pillRight, btnTop + btnH)

            pillBgPaint.color = stop.pillColor
            canvas.drawRoundRect(pillRectF, 8f, 8f, pillBgPaint)
            val pillBaseline = pillRectF.centerY() - (pillTextPaint.descent() + pillTextPaint.ascent()) / 2f
            canvas.drawText(stop.pill, pillRectF.centerX(), pillBaseline, pillTextPaint)

            // Left side texts
            val textLeft = rowRectF.left + 10f
            val maxTextW = pillLeft - textLeft - 6f

            // Station Name
            val nameText = ellipsize(namePaint, stop.name, maxTextW)
            val nameY = rowRectF.top + rowH * 0.42f
            canvas.drawText(nameText, textLeft, nameY, namePaint)

            // Details: distance, then operator/address and stalls or fuels
            val distText = stop.distanceMiles?.let { val (d, u) = Units.convert(it, "mi", unitPrefs); String.format(Locale.US, "%.1f %s", d, u) } ?: ""
            val detailText = ellipsize(detailPaint, (listOf(distText).filter { it.isNotBlank() } + stop.details).joinToString(" • "), maxTextW)
            val detailY = rowRectF.top + rowH * 0.82f
            canvas.drawText(detailText, textLeft, detailY, detailPaint)
        }
    }

    private fun drawDiagnosticsHero(canvas: Canvas, inner: Rect, tile: TileDef) {
        val headingSize = (inner.height() * 0.08f).coerceIn(16f, 32f)
        val headingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeTheme.headingColor
            textAlign = Paint.Align.CENTER
            textSize = headingSize
            typeface = activeTheme.labelTypeface
        }
        canvas.drawText(tile.label, inner.exactCenterX(), inner.top + headingSize * 1.5f, headingPaint)

        val cx = inner.exactCenterX()
        val topContent = inner.top + headingSize * 2.2f

        when (val state = dtcScanState) {
            is DtcScanState.Idle -> drawDiagnosticsIdle(canvas, inner, cx, topContent)
            is DtcScanState.Scanning -> drawDiagnosticsScanning(canvas, inner, cx, topContent, state)
            is DtcScanState.Clearing -> drawDiagnosticsClearing(canvas, inner, cx, topContent, state)
            is DtcScanState.Completed -> drawDiagnosticsCompleted(canvas, inner, cx, topContent, state)
            is DtcScanState.Error -> drawDiagnosticsError(canvas, inner, cx, topContent, state)
        }
    }

    private fun drawDiagnosticsIdle(canvas: Canvas, inner: Rect, cx: Float, topContent: Float) {
        val connected = connectionState is ObdConnectionState.Connected
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (connected) activeTheme.textPrimaryColor else activeTheme.textSecondaryColor
            textAlign = Paint.Align.CENTER
            textSize = (inner.height() * 0.10f).coerceIn(18f, 40f)
            typeface = activeTheme.valueTypeface ?: Typeface.DEFAULT_BOLD
        }
        val headline = if (connected) "READY TO SCAN" else "Connect adapter to scan"
        canvas.drawText(ellipsize(titlePaint, headline, inner.width() * 0.9f), cx, inner.exactCenterY() - inner.height() * 0.04f, titlePaint)

        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeTheme.textSecondaryColor
            textAlign = Paint.Align.CENTER
            textSize = (inner.height() * 0.055f).coerceIn(12f, 22f)
            typeface = activeTheme.labelTypeface
        }
        val subtitle = if (connected) "Queries all vehicle ECUs" else "OBD-II adapter required"
        canvas.drawText(subtitle, cx, inner.exactCenterY() + inner.height() * 0.06f, subPaint)
    }

    private fun drawDiagnosticsScanning(
        canvas: Canvas,
        inner: Rect,
        cx: Float,
        topContent: Float,
        state: DtcScanState.Scanning,
    ) {
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0x40, 0x90, 0xFF)
            textAlign = Paint.Align.CENTER
            textSize = (inner.height() * 0.10f).coerceIn(20f, 40f)
            typeface = activeTheme.valueTypeface ?: Typeface.DEFAULT_BOLD
        }
        canvas.drawText("SCANNING ECUs...", cx, inner.exactCenterY() - inner.height() * 0.14f, titlePaint)

        val targetName = state.currentEcuName ?: "ECU ${state.currentHeader ?: ""}"
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeTheme.textSecondaryColor
            textAlign = Paint.Align.CENTER
            textSize = (inner.height() * 0.055f).coerceIn(12f, 22f)
            typeface = activeTheme.labelTypeface
        }
        val safeText = GaugeDrawing.shrinkToFit(subPaint, targetName, inner.width() * 0.9f)
        subPaint.textSize = safeText
        canvas.drawText(targetName, cx, inner.exactCenterY() - inner.height() * 0.06f, subPaint)

        val barW = inner.width() * 0.80f
        val barH = (inner.height() * 0.055f).coerceIn(10f, 24f)
        val barY = inner.exactCenterY() + inner.height() * 0.02f
        val trackRect = RectF(cx - barW / 2f, barY, cx + barW / 2f, barY + barH)

        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0x33, 0x33, 0x33)
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(trackRect, barH / 2f, barH / 2f, trackPaint)

        val progressFill = state.progress.coerceIn(0f, 1f)
        if (progressFill > 0f) {
            val fillRect = RectF(trackRect.left, trackRect.top, trackRect.left + barW * progressFill, trackRect.bottom)
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(0x40, 0x90, 0xFF)
                style = Paint.Style.FILL
            }
            canvas.drawRoundRect(fillRect, barH / 2f, barH / 2f, fillPaint)
        }

        val pctPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeTheme.textPrimaryColor
            textAlign = Paint.Align.CENTER
            textSize = (inner.height() * 0.065f).coerceIn(14f, 26f)
            typeface = activeTheme.valueTypeface ?: Typeface.DEFAULT_BOLD
        }
        canvas.drawText("${(progressFill * 100).toInt()}%", cx, barY + barH + inner.height() * 0.08f, pctPaint)
    }

    private fun drawDiagnosticsClearing(
        canvas: Canvas,
        inner: Rect,
        cx: Float,
        topContent: Float,
        state: DtcScanState.Clearing,
    ) {
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0xFF, 0xA0, 0x00)
            textAlign = Paint.Align.CENTER
            textSize = (inner.height() * 0.10f).coerceIn(20f, 40f)
            typeface = activeTheme.valueTypeface ?: Typeface.DEFAULT_BOLD
        }
        canvas.drawText("CLEARING CODES...", cx, inner.exactCenterY() - inner.height() * 0.12f, titlePaint)

        val barW = inner.width() * 0.80f
        val barH = (inner.height() * 0.055f).coerceIn(10f, 24f)
        val barY = inner.exactCenterY()
        val trackRect = RectF(cx - barW / 2f, barY, cx + barW / 2f, barY + barH)

        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0x33, 0x33, 0x33)
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(trackRect, barH / 2f, barH / 2f, trackPaint)

        val progressFill = state.progress.coerceIn(0f, 1f)
        if (progressFill > 0f) {
            val fillRect = RectF(trackRect.left, trackRect.top, trackRect.left + barW * progressFill, trackRect.bottom)
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(0xFF, 0xA0, 0x00)
                style = Paint.Style.FILL
            }
            canvas.drawRoundRect(fillRect, barH / 2f, barH / 2f, fillPaint)
        }

        val notePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeTheme.textSecondaryColor
            textAlign = Paint.Align.CENTER
            textSize = (inner.height() * 0.05f).coerceIn(12f, 20f)
            typeface = activeTheme.labelTypeface
        }
        canvas.drawText("Vehicle must remain in Park", cx, barY + barH + inner.height() * 0.08f, notePaint)
    }

    private fun drawDiagnosticsCompleted(
        canvas: Canvas,
        inner: Rect,
        cx: Float,
        topContent: Float,
        state: DtcScanState.Completed,
    ) {
        if (state.result.isClean) {
            val countPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(0x3C, 0xC8, 0x64)
                textAlign = Paint.Align.CENTER
                textSize = (inner.height() * 0.22f).coerceIn(36f, 96f)
                typeface = activeTheme.valueTypeface ?: Typeface.DEFAULT_BOLD
            }
            canvas.drawText("0 DTCs", cx, inner.exactCenterY() - inner.height() * 0.06f, countPaint)

            val statusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = activeTheme.textPrimaryColor
                textAlign = Paint.Align.CENTER
                textSize = (inner.height() * 0.07f).coerceIn(14f, 28f)
                typeface = Typeface.DEFAULT_BOLD
            }
            canvas.drawText("ALL SYSTEMS CLEAN", cx, inner.exactCenterY() + inner.height() * 0.04f, statusPaint)

            val detailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = activeTheme.textSecondaryColor
                textAlign = Paint.Align.CENTER
                textSize = (inner.height() * 0.05f).coerceIn(12f, 20f)
                typeface = activeTheme.labelTypeface
            }
            canvas.drawText("${state.result.scannedHeaders.size} ECUs Scanned • Clean", cx, inner.exactCenterY() + inner.height() * 0.11f, detailPaint)

            val btnW = inner.width() * 0.70f
            val btnH = (inner.height() * 0.14f).coerceIn(32f, 56f)
            val btnRect = RectF(cx - btnW / 2f, inner.bottom - btnH - inner.height() * 0.06f, cx + btnW / 2f, inner.bottom - inner.height() * 0.06f)
            val btnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(0x2E, 0x7D, 0x32)
                style = Paint.Style.FILL
            }
            canvas.drawRoundRect(btnRect, 14f, 14f, btnPaint)

            val btnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textAlign = Paint.Align.CENTER
                textSize = (btnH * 0.42f).coerceIn(12f, 22f)
                typeface = Typeface.DEFAULT_BOLD
            }
            val baseline = btnRect.centerY() - (btnTextPaint.descent() + btnTextPaint.ascent()) / 2f
            canvas.drawText("TAP TO RE-SCAN", cx, baseline, btnTextPaint)
        } else {
            val countPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(0xFF, 0x52, 0x52)
                textAlign = Paint.Align.CENTER
                textSize = (inner.height() * 0.09f).coerceIn(18f, 36f)
                typeface = Typeface.DEFAULT_BOLD
            }
            val countText = "${state.result.codes.size} DTC FAULT${if (state.result.codes.size > 1) "S" else ""}"
            canvas.drawText(countText, cx, topContent + inner.height() * 0.04f, countPaint)

            val maxDisplay = 3
            val displayCodes = state.result.codes.take(maxDisplay)
            val rowH = (inner.height() * 0.09f).coerceIn(16f, 36f)
            var rowY = topContent + inner.height() * 0.13f

            val codePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textAlign = Paint.Align.LEFT
                textSize = (rowH * 0.65f).coerceIn(12f, 22f)
                typeface = Typeface.DEFAULT_BOLD
            }
            val ecuPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = activeTheme.textSecondaryColor
                textAlign = Paint.Align.LEFT
                textSize = (rowH * 0.50f).coerceIn(10f, 18f)
                typeface = activeTheme.labelTypeface
            }

            val listLeft = inner.left + inner.width() * 0.08f
            val listRight = inner.right - inner.width() * 0.08f
            for (code in displayCodes) {
                canvas.drawText(code.code, listLeft, rowY, codePaint)
                val codeW = codePaint.measureText(code.code)
                val ecuLeft = listLeft + codeW + 16f
                val maxEcuW = (listRight - ecuLeft).coerceAtLeast(20f)
                val ecuLabel = code.ecuName ?: code.header ?: "ECU"
                val adjustedSize = GaugeDrawing.shrinkToFit(ecuPaint, ecuLabel, maxEcuW)
                val prevSize = ecuPaint.textSize
                ecuPaint.textSize = adjustedSize
                canvas.drawText(ecuLabel, ecuLeft, rowY, ecuPaint)
                ecuPaint.textSize = prevSize
                rowY += rowH
            }

            if (state.result.codes.size > maxDisplay) {
                val overflowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = activeTheme.textSecondaryColor
                    textAlign = Paint.Align.CENTER
                    textSize = (rowH * 0.45f).coerceIn(10f, 16f)
                }
                canvas.drawText("+ ${state.result.codes.size - maxDisplay} more faults", cx, rowY, overflowPaint)
            }

            val isMoving = !isSafeToClearDtcs()
            val isArmed = System.currentTimeMillis() < clearDtcArmedUntilMillis

            val btnW = inner.width() * 0.85f
            val btnH = (inner.height() * 0.16f).coerceIn(36f, 64f)
            val btnRect = RectF(cx - btnW / 2f, inner.bottom - btnH - inner.height() * 0.05f, cx + btnW / 2f, inner.bottom - inner.height() * 0.05f)

            val btnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (isMoving) Color.rgb(0x44, 0x44, 0x44) else Color.rgb(0xDC, 0x28, 0x28)
                style = Paint.Style.FILL
            }
            canvas.drawRoundRect(btnRect, 16f, 16f, btnPaint)

            val btnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (isMoving) Color.rgb(0xFF, 0xB3, 0x00) else Color.WHITE
                textAlign = Paint.Align.CENTER
                textSize = (btnH * 0.40f).coerceIn(12f, 24f)
                typeface = Typeface.DEFAULT_BOLD
            }
            val btnLabel = when {
                isMoving -> "PARK CAR TO CLEAR"
                isArmed -> "TAP AGAIN TO CONFIRM"
                else -> "TAP TO CLEAR CODES"
            }
            val baseline = btnRect.centerY() - (btnTextPaint.descent() + btnTextPaint.ascent()) / 2f
            canvas.drawText(btnLabel, cx, baseline, btnTextPaint)
        }
    }

    private fun drawDiagnosticsError(
        canvas: Canvas,
        inner: Rect,
        cx: Float,
        topContent: Float,
        state: DtcScanState.Error,
    ) {
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0xFF, 0x52, 0x52)
            textAlign = Paint.Align.CENTER
            textSize = (inner.height() * 0.10f).coerceIn(18f, 36f)
            typeface = Typeface.DEFAULT_BOLD
        }
        canvas.drawText("SCAN FAILED", cx, inner.exactCenterY() - inner.height() * 0.10f, titlePaint)

        val msgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeTheme.textSecondaryColor
            textAlign = Paint.Align.CENTER
            textSize = (inner.height() * 0.055f).coerceIn(12f, 22f)
            typeface = activeTheme.labelTypeface
        }
        val safeMsg = GaugeDrawing.shrinkToFit(msgPaint, state.message, inner.width() * 0.85f)
        msgPaint.textSize = safeMsg
        canvas.drawText(state.message, cx, inner.exactCenterY() - inner.height() * 0.02f, msgPaint)

        val btnW = inner.width() * 0.75f
        val btnH = (inner.height() * 0.15f).coerceIn(34f, 58f)
        val btnRect = RectF(cx - btnW / 2f, inner.bottom - btnH - inner.height() * 0.08f, cx + btnW / 2f, inner.bottom - inner.height() * 0.08f)
        val btnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0x44, 0x44, 0x44)
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(btnRect, 14f, 14f, btnPaint)

        val btnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            textSize = (btnH * 0.42f).coerceIn(12f, 22f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val baseline = btnRect.centerY() - (btnTextPaint.descent() + btnTextPaint.ascent()) / 2f
        canvas.drawText("TAP TO RETRY", cx, baseline, btnTextPaint)
    }

    private fun drawDiagnosticsSecondary(canvas: Canvas, rect: Rect, tile: TileDef) {
        val headingSize = (rect.height() * 0.13f).coerceAtMost(rect.width() * 0.10f)
        val headingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = activeTheme.headingColor
            textAlign = Paint.Align.CENTER
            textSize = headingSize
            typeface = activeTheme.labelTypeface
        }
        canvas.drawText(tile.label, rect.exactCenterX(), rect.top + headingSize * 1.4f, headingPaint)

        val (readoutText, labelText) = when (val state = dtcScanState) {
            is DtcScanState.Scanning -> "${(state.progress * 100).toInt()}%" to "SCANNING"
            is DtcScanState.Clearing -> "${(state.progress * 100).toInt()}%" to "CLEARING"
            is DtcScanState.Completed -> {
                if (state.result.isClean) "0" to "NO DTCs"
                else "${state.result.codes.size}" to "DTC CODES"
            }
            is DtcScanState.Error -> "ERR" to "DTC ERROR"
            is DtcScanState.Idle -> "--" to "TAP FOR HERO"
        }

        val textSize = (rect.width() * 0.20f).coerceIn(14f, 44f).coerceAtMost(rect.height() * 0.34f)
        GaugeDrawing.drawReadout(
            canvas, rect.exactCenterX(), rect.exactCenterY().toFloat() + rect.height() * 0.03f, textSize,
            labelText, readoutText, maxWidth = rect.width() * 0.9f, theme = activeTheme,
        )
    }

    private fun decimals(value: DecodedValue?): Int = decimals(value?.value, value?.unit)

    /** Efficiency units (mi/kWh, Wh/km, ...) drop the decimal from 10 up so narrow cells can use a bigger size. */
    private fun decimals(value: Double?, unit: String?): Int = when {
        unit.isNullOrBlank() || unit == "%" || unit == "rpm" || unit == "min" -> 0
        unit == "L/100km" -> 1
        unit.contains('/') && value != null && kotlin.math.abs(value) >= 10 -> 0
        else -> 1
    }

    companion object {
        private const val TAG = "DashboardScreen"
        private const val ARRIVAL_ON_PLAN_POINTS = 1.0
        private const val ARRIVAL_FULL_COLOR_POINTS = 10.0
        private val ARRIVAL_ON_PLAN_COLOR = Color.argb(190, 210, 140, 80) // muted orange: on plan, readable but quiet
        private val ARRIVAL_MORE_COLOR = Color.rgb(80, 160, 255) // blue: arriving with more than planned
        private val ARRIVAL_LESS_COLOR = Color.rgb(240, 200, 40) // yellow: arriving with less
        private const val CLEAR_DTC_CONFIRM_WINDOW_MS = 5_000L
        private const val HERO_PANEL_REFRESH_MS = 1_000L
        private const val HERO_CARD_ROW_ONLY_DP = 115
        private const val HERO_CARD_WITH_ACTIONS_DP = 212
        private const val GAS_STATIONS_TILE = "nearby_gas_stations"
        private val STOP_TILES = setOf("nearby_chargers", GAS_STATIONS_TILE)
        private const val OSM_CREDIT = "© OpenStreetMap contributors"
        private val SOC_PID_NAMES = listOf("State of Charge Display", "State of Charge")
        private val SPEED_PID_NAMES = listOf("Real Vehicle Speed", "001_Real Vehicle Speed", "Vehicle Speed", "000_Vehicle Speed")
        private val GEAR_P_PID_NAMES = listOf("001_Gear Position P", "Gear Position P", "GearP")
    }
}
