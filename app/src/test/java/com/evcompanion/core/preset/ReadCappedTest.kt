package com.evcompanion.core.preset

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.io.StringReader

class ReadCappedTest {
    @Test
    fun `reads a file at exactly the limit`() {
        assertEquals("abcd", StringReader("abcd").readCapped(4))
    }

    @Test(expected = IOException::class)
    fun `rejects a file over the limit`() {
        StringReader("abcde").readCapped(4)
    }
}
