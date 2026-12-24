package com.evcompanion.core.route

import android.content.Context
import com.evcompanion.core.obd.FakeObdTransport
import com.evcompanion.core.obd.ObdTransport
import com.evcompanion.core.obd.ObdTransportFactory
import com.evcompanion.core.polling.PollingEngine
import com.parkfour.evrouteplanner.ipc.RouteTripPacket
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RoutePlannerRepositoryTest {

    private class TestTransportFactory(private val transport: ObdTransport) : ObdTransportFactory(null) {
        override fun create(key: String): ObdTransport = transport
    }

    private fun createRepository(testScope: TestScope, fakeContext: Context): Pair<RoutePlannerRepository, PollingEngine> {
        val fakeTransport = FakeObdTransport()
        val engine = PollingEngine(TestTransportFactory(fakeTransport), testScope)
        val repo = RoutePlannerRepository(fakeContext, engine, testScope, autoStart = false)
        return repo to engine
    }

    @Test
    fun `initial state has null packet and unbound status`() = runTest {
        val dummyContext = object : android.content.ContextWrapper(null) {}
        val (repo, _) = createRepository(this, dummyContext)

        assertNull(repo.tripPacket.value)
        assertFalse(repo.isBound.value)
    }

    @Test
    fun `onPacketReceived publishes external values into polling engine for active trip`() = runTest {
        val dummyContext = object : android.content.ContextWrapper(null) {}
        val (repo, engine) = createRepository(this, dummyContext)

        val packet = RouteTripPacket(
            timestampMs = 1000L,
            hasActiveTrip = true,
            destinationName = "Supercharger Chicago",
            distanceToDestinationMeters = 85200.0,
            durationToDestinationSeconds = 3600L,
            etaDestinationEpochMs = 1000L + 3600_000L,
            projectedArrivalSocPercent = 18.5f,
            plannedArrivalSocPercent = 20.0f,
            expectedEfficiencyWhPerKm = 162.0f,
            actualEfficiencyWhPerKm = 158.0f,
            nextStopName = "Electrify America - South Bend",
            distanceToNextStopMeters = 32000.0,
            durationToNextStopSeconds = 1200L,
            etaNextStopEpochMs = 1000L + 1200_000L,
            nextStopTargetSocPercent = 80.0f,
            nextStopChargeDurationSeconds = 1500L,
            nextStopStallsAvailable = 6,
            nextStopStallsTotal = 8,
            tripStatsTitle = "Since Home",
            tripStatsDistanceKm = 145.2,
            tripStatsNetKwh = 24.3,
            tripStatsEfficiencyWhPerKm = 167.3,
            hasRerouteProposal = true,
            rerouteAlertTitle = "Faster Route Available (-12 min)",
            rerouteProposedStopName = "Supercharger Rolling Prairie",
            rerouteProjectedArrivalSocPercent = 22.0f,
            conditionsAhead = "Headwind 15 km/h · Wet road",
        )

        repo.onPacketReceived(packet)

        // Verify repository state
        assertEquals(packet, repo.tripPacket.value)
        assertEquals("Supercharger Chicago", repo.tripPacket.value?.destinationName)
        assertEquals(6, repo.tripPacket.value?.nextStopStallsAvailable)
        assertEquals(8, repo.tripPacket.value?.nextStopStallsTotal)
        assertTrue(repo.tripPacket.value?.hasRerouteProposal == true)
        assertEquals("Faster Route Available (-12 min)", repo.tripPacket.value?.rerouteAlertTitle)
        assertEquals("Supercharger Rolling Prairie", repo.tripPacket.value?.rerouteProposedStopName)

        // Verify values injected into polling engine
        val latest = engine.values.value
        assertEquals(162.0, latest["Expected Efficiency"]?.value ?: 0.0, 0.001)
        assertEquals("Wh/km", latest["Expected Efficiency"]?.unit)

        assertEquals(158.0, latest["Actual Efficiency"]?.value ?: 0.0, 0.001)
        assertEquals("Wh/km", latest["Actual Efficiency"]?.unit)

        assertEquals(18.5, latest["Projected Arrival SoC"]?.value ?: 0.0, 0.001)
        assertEquals("%", latest["Projected Arrival SoC"]?.unit)

        assertEquals(20.0, latest["Planned Arrival SoC"]?.value ?: 0.0, 0.001)
        assertEquals("%", latest["Planned Arrival SoC"]?.unit)

        assertEquals(85.2, latest["Distance to Destination"]?.value ?: 0.0, 0.001)
        assertEquals("km", latest["Distance to Destination"]?.unit)

        assertEquals(145.2, latest["Since Home Distance"]?.value ?: 0.0, 0.001)
        assertEquals("km", latest["Since Home Distance"]?.unit)

        assertEquals(24.3, latest["Since Home Net Energy"]?.value ?: 0.0, 0.001)
        assertEquals("kWh", latest["Since Home Net Energy"]?.unit)

        assertEquals(167.3, latest["Since Home Efficiency"]?.value ?: 0.0, 0.001)
        assertEquals("Wh/km", latest["Since Home Efficiency"]?.unit)
    }

    @Test
    fun `onPacketReceived without active trip only publishes trip stats`() = runTest {
        val dummyContext = object : android.content.ContextWrapper(null) {}
        val (repo, engine) = createRepository(this, dummyContext)

        val packet = RouteTripPacket(
            timestampMs = 2000L,
            hasActiveTrip = false,
            tripStatsDistanceKm = 42.0,
            tripStatsNetKwh = 7.1,
            tripStatsEfficiencyWhPerKm = 169.0,
        )

        repo.onPacketReceived(packet)

        val latest = engine.values.value
        // Active trip keys should not be present
        assertNull(latest["Expected Efficiency"])
        assertNull(latest["Projected Arrival SoC"])
        assertNull(latest["Distance to Destination"])

        // Trip stats should still be present
        assertEquals(42.0, latest["Since Home Distance"]?.value ?: 0.0, 0.001)
        assertEquals(7.1, latest["Since Home Net Energy"]?.value ?: 0.0, 0.001)
        assertEquals(169.0, latest["Since Home Efficiency"]?.value ?: 0.0, 0.001)
    }

    @Test
    fun `without a planner it waits for an install instead of polling`() = runTest {
        var bindCalls = 0
        var receivers = 0
        val context = object : android.content.ContextWrapper(null) {
            override fun bindService(service: android.content.Intent, conn: android.content.ServiceConnection, flags: Int): Boolean {
                bindCalls++
                return false
            }
            override fun unbindService(conn: android.content.ServiceConnection) {}
            override fun registerReceiver(r: android.content.BroadcastReceiver?, f: android.content.IntentFilter): android.content.Intent? {
                receivers++
                return null
            }
            override fun unregisterReceiver(r: android.content.BroadcastReceiver) {}
        }
        val (repo, _) = createRepository(this, context)
        val onePass = RoutePlannerRepository.CANDIDATE_PACKAGES.size

        repo.connect()
        testScheduler.advanceTimeBy(60_000L)
        assertEquals("no retries while nothing is installed", onePass, bindCalls)
        assertEquals(1, receivers)

        repo.onPackageChanged("com.example.unrelated")
        assertEquals(onePass, bindCalls)

        repo.onPackageChanged("com.parkfour.evrouteplanner.debug")
        assertEquals("a planner install triggers a fresh attempt", 2 * onePass, bindCalls)
        assertEquals("receiver is registered only once", 1, receivers)
        repo.disconnect()
    }

    @Test
    fun `disconnect clears external values from polling engine`() = runTest {
        val dummyContext = object : android.content.ContextWrapper(null) {}
        val (repo, engine) = createRepository(this, dummyContext)

        val packet = RouteTripPacket(
            timestampMs = 3000L,
            hasActiveTrip = true,
            expectedEfficiencyWhPerKm = 155.0f,
            distanceToDestinationMeters = 50000.0,
            projectedArrivalSocPercent = 45.0f,
            tripStatsDistanceKm = 10.0,
            tripStatsNetKwh = 1.5,
            tripStatsEfficiencyWhPerKm = 150.0,
        )

        repo.onPacketReceived(packet)
        assertNotNull(engine.values.value["Expected Efficiency"])

        repo.disconnect()

        assertNull(engine.values.value["Expected Efficiency"])
        assertNull(engine.values.value["Since Home Distance"])
        assertFalse(repo.isBound.value)
    }

    @Test
    fun `stale trip is dropped when no fresh snapshot arrives`() = runTest {
        val (repo, engine) = createRepository(this, object : android.content.ContextWrapper(null) {})
        repo.onPacketReceived(RouteTripPacket(timestampMs = 1_000L, hasActiveTrip = true, distanceToDestinationMeters = 5000.0))

        repo.checkStale(1_000L + RoutePlannerRepository.STALE_THRESHOLD_MS)
        assertNotNull(repo.tripPacket.value)

        repo.checkStale(1_001L + RoutePlannerRepository.STALE_THRESHOLD_MS)
        assertNull(repo.tripPacket.value)
        assertNull(engine.values.value["Distance to Destination"])
    }

    @Test
    fun `route planner values are not echoed back as sensor values`() = runTest {
        val (repo, engine) = createRepository(this, object : android.content.ContextWrapper(null) {})
        repo.onPacketReceived(RouteTripPacket(timestampMs = 1_000L, tripStatsDistanceKm = 10.0))

        assertNotNull(engine.values.value["Since Home Distance"])
        assertTrue(engine.sensorValues().isEmpty())
    }

    private val ended = 1_000_000_000L
    private fun arrived(version: Int = 2, active: Boolean = false) = RouteTripPacket(
        timestampMs = ended + 5_000L, packetVersion = version, hasActiveTrip = active,
        lastTripEndedEpochMs = ended, lastTripDestinationName = "Home",
    )

    @Test
    fun `v2 packet without an active trip and a recent end is just arrived`() {
        assertTrue(RoutePlannerRepository.hasRecentCompletedTrip(arrived(), ended + 60_000L))
    }

    @Test
    fun `completed trip goes stale after the display window`() {
        val limit = ended + RoutePlannerRepository.COMPLETED_TRIP_SHOW_MS
        assertTrue(RoutePlannerRepository.hasRecentCompletedTrip(arrived(), limit))
        assertFalse(RoutePlannerRepository.hasRecentCompletedTrip(arrived(), limit + 1))
    }

    @Test
    fun `active trip hides the last completed trip`() {
        assertFalse(RoutePlannerRepository.hasRecentCompletedTrip(arrived(active = true), ended + 60_000L))
    }

    @Test
    fun `v1 packet never reads as a completed trip`() {
        // A v1 planner writes no last-trip fields; whatever they read as, version 1 wins.
        assertFalse(RoutePlannerRepository.hasRecentCompletedTrip(arrived(version = 1), ended + 60_000L))
        assertFalse(RoutePlannerRepository.hasRecentCompletedTrip(RouteTripPacket(packetVersion = 1), ended))
    }

    @Test
    fun `v2 packet with no completed trip is not arrived`() {
        assertFalse(RoutePlannerRepository.hasRecentCompletedTrip(RouteTripPacket(timestampMs = ended), ended))
        assertFalse(RoutePlannerRepository.hasRecentCompletedTrip(null, ended))
    }

    @Test
    fun `active packet then inactive packet with a new end time is the arrival`() = runTest {
        val (repo, engine) = createRepository(this, object : android.content.ContextWrapper(null) {})
        val now = ended + 10_000L
        repo.onPacketReceived(RouteTripPacket(timestampMs = ended - 5_000L, hasActiveTrip = true, distanceToDestinationMeters = 100.0))
        assertFalse(RoutePlannerRepository.hasRecentCompletedTrip(repo.tripPacket.value, now))

        repo.onPacketReceived(arrived())
        assertTrue(RoutePlannerRepository.hasRecentCompletedTrip(repo.tripPacket.value, now))
        assertNull("active-trip PIDs are dropped on arrival", engine.values.value["Distance to Destination"])
    }

    @Test
    fun `trip start resets trip efficiency but a mid-trip rebind does not`() = runTest {
        var resets = 0
        val engine = PollingEngine(TestTransportFactory(FakeObdTransport()), this)
        val repo = RoutePlannerRepository(object : android.content.ContextWrapper(null) {}, engine, this, autoStart = false) { resets++ }

        repo.onPacketReceived(RouteTripPacket(timestampMs = 1L, hasActiveTrip = true))
        assertEquals("first packet after binding may be a trip already under way", 0, resets)

        repo.onPacketReceived(RouteTripPacket(timestampMs = 2L, hasActiveTrip = false))
        assertEquals("arrival keeps the numbers for comparison", 0, resets)

        repo.onPacketReceived(RouteTripPacket(timestampMs = 3L, hasActiveTrip = true))
        repo.onPacketReceived(RouteTripPacket(timestampMs = 4L, hasActiveTrip = true))
        assertEquals(1, resets)
    }

    @Test
    fun `a combustion car keeps the route and loses the battery figures`() {
        val trip = RouteTripPacket(
            hasActiveTrip = true, destinationName = "Minneapolis", distanceToDestinationMeters = 5_000.0, etaDestinationEpochMs = 9L,
            projectedArrivalSocPercent = 0f, plannedArrivalSocPercent = 20f, nextStopName = "Stop", nextStopStallsAvailable = 3,
            nextStopChargeDurationSeconds = 600, tripStatsDistanceKm = 12.0, tripStatsNetKwh = 0.0, lastTripArrivalSocPercent = 0f,
        ).withoutBattery()
        assertEquals("Minneapolis", trip.destinationName)
        assertEquals(5_000.0, trip.distanceToDestinationMeters, 0.0)
        assertEquals("Stop", trip.nextStopName)
        assertEquals(12.0, trip.tripStatsDistanceKm, 0.0)
        assertTrue(trip.projectedArrivalSocPercent.isNaN() && trip.plannedArrivalSocPercent.isNaN())
        assertTrue(trip.tripStatsNetKwh.isNaN() && trip.lastTripArrivalSocPercent.isNaN())
        assertEquals(-1, trip.nextStopStallsAvailable)
        assertEquals(0L, trip.nextStopChargeDurationSeconds)
    }
}
