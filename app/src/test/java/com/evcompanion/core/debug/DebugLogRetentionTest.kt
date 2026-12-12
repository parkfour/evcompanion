package com.evcompanion.core.debug

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DebugLogRetentionTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun `near-empty logs from background wake-ups never push out drive logs`() {
        fun log(name: String, size: Int, age: Long) = tmp.newFile("obd_debug_$name.txt").apply {
            writeBytes(ByteArray(size)); setLastModified(1_000_000_000L - age * 1000)
        }
        repeat(7) { log("drive$it", 50_000, 100L + it) }
        repeat(7) { log("wake$it", 500, it.toLong()) }

        DebugFileLogger.trimOldLogs(tmp.root)

        val left = tmp.root.list()!!.toSet()
        val expected = (0..4).flatMap { listOf("obd_debug_drive$it.txt", "obd_debug_wake$it.txt") }.toSet()
        assertEquals(expected, left)
    }
}
