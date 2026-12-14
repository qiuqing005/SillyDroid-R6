package com.jm.sillydroid.data.runtime

internal class ReadinessProbeSchedule(originalAttempts: Int) {
    init {
        require(originalAttempts > 0)
    }

    val totalAttempts: Int = originalAttempts + 2

    fun delayAfterAttemptMillis(attempt: Int): Long {
        require(attempt in 0 until totalAttempts)
        return when (attempt) {
            0 -> 200L
            1 -> 300L
            2 -> 500L
            else -> 1_000L
        }
    }
}
