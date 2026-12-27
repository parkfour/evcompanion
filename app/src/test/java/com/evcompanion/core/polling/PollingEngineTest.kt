package com.evcompanion.core.polling

import com.evcompanion.core.obd.FakeObdTransport
import com.evcompanion.core.obd.ObdConnectionState
import com.evcompanion.core.obd.ObdTransport
import com.evcompanion.core.obd.ObdTransportFactory
import com.evcompanion.core.preset.PidRow
import com.evcompanion.core.preset.Preset
import com.evcompanion.core.preset.formula.Formula
import com.evcompanion.core.vehicle.VehicleProfile
import com.evcompanion.core.vehicle.VehicleProfileParser
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PollingEngineTest {

    private fun testPreset(): Preset {
        val rows = listOf(
            PidRow("Battery Power", "Power", "0x220101", "7E4", Formula.parse("a*256+b"), -200.0, 200.0, "kW"),
            PidRow("Motor RPM Front", "RPMF", "0x221001", "7E2", Formula.parse("a*256+b"), 0.0, 10000.0, "rpm"),
            PidRow("Tire Pressure FL", "TPFL", "0x22C00B", "7A0", Formula.parse("a/5"), 0.0, 50.0, "psi"),
            PidRow("Outdoor Temp", "OutTemp", "220100", "7B3", Formula.parse("a-40"), -40.0, 80.0, "C"),
            PidRow("Headlight Status", "Headlight", "0x22BC03", "770", Formula.parse("a"), 0.0, 1.0, ""),
            PidRow("Calculated Power kW", "CalcPower", null, null, Formula.parse("val{Battery Power}*1.0"), -200.0, 200.0, "kW"),
        )
        return Preset("test", "Test Preset", rows)
    }

    private class TestTransportFactory(private val transport: ObdTransport) : ObdTransportFactory(null) {
        override fun create(key: String): ObdTransport = transport
    }

    @Test
    fun `minimumSafeInterval protects slow body ECUs from flooding`() {
        val factory = TestTransportFactory(FakeObdTransport())
        val engine = PollingEngine(factory, TestScope())
        // The limits now live in the bundled IONIQ 5 profile - same values as the old hardcoded ones.
        val json = java.io.File("src/main/assets/vehicles/ioniq5_awd_77kwh.json").readText()
        engine.setVehicleProfile(VehicleProfileParser.parse(json).profile!!)

        assertEquals(5_000L, engine.minimumSafeInterval("7E4", "0x220105")) // BMS aux/SOH, per-PID
        assertEquals(500L, engine.minimumSafeInterval("7E9", "221234"))   // ECU not in profile: default
        assertEquals(25_000L, engine.minimumSafeInterval("7A0", "22C00B")) // TPMS
        assertEquals(30_000L, engine.minimumSafeInterval("730", "22F010")) // Cluster Odometer
        assertEquals(8_000L, engine.minimumSafeInterval("7B3", "220100"))  // Climate FATC
        assertEquals(1_500L, engine.minimumSafeInterval("770", "22BC03"))  // BCM Lights
        assertEquals(1_500L, engine.minimumSafeInterval("7C6", "22B002"))  // IBU Brake Light
        assertEquals(100L, engine.minimumSafeInterval("7E4", "220101"))    // BMS live data
        assertEquals(100L, engine.minimumSafeInterval("7E2", "221001"))    // MCU Motor RPM
    }

    @Test
    fun `polling updates values and evaluates calculated rows`() = runTest {
        val fakeTransport = FakeObdTransport()
        fakeTransport.respondTo("220101", "62 01 01 01 F4") // a=1, b=244 -> 500
        fakeTransport.respondTo("221001", "62 10 01 0B B8") // a=11, b=184 -> 3000

        val factory = TestTransportFactory(fakeTransport)
        val engine = PollingEngine(factory, backgroundScope, timeProvider = { testScheduler.currentTime })

        engine.setActivePreset(testPreset())
        engine.subscribeNames(setOf("Battery Power", "Motor RPM Front", "Calculated Power kW"))

        engine.connect("00:11:22:33:44:55")
        runCurrent()

        val values = engine.values.first { it.containsKey("Battery Power") }
        assertEquals(500.0, values["Battery Power"]?.value ?: 0.0, 0.001)
        assertEquals(500.0, values["Calculated Power kW"]?.value ?: 0.0, 0.001)
        assertEquals(3000.0, values["Motor RPM Front"]?.value ?: 0.0, 0.001)
        engine.disconnect()
    }

    @Test
    fun `calculated rows can use sensor values and each sensor source is kept separately`() = runTest {
        val fakeTransport = FakeObdTransport()
        fakeTransport.respondTo("220101", "62 01 01 01 F4") // 500
        val preset = Preset(
            "sensor", "Sensor",
            listOf(
                PidRow("Battery Power", "Power", "0x220101", "7E4", Formula.parse("a*256+b"), -200.0, 200.0, "kW"),
                PidRow("Power Plus Wind", "PW", null, null, Formula.parse("val{Battery Power}+val{Roof Wind}"), 0.0, 999.0, "kW"),
            ),
        )
        val engine = PollingEngine(TestTransportFactory(fakeTransport), backgroundScope, timeProvider = { testScheduler.currentTime })
        fun dv(name: String, v: Double) = DecodedValue(name, name, com.evcompanion.core.preset.PidCategory.BATTERY, v, "", 0L)
        engine.setExternalValues("roof", mapOf("Roof Wind" to dv("Roof Wind", 7.0)))
        engine.setExternalValues("bm6", mapOf("BM6 Voltage" to dv("BM6 Voltage", 12.6)))

        engine.setActivePreset(preset)
        engine.subscribeNames(setOf("Power Plus Wind"))
        engine.connect("00:11:22:33:44:55")
        runCurrent()

        val values = engine.values.first { it.containsKey("Power Plus Wind") }
        assertEquals(507.0, values["Power Plus Wind"]!!.value, 0.001)
        assertEquals(12.6, values["BM6 Voltage"]!!.value, 0.001)

        engine.setExternalValues("roof", emptyMap()) // one source going away leaves the other alone
        assertTrue("Roof Wind" !in engine.values.value)
        assertEquals(12.6, engine.values.value["BM6 Voltage"]!!.value, 0.001)
        engine.disconnect()
    }

    @Test
    fun `subscribing only to a calculated row still queries its raw dependency`() = runTest {
        val fakeTransport = FakeObdTransport()
        fakeTransport.respondTo("220101", "62 01 01 01 F4") // a=1, b=244 -> 500

        val factory = TestTransportFactory(fakeTransport)
        val engine = PollingEngine(factory, backgroundScope, timeProvider = { testScheduler.currentTime })

        engine.setActivePreset(testPreset())
        // Only the calculated name is subscribed - "Battery Power" (its raw dependency) is not.
        engine.subscribeNames(setOf("Calculated Power kW"))

        engine.connect("00:11:22:33:44:55")
        runCurrent()

        val values = engine.values.first { it.containsKey("Calculated Power kW") }
        assertEquals(500.0, values["Calculated Power kW"]?.value ?: 0.0, 0.001)
        engine.disconnect()
    }

    @Test
    fun `instant efficiency uses Battery Power even when it is a formula row`() = runTest {
        // Same shape as the Ioniq 5 preset: power = current x voltage, not a raw PID.
        val preset = Preset(
            "eff", "Efficiency",
            listOf(
                PidRow("Battery Current", "Amps", "0x220101", "7E4", Formula.parse("a"), -500.0, 500.0, "A"),
                PidRow("Battery DC Voltage", "Volts", "0x220101", "7E4", Formula.parse("b*4"), 0.0, 1000.0, "V"),
                PidRow("Real Vehicle Speed", "Speed", "0x220100", "7B3", Formula.parse("a"), 0.0, 200.0, "mph"),
                PidRow("Battery Power", "kW", "0x220101", "7E4", Formula.parse("val{Battery Current}*val{Battery DC Voltage}/1000"), -270.0, 270.0, "kW"),
            ),
        )
        val fakeTransport = FakeObdTransport()
        fakeTransport.respondTo("220101", "62 01 01 19 64") // 25 A x 400 V = 10 kW
        fakeTransport.respondTo("220100", "62 01 00 32")    // 50 mph

        val engine = PollingEngine(TestTransportFactory(fakeTransport), backgroundScope, timeProvider = { testScheduler.currentTime })
        engine.setActivePreset(preset)
        engine.subscribeNames(setOf("Battery Power", "Real Vehicle Speed"))
        engine.connect("00:11:22:33:44:55")
        runCurrent()

        val values = engine.values.first { it.containsKey("Instant Efficiency") }
        assertEquals(5.0, values["Instant Efficiency"]?.value ?: 0.0, 0.001) // 50 mph / 10 kW
        engine.disconnect()
    }

    @Test
    fun `sticky header batching minimizes ATSH switches between cycles`() = runTest {
        val fakeTransport = FakeObdTransport()
        fakeTransport.respondTo("220101", "62 01 01 00 00")
        fakeTransport.respondTo("221001", "62 10 01 00 00")

        val factory = TestTransportFactory(fakeTransport)
        val engine = PollingEngine(factory, backgroundScope, timeProvider = { testScheduler.currentTime })

        engine.setActivePreset(testPreset())
        // Fast (100ms) ECUs come from the vehicle profile now, not hardcoded headers.
        engine.setVehicleProfile(VehicleProfile(ecus = listOf(VehicleProfile.Ecu("7E4", minIntervalMs = 100), VehicleProfile.Ecu("7E2", minIntervalMs = 100))))
        engine.subscribeNames(setOf("Battery Power", "Motor RPM Front"))

        engine.connect("00:11:22:33:44:55")
        runCurrent()

        val commandsAfterFirst = fakeTransport.sentCommands.toList()
        assertTrue(commandsAfterFirst.contains("220101"))
        assertTrue(commandsAfterFirst.contains("221001"))

        // Asking for the VIN after the first data moved the header; one cycle settles it again.
        advanceTimeBy(PollingEngine.FAST_POLL_INTERVAL_MILLIS + 20)
        runCurrent()

        // Advance by FAST_POLL_INTERVAL_MILLIS so the next fast cycle triggers
        fakeTransport.sentCommands.clear()
        advanceTimeBy(PollingEngine.FAST_POLL_INTERVAL_MILLIS + 20)
        runCurrent()

        // In the second cycle, the first query executed matches the adapter's current header,
        // so only ONE ATSH switch is needed to flip to the second ECU.
        val atshCount = fakeTransport.sentCommands.count { it.startsWith("ATSH") }
        assertEquals(1, atshCount)
        engine.disconnect()
    }

    @Test
    fun `query failure causes error backoff without stalling working queries`() = runTest {
        val fakeTransport = FakeObdTransport()
        // 220101 fails with an error
        fakeTransport.respondTo("220101", "ERROR")
        // 221001 succeeds
        fakeTransport.respondTo("221001", "62 10 01 03 E8") // 1000 rpm

        val factory = TestTransportFactory(fakeTransport)
        val engine = PollingEngine(factory, backgroundScope, timeProvider = { testScheduler.currentTime })

        engine.setActivePreset(testPreset())
        engine.subscribeNames(setOf("Battery Power", "Motor RPM Front"))

        engine.connect("00:11:22:33:44:55")
        runCurrent()

        // Motor RPM Front should still succeed even though Battery Power failed
        val values = engine.values.first { it.containsKey("Motor RPM Front") }
        assertEquals(1000.0, values["Motor RPM Front"]?.value ?: 0.0, 0.001)
        engine.disconnect()
    }

    @Test
    fun `a garbage odometer reading held between polls adds no trip distance`() = runTest {
        // The odometer is polled slower than the rest, so its last value is seen by many cycles.
        val preset = Preset(
            "odo", "Odometer",
            listOf(
                PidRow("Battery Power", "Power", "0x220101", "7E4", Formula.parse("a"), -200.0, 200.0, "kW"),
                PidRow("002_Odometer", "Odo", "0x22B002", "7C6", Formula.parse("a*65536+b*256+c"), 0.0, 16777215.0, "mi"),
            ),
        )
        val transport = FakeObdTransport()
        transport.respondTo("220101", "62 01 01 0A")
        transport.respondTo("22B002", "62 B0 02 00 C0 DA") // 49370
        val engine = PollingEngine(TestTransportFactory(transport), backgroundScope, timeProvider = { testScheduler.currentTime })
        fun trip() = engine.values.value["Trip Distance"]!!.value
        engine.setActivePreset(preset)
        engine.subscribeNames(setOf("Battery Power"))
        engine.subscribeSlowNames(setOf("002_Odometer"))
        engine.connect("00:11:22:33:44:55")
        advanceTimeBy(1_000)
        assertEquals(0.0, trip(), 0.001)

        transport.respondTo("22B002", "62 B0 02 0A 01 0F") // 655631, once
        advanceTimeBy(8_000)
        assertEquals(655631.0, engine.values.value["002_Odometer"]!!.value, 0.001)
        assertEquals(0.0, trip(), 0.001)

        transport.respondTo("22B002", "62 B0 02 00 C0 E4") // 49380: a real gap, repeated by the next poll
        advanceTimeBy(8_000)
        assertEquals(0.0, trip(), 0.001)
        advanceTimeBy(8_000)
        assertEquals(10.0, trip(), 0.001)
        engine.disconnect()
    }

    private class DeadTransport : ObdTransport by FakeObdTransport() {
        var attempts = 0
        override suspend fun connect(deviceAddress: String) {
            attempts++
            throw java.io.IOException("adapter asleep")
        }
    }

    @Test
    fun `connects with nothing subscribed and only keeps polling while in the car`() = runTest {
        val transport = FakeObdTransport()
        transport.respondTo("220101", "62 01 01 01 F4")
        val engine = PollingEngine(TestTransportFactory(transport), backgroundScope, timeProvider = { testScheduler.currentTime })
        fun polls() = transport.sentCommands.count { it == "220101" }
        engine.setActivePreset(testPreset())
        engine.carConnected = true
        engine.connectAsync("00:11:22:33:44:55")
        advanceTimeBy(60_000)

        assertEquals(ObdConnectionState.Connected, engine.connectionState.value)
        assertTrue(!engine.isConnecting)
        assertTrue("polled ${polls()} times", polls() in 7..9) // slow tier: every 8 s

        engine.carConnected = false
        runCurrent()
        val before = polls()
        advanceTimeBy(60_000)
        assertEquals(before, polls())
        engine.disconnect()
    }

    @Test
    fun `connects in the background without a car too`() = runTest {
        val transport = FakeObdTransport()
        transport.respondTo("220101", "62 01 01 01 F4")
        val engine = PollingEngine(TestTransportFactory(transport), backgroundScope, timeProvider = { testScheduler.currentTime })
        engine.setActivePreset(testPreset())
        engine.connectAsync("00:11:22:33:44:55")
        advanceTimeBy(60_000)
        assertEquals(ObdConnectionState.Connected, engine.connectionState.value)
        assertEquals(1, transport.sentCommands.count { it == "220101" })
        engine.disconnect()
    }

    @Test
    fun `gives up on a silent adapter when not connected to a car`() = runTest {
        val transport = DeadTransport()
        val engine = PollingEngine(TestTransportFactory(transport), backgroundScope)
        engine.connectAsync("00:11:22:33:44:55")
        advanceTimeBy(600_000)
        assertEquals(5, transport.attempts)
        assertTrue(engine.connectionState.value is ObdConnectionState.Error)
        assertTrue(!engine.isConnecting)
    }

    @Test
    fun `keeps trying while the car is connected and stops once it is gone`() = runTest {
        val transport = DeadTransport()
        val engine = PollingEngine(TestTransportFactory(transport), backgroundScope)
        engine.carConnected = true
        engine.connectAsync("00:11:22:33:44:55")
        advanceTimeBy(301_000)
        assertEquals(15, transport.attempts) // 5 straight away, then one every 30 s
        assertTrue(engine.isConnecting)

        engine.carConnected = false
        advanceTimeBy(600_000)
        assertEquals(15, transport.attempts)
        assertTrue(!engine.isConnecting)
    }

    @Test
    fun `disconnect stops the retries even while the car is connected`() = runTest {
        val transport = DeadTransport()
        val engine = PollingEngine(TestTransportFactory(transport), backgroundScope)
        engine.carConnected = true
        engine.connectAsync("00:11:22:33:44:55")
        advanceTimeBy(1_000)
        engine.disconnect()
        advanceTimeBy(600_000)
        assertEquals(5, transport.attempts)
        assertEquals(ObdConnectionState.Disconnected, engine.connectionState.value)
    }

    @Test
    fun `tpms response is stale until the sensors report after wake`() {
        fun hex(h: String) = h.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        // Real 22C00B payloads from the 2026-11-09 log: cached at wake, then first fresh report.
        val stale = hex("FFFFFF80D34D010000D44E010000D34E010000D44E010000FF93B893B893B893B8")
        val fresh = hex("FFFFFF80C642010000C641010000C242010000C3420100004193B893B893B893B8")
        assertTrue(PollingEngine.isStaleTpms("22C00B", stale))
        assertTrue(PollingEngine.isStaleTpms("0x22C00B", stale))
        assertEquals(false, PollingEngine.isStaleTpms("22C00B", fresh))
        assertEquals(false, PollingEngine.isStaleTpms("220101", stale))
    }

    @Test
    fun `gas car - an unsupported PID is asked less and less without dropping the link`() = runTest {
        val preset = Preset(
            "gas", "Gas",
            listOf(
                PidRow("Fuel Level", "Fuel", "012F", null, Formula.parse("a*100/255"), 0.0, 100.0, "%"),
                PidRow("Engine Oil Temperature", "Oil", "015C", null, Formula.parse("a-40"), -40.0, 210.0, "C"),
            ),
        )
        val transport = FakeObdTransport()
        transport.respondTo("012F", "41 2F 80")
        val engine = PollingEngine(TestTransportFactory(transport), backgroundScope, timeProvider = { testScheduler.currentTime })
        engine.setVehicleProfile(VehicleProfile(powertrain = VehicleProfile.Powertrain.ICE))
        engine.setActivePreset(preset)
        engine.subscribeSlowNames(setOf("Fuel Level", "Engine Oil Temperature"))
        engine.connect("00:11:22:33:44:55")
        advanceTimeBy(10 * 60_000L)

        assertEquals(1, transport.sentCommands.count { it == "ATZ" })
        val asked = transport.sentCommands.count { it == "015C" }
        assertTrue("asked $asked times", asked in 5..10)
        assertTrue(transport.sentCommands.contains("ATSP0"))
        engine.disconnect()
    }

    /** Hands out a transport per adapter key; keys without one are out of range. */
    private class GarageFactory(private val byKey: Map<String, FakeObdTransport>) : ObdTransportFactory(null) {
        val tried = mutableListOf<String>()
        override fun create(key: String): ObdTransport {
            tried += key
            return byKey[key] ?: DeadTransport()
        }
    }

    @Test
    fun `tries saved adapters in order until one car answers, setting up each car first`() = runTest {
        val gas = Preset("gas", "Gas", listOf(PidRow("Engine RPM", "RPM", "010C", null, Formula.parse("((a<8)+b)/4"), 0.0, 8000.0, "rpm")))
        val van = FakeObdTransport().apply { respondTo("010C", "41 0C 0B B8") }
        val asleep = FakeObdTransport() // in range, but its car says nothing
        val factory = GarageFactory(mapOf("EV2|BLE" to asleep, "VAN|CLASSIC" to van))
        val connected = mutableListOf<String>()
        val setUp = mutableListOf<String>()
        lateinit var engine: PollingEngine
        engine = PollingEngine(
            factory, backgroundScope, timeProvider = { testScheduler.currentTime },
            onConnecting = { key ->
                setUp += key
                val ice = key.startsWith("VAN")
                engine.setVehicleProfile(VehicleProfile(powertrain = if (ice) VehicleProfile.Powertrain.ICE else VehicleProfile.Powertrain.EV))
                engine.setActivePreset(if (ice) gas else testPreset())
            },
            onConnected = { connected += it },
        )
        engine.connectAsync(listOf("EV1|BLE", "EV2|BLE", "VAN|CLASSIC"))
        advanceTimeBy(30_000)

        assertEquals(listOf("EV1|BLE", "EV2|BLE", "VAN|CLASSIC"), factory.tried)
        assertEquals(listOf("VAN|CLASSIC"), connected)
        assertEquals("a car that isn't in range must not replace the current one", listOf("EV2|BLE", "VAN|CLASSIC"), setUp)
        assertEquals("VAN|CLASSIC", engine.adapterKey.value)
        assertEquals("VAN", van.connectedAddress)
        assertTrue("ATSP6" in asleep.sentCommands && "ATSP0" in van.sentCommands)
        assertEquals(750.0, engine.values.value["Engine RPM"]!!.value, 0.001)
        engine.disconnect()
    }

    private class HangingTransport : ObdTransport by FakeObdTransport() {
        override suspend fun connect(deviceAddress: String) = kotlinx.coroutines.awaitCancellation()
    }

    @Test
    fun `an adapter that never finishes connecting only holds up the next one briefly`() = runTest {
        val good = FakeObdTransport().apply { respondTo("220101", "62 01 01 01 F4") }
        val factory = object : ObdTransportFactory(null) {
            override fun create(key: String): ObdTransport = if (key == "A") HangingTransport() else good
        }
        val engine = PollingEngine(factory, backgroundScope, timeProvider = { testScheduler.currentTime })
        engine.setActivePreset(testPreset())
        engine.connectAsync(listOf("A", "B"))
        advanceTimeBy(15_000)
        assertEquals("B", engine.adapterKey.value)
        assertEquals(ObdConnectionState.Connected, engine.connectionState.value)
        engine.disconnect()
    }

    @Test
    fun `a link lost mid-drive is retried on the same adapter before the others`() = runTest {
        val ev = FakeObdTransport().apply { respondTo("220101", "62 01 01 01 F4") }
        val factory = GarageFactory(mapOf("EV|BLE" to ev))
        val engine = PollingEngine(factory, backgroundScope, timeProvider = { testScheduler.currentTime })
        engine.carConnected = true
        engine.setActivePreset(testPreset())
        engine.subscribeNames(setOf("Battery Power"))
        engine.connectAsync(listOf("EV|BLE", "VAN|CLASSIC"))
        advanceTimeBy(5_000)
        factory.tried.clear()

        ev.respondTo("220101", "NO DATA")
        advanceTimeBy(80_000)
        assertEquals(List(5) { "EV|BLE" } + "VAN|CLASSIC", factory.tried.take(6))
        engine.disconnect()
    }

    private suspend fun kotlinx.coroutines.test.TestScope.driveGasCar(vararg replies: Pair<String, String>) =
        driveCar(VehicleProfile(powertrain = VehicleProfile.Powertrain.ICE), *replies)

    private suspend fun kotlinx.coroutines.test.TestScope.driveCar(
        profile: VehicleProfile,
        vararg replies: Pair<String, String>,
    ): Pair<PollingEngine, FakeObdTransport> {
        val rows = com.evcompanion.core.preset.TorquePresetParser
            .parse(java.io.File("src/main/assets/presets/generic_obd2_gas.csv").readText()).rows
        val transport = FakeObdTransport().apply { replies.forEach { (pid, reply) -> respondTo(pid, reply) } }
        val engine = PollingEngine(TestTransportFactory(transport), backgroundScope, timeProvider = { testScheduler.currentTime })
        engine.setVehicleProfile(profile)
        engine.setActivePreset(Preset("gas", "Gas", rows))
        engine.subscribeSlowNames(setOf("000_Fuel Level")) // nothing about economy is on screen
        engine.connect("00:11:22:33:44:55")
        advanceTimeBy(120_000)
        return engine to transport
    }

    @Test
    fun `gas car - trip economy keeps counting off screen, from air flow without a fuel rate`() = runTest {
        // 96 km/h, 20 g/s of air = 6.57 L/h
        val (engine, _) = driveGasCar("010D" to "41 0D 60", "0110" to "41 10 07 D0", "012F" to "41 2F 80")
        val values = engine.values.value
        assertEquals(34.35, values["Instant Fuel Economy"]!!.value, 0.1)
        assertEquals(34.35, values["Trip Fuel Economy"]!!.value, 0.1)
        assertTrue(values["Trip Distance"]!!.value > 1.8)
        assertTrue("Instant Efficiency" !in values)
        engine.disconnect()
    }

    @Test
    fun `gas car - a measured fuel rate is preferred and stops the air flow polling`() = runTest {
        val (engine, transport) = driveGasCar(
            "010D" to "41 0D 60", "0110" to "41 10 07 D0", "015E" to "41 5E 00 C8", "012F" to "41 2F 80", // 10 L/h
        )
        assertEquals(22.58, engine.values.value["Instant Fuel Economy"]!!.value, 0.1)
        assertTrue(transport.sentCommands.count { it == "0110" } <= 1)
        engine.disconnect()
    }

    @Test
    fun `gas car - no fuel data shows no economy`() = runTest {
        val (engine, _) = driveGasCar("010D" to "41 0D 60", "012F" to "41 2F 80")
        assertTrue("Instant Fuel Economy" !in engine.values.value)
        assertTrue("Trip Fuel Economy" !in engine.values.value)
        engine.disconnect()
    }

    @Test
    fun `gas car - fuel used adds up from the fuel rate, or air flow without one, and outlives a trip reset`() = runTest {
        // Two minutes: 10 L/h measured, or 20 g/s of air = 6.57 L/h
        for ((extra, litersPerHour) in listOf(("015E" to "41 5E 00 C8") to 10.0, ("0110" to "41 10 07 D0") to 6.574)) {
            val (engine, _) = driveGasCar("010D" to "41 0D 60", "012F" to "41 2F 80", extra)
            val fuel = engine.fuelReadings.value
            assertEquals(litersPerHour, fuel.litersPerHour!!, 0.01)
            assertEquals(litersPerHour / 96 * 100, fuel.instantLPer100Km!!, 0.1)
            assertEquals(litersPerHour / 30, fuel.cumulativeLiters!!, 0.02)
            engine.resetTripEfficiency()
            advanceTimeBy(30_000)
            assertTrue(engine.fuelReadings.value.cumulativeLiters!! > fuel.cumulativeLiters!!)
            val beforeDisconnect = engine.fuelReadings.value.cumulativeLiters!!
            engine.disconnect()
            assertEquals(beforeDisconnect, engine.fuelReadings.value.cumulativeLiters!!, 0.0)
            assertEquals(null, engine.fuelReadings.value.litersPerHour)
        }
    }

    @Test
    fun `gas car - a fuel rate that stops answering stops counting`() = runTest {
        val (engine, transport) = driveGasCar("010D" to "41 0D 60", "015E" to "41 5E 00 C8", "012F" to "41 2F 80")
        transport.respondTo("015E", "NO DATA")
        advanceTimeBy(20_000)
        val stopped = engine.fuelReadings.value
        assertEquals(null, stopped.litersPerHour)
        advanceTimeBy(60_000)
        assertEquals(stopped.cumulativeLiters!!, engine.fuelReadings.value.cumulativeLiters!!, 0.0)
        engine.disconnect()
    }

    @Test
    fun `hybrid - driving with the engine off burns nothing and counts as electric`() = runTest {
        val (engine, transport) = driveGasCar(
            "010C" to "41 0C 1F 40", "010D" to "41 0D 60", "0110" to "41 10 07 D0", "012F" to "41 2F 80",
        )
        val onEngine = engine.values.value["Trip Fuel Economy"]!!.value
        assertEquals(0.0, engine.values.value["Engine Off Share"]!!.value, 0.0)
        transport.respondTo("010C", "41 0C 00 00")
        transport.respondTo("0110", "NO DATA") // asleep together with the engine
        advanceTimeBy(5_000)
        val used = engine.fuelReadings.value.cumulativeLiters!!
        advanceTimeBy(115_000)
        assertEquals(0.0, engine.fuelReadings.value.litersPerHour!!, 0.0)
        assertEquals(used, engine.fuelReadings.value.cumulativeLiters!!, 0.005)
        assertEquals(onEngine * 2, engine.values.value["Trip Fuel Economy"]!!.value, 2.0)
        assertEquals(50.0, engine.values.value["Engine Off Share"]!!.value, 2.0)
        engine.disconnect()
    }

    @Test
    fun `engine off says nothing about fuel on a car that never reported any`() = runTest {
        val (engine, _) = driveGasCar("010C" to "41 0C 00 00", "010D" to "41 0D 60", "012F" to "41 2F 80")
        assertTrue("Instant Fuel Economy" !in engine.values.value)
        assertTrue("Trip Fuel Economy" !in engine.values.value)
        assertEquals(null, engine.fuelReadings.value.litersPerHour)
        assertEquals(null, engine.fuelReadings.value.cumulativeLiters)
        engine.disconnect()
    }

    @Test
    fun `gas car - PIDs the car leaves out of its list are only tried now and then`() = runTest {
        // Has 0C, 0D and 10 but no fuel rate (5E); nothing is known about 2F.
        val (engine, transport) = driveGasCar(
            "0100" to "41 00 00 19 00 01", "0120" to "41 20 00 02 00 01", "0140" to "41 40 00 00 00 00",
            "010C" to "41 0C 1F 40", "010D" to "41 0D 60", "0110" to "41 10 07 D0", "012F" to "41 2F 80",
        )
        assertEquals(0, transport.sentCommands.count { it == "015E" })
        assertTrue(transport.sentCommands.count { it == "012F" } > 5)
        assertEquals(34.35, engine.values.value["Instant Fuel Economy"]!!.value, 0.1)
        advanceTimeBy(9 * 60_000L)
        assertEquals(2, transport.sentCommands.count { it == "015E" })
        engine.disconnect()
        assertEquals(null, engine.carCheck.value)
    }

    @Test
    fun `a diesel with only air flow has no fuel figures, not even with the engine off`() = runTest {
        val diesel = VehicleProfile(powertrain = VehicleProfile.Powertrain.ICE, fuelType = VehicleProfile.FuelType.DIESEL)
        val (engine, transport) = driveCar(diesel, "010C" to "41 0C 1F 40", "010D" to "41 0D 60", "0110" to "41 10 07 D0", "012F" to "41 2F 80")
        transport.respondTo("010C", "41 0C 00 00") // start-stop
        advanceTimeBy(20_000)
        assertEquals(null, engine.fuelReadings.value.litersPerHour)
        assertEquals(null, engine.fuelReadings.value.cumulativeLiters)
        engine.disconnect()
    }

    @Test
    fun `the VIN is read once data flows, and is blank for a car that keeps it to itself`() = runTest {
        val vinReply = "014\r0:4902014B4D38\r1:54455354544553\r2:54313233343536"
        val (engine, transport) = driveGasCar("010D" to "41 0D 60", "012F" to "41 2F 80", "0902" to vinReply)
        assertEquals("KM8TESTTEST123456", engine.vin.value)
        assertEquals(1, transport.sentCommands.count { it == "0902" })
        assertTrue(transport.sentCommands.indexOf("012F") < transport.sentCommands.indexOf("0902"))
        engine.disconnect()
        assertEquals(null, engine.vin.value)

        val (silent, _) = driveGasCar("010D" to "41 0D 60", "012F" to "41 2F 80")
        assertEquals("", silent.vin.value)
        silent.disconnect()
    }

    @Test
    fun `an EV is not asked what it supports`() = runTest {
        val (engine, transport) = driveCar(VehicleProfile(), "0100" to "41 00 00 18 00 00", "010D" to "41 0D 60", "012F" to "41 2F 80")
        assertTrue("0100" !in transport.sentCommands)
        assertEquals(null, engine.carCheck.value)
        assertTrue(transport.sentCommands.count { it == "012F" } > 5)
        engine.disconnect()
    }
}
