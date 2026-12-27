package io.github.oruviyex18.andmtproto

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PoolPauseTest {
    @Test
    fun poolWaitsWithTheScreenOffOrNoNetwork() {
        assertFalse(poolPaused(screenPaused = false, networkLost = false))
        assertTrue(poolPaused(screenPaused = true, networkLost = false))
        assertTrue(poolPaused(screenPaused = false, networkLost = true))
        assertTrue(poolPaused(screenPaused = true, networkLost = true))
    }
}
