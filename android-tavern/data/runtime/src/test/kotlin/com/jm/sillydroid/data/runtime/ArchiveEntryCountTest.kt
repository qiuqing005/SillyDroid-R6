package com.jm.sillydroid.data.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArchiveEntryCountTest {
    @Test
    fun `accepts positive integral counts and rejects invalid manifest values`() {
        assertEquals(5229, validArchiveEntryCount(5229))
        for (value in listOf(null, 0, -1, 2.5, Double.NaN, Int.MAX_VALUE.toLong() + 1, "5229")) {
            assertNull(validArchiveEntryCount(value))
        }
    }
}
