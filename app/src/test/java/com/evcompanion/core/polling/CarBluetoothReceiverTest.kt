package com.evcompanion.core.polling

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarBluetoothReceiverTest {
    @Test
    fun `car head units wake the app, earbuds and unknown devices don't`() {
        assertTrue(CarBluetoothReceiver.isCarClass(0x0408)) // hands-free: IONIQ 5, Uconnect
        assertTrue(CarBluetoothReceiver.isCarClass(0x0420)) // car audio
        assertFalse(CarBluetoothReceiver.isCarClass(0x0404)) // headset: Pixel Buds
        assertFalse(CarBluetoothReceiver.isCarClass(0x0704)) // watch
        assertFalse(CarBluetoothReceiver.isCarClass(null))
    }
}
