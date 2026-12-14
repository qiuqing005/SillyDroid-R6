package com.jm.sillydroid.data.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VariantReadinessSourceTest {
    @Test
    fun `recognizes the active android readiness route but not leftover files`() {
        val entry = "await import('./src/server-main.js')"
        val main = "app.get('/_st/ready', readinessHeaders);"
        assertTrue(isVariantReadinessSource(true, entry, main))
        assertFalse(isVariantReadinessSource(false, entry, main))
        assertFalse(isVariantReadinessSource(true, "legacy server", main))
        assertFalse(isVariantReadinessSource(true, entry, "legacy server"))
    }
}
