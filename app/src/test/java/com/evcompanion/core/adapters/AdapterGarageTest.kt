package com.evcompanion.core.adapters

import com.evcompanion.core.adapters.AdapterTransport.BLE
import com.evcompanion.core.adapters.AdapterTransport.CLASSIC
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdapterGarageTest {

    /** Goes through the real encoding, as DataStore does. */
    private class FakeStore(initial: StoredAdapters = StoredAdapters()) : AdapterStore {
        override val stored = MutableStateFlow(initial)
        override suspend fun update(change: (StoredAdapters) -> StoredAdapters) = stored.update { old ->
            change(old).let { new -> new.copy(adapters = new.adapters?.let { SavedAdapters.decode(SavedAdapters.encode(it)) }) }
        }
    }

    private class FakeSwitch(var setup: CarSetup = CarSetup("ioniq5_awd_77kwh")) : CarSetupSwitch {
        val applied = mutableListOf<String>()
        override suspend fun current() = setup
        val imported = mutableMapOf<String, String>()
        override suspend fun forPreset(presetId: String) = if (presetId == setup.presetId) setup else CarSetup(presetId, imported[presetId])
        override fun isIce(setup: CarSetup) = setup.presetId.startsWith("generic_obd2")
        override suspend fun apply(setup: CarSetup) {
            applied += setup.presetId
            this.setup = setup
        }
    }

    private var clock = 1_000L
    private val store = FakeStore()
    private val switch = FakeSwitch()
    private fun garage(store: AdapterStore = this.store) = AdapterGarage(store, switch, { BLE }, { clock++ })

    private fun address(i: Int) = "AA:BB:CC:DD:EE:%02d".format(i)
    private fun adapter(i: Int, connectedAt: Long = i.toLong()) =
        SavedAdapter(address(i), CLASSIC, CarSetup("p$i"), lastConnectedAt = connectedAt)

    private suspend fun AdapterGarage.connect(key: String) { connecting(key); connected(key) }

    @Test
    fun `keys carry the transport and leave replay paths alone`() {
        val key = AdapterKey.of(address(1), BLE)
        assertEquals(address(1), AdapterKey.address(key))
        assertEquals(BLE, AdapterKey.transport(key))
        assertNull(AdapterKey.transport("replay:/a|b.txt"))
        assertEquals("replay:/a|b.txt", AdapterKey.address("replay:/a|b.txt"))
    }

    @Test
    fun `ten adapters survive a round trip and an eleventh is refused`() {
        val ten = (1..10).fold(emptyList<SavedAdapter>()) { l, i -> SavedAdapters.put(l, adapter(i))!! }
        val full = ten.map { it.copy(setup = it.setup.copy(profileJson = "{\"a\":\"b|c\"}", dashboardJson = "{}"), label = "Car \"x\"", bluetoothName = "OBDII") }
        assertEquals(full, SavedAdapters.decode(SavedAdapters.encode(full)))
        assertNull(SavedAdapters.put(ten, adapter(11)))
        assertNotNull(SavedAdapters.put(ten, adapter(3).copy(label = "Van")))
        assertNotNull(SavedAdapters.put(ten.drop(1), adapter(11)))
    }

    @Test
    fun `the same address over the other transport is a separate adapter`() {
        val list = SavedAdapters.put(listOf(adapter(1)), adapter(1).copy(transport = BLE))!!
        assertEquals(2, list.size)
    }

    @Test
    fun `broken storage loses only the broken entries`() {
        assertEquals(emptyList<SavedAdapter>(), SavedAdapters.decode("not json"))
        val text = """[{"address":"X"},{"address":"Y","presetId":"p"},7]"""
        assertEquals(listOf("Y"), SavedAdapters.decode(text).map { it.address })
    }

    @Test
    fun `reconnects most recent first, and not at all after a disconnect`() = runTest {
        val garage = garage(FakeStore(StoredAdapters(listOf(adapter(1, 50), adapter(2, 70), adapter(3, 60)))))
        assertEquals(listOf(2, 3, 1).map { AdapterKey.of(address(it), CLASSIC) }, garage.reconnectKeys())
        garage.connect(AdapterKey.of(address(1), CLASSIC))
        assertEquals(AdapterKey.of(address(1), CLASSIC), garage.reconnectKeys().first())
        garage.setPaused(true)
        assertEquals(emptyList<String>(), garage.reconnectKeys())
    }

    @Test
    fun `the adapter from older versions becomes the first saved one, with the setup in use`() = runTest {
        switch.setup = CarSetup("kia_ev9_awd_99kwh", "{\"name\":\"mine\"}", "{\"pages\":[]}")
        val garage = garage(FakeStore(StoredAdapters(legacyAddress = address(1))))
        assertEquals(listOf(AdapterKey.of(address(1), BLE)), garage.reconnectKeys())
        assertEquals(switch.setup, garage.adapters.first().single().setup)
        garage.forget(AdapterKey.of(address(1), BLE)) // stays forgotten: migration runs once
        garage.migrate()
        assertTrue(garage.adapters.first().isEmpty())
    }

    @Test
    fun `connecting switches to that adapter's car and back`() = runTest {
        val garage = garage()
        garage.prepareNew(NewAdapter(address(1), BLE, "Vgate", "Ioniq", "ioniq5_awd_77kwh"))
        garage.connect(AdapterKey.of(address(1), BLE))
        garage.sessionEnded()
        garage.prepareNew(NewAdapter(address(2), CLASSIC, "OBDII", "Pacifica", "generic_obd2_gas"))
        garage.connect(AdapterKey.of(address(2), CLASSIC))
        assertEquals("generic_obd2_gas", switch.setup.presetId)

        garage.connecting(AdapterKey.of(address(1), BLE))
        assertEquals("ioniq5_awd_77kwh", switch.setup.presetId)
        garage.connecting(AdapterKey.of(address(2), CLASSIC))
        assertEquals("generic_obd2_gas", switch.setup.presetId)
        assertEquals(setOf("Ioniq", "Pacifica"), garage.adapters.first().map { it.label }.toSet())
    }

    @Test
    fun `changes while connected belong to that adapter, changes while disconnected to none`() = runTest {
        val garage = garage()
        val key = AdapterKey.of(address(1), BLE)
        garage.prepareNew(NewAdapter(address(1), BLE, null, null, "ioniq5_awd_77kwh"))
        garage.connect(key)
        switch.setup = CarSetup("kia_ev6_awd_77kwh", dashboardJson = "{}")
        garage.setupChanged()
        assertEquals(switch.setup, garage.adapters.first().single().setup)

        garage.sessionEnded()
        switch.setup = CarSetup("generic_obd2_gas") // getting ready for a second car
        garage.setupChanged()
        assertEquals("kia_ev6_awd_77kwh", garage.adapters.first().single().setup.presetId)
        garage.useCurrentSetup(key)
        assertEquals("generic_obd2_gas", garage.adapters.first().single().setup.presetId)
    }

    @Test
    fun `a new adapter that never answers is not saved, and retries keep the user's preset change`() = runTest {
        val garage = garage()
        val key = AdapterKey.of(address(1), CLASSIC)
        garage.prepareNew(NewAdapter(address(1), CLASSIC, null, null, "generic_ev"))
        garage.connecting(key)
        switch.setup = CarSetup("generic_obd2_gas") // wrong guess, corrected while it keeps trying
        garage.setupChanged()
        garage.connecting(key)
        assertTrue(garage.adapters.first().isEmpty())
        garage.connected(key)
        assertEquals("generic_obd2_gas", garage.adapters.first().single().setup.presetId)
    }

    @Test
    fun `a new adapter keeps the profile already imported for its preset`() = runTest {
        val garage = garage()
        switch.imported["user_my_van"] = """{"powertrain":"ice"}"""
        garage.prepareNew(NewAdapter(address(1), CLASSIC, null, null, "user_my_van"))
        garage.connect(AdapterKey.of(address(1), CLASSIC))
        assertEquals("""{"powertrain":"ice"}""", garage.adapters.first().single().setup.profileJson)
    }

    @Test
    fun `with one saved car, changes made at home are kept for it`() = runTest {
        val garage = garage(FakeStore(StoredAdapters(listOf(adapter(1)))))
        switch.setup = CarSetup("p1", dashboardJson = "{}")
        garage.setupChanged()
        garage.connect(AdapterKey.of(address(1), CLASSIC))
        assertEquals("{}", switch.setup.dashboardJson)
    }

    @Test
    fun `with several saved cars, changes made at home change none of them`() = runTest {
        val garage = garage(FakeStore(StoredAdapters(listOf(adapter(1), adapter(2)))))
        switch.setup = CarSetup("p1", dashboardJson = "{}")
        garage.setupChanged()
        assertEquals(listOf(null, null), garage.adapters.first().map { it.setup.dashboardJson })
    }

    @Test
    fun `an eleventh adapter still connects but is not saved`() = runTest {
        val store = FakeStore(StoredAdapters((1..10).map { adapter(it) }))
        val garage = garage(store)
        garage.connect(AdapterKey.of(address(11), CLASSIC))
        assertEquals((1..10).map(::address).toSet(), garage.adapters.first().map { it.address }.toSet())
    }

    @Test
    fun `a replay is never saved or bound`() = runTest {
        val garage = garage()
        garage.connect("replay:/log.txt")
        switch.setup = CarSetup("generic_ev")
        garage.setupChanged()
        assertTrue(garage.adapters.first().isEmpty())
    }

    @Test
    fun `renaming to blank goes back to the default name`() = runTest {
        val garage = garage(FakeStore(StoredAdapters(listOf(adapter(1).copy(label = "Van")))))
        garage.rename(AdapterKey.of(address(1), CLASSIC), "  ")
        assertNull(garage.adapters.first().single().label)
    }
}
