package com.jm.sillydroid.data.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadinessProbeScheduleTest {
    @Test
    fun `first second has fast probes and later probes back off`() {
        val schedule = ReadinessProbeSchedule(300)
        val delays = (0 until schedule.totalAttempts).map(schedule::delayAfterAttemptMillis)

        assertEquals(listOf(200L, 300L, 500L, 1_000L), delays.take(4))
        assertTrue(delays.all { it > 0 })
        assertEquals(300_000L, delays.sum())
        assertEquals(302, schedule.totalAttempts)
    }

    @Test
    fun `shortest configured schedule preserves original wait budget`() {
        val schedule = ReadinessProbeSchedule(1)
        assertEquals(1_000L, (0 until schedule.totalAttempts).sumOf(schedule::delayAfterAttemptMillis))
    }
}
