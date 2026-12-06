package io.github.oruviyex18.andmtproto

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TileTapTest {
    @Test
    fun aTapTogglesTheStateWhenNothingIsPending() {
        assertTrue(ProxyTileService.nextStart(running = false, asked = null, askedAt = 0, now = 10_000))
        assertFalse(ProxyTileService.nextStart(running = true, asked = null, askedAt = 0, now = 10_000))
        // The last tap's wish came true: the state decides again.
        assertFalse(ProxyTileService.nextStart(running = true, asked = true, askedAt = 9_000, now = 10_000))
    }

    @Test
    fun aQuickSecondTapTogglesWhatTheFirstAskedFor() {
        // Stop asked, the state still says running: the second tap starts again.
        assertTrue(ProxyTileService.nextStart(running = true, asked = false, askedAt = 9_500, now = 10_000))
        // Start asked, not running yet: the second tap stops.
        assertFalse(ProxyTileService.nextStart(running = false, asked = true, askedAt = 9_500, now = 10_000))
    }

    @Test
    fun anOldWishThatNeverCameTrueIsIgnored() {
        // The start failed long ago: the state decides.
        assertTrue(ProxyTileService.nextStart(running = false, asked = true, askedAt = 0, now = 10_000))
    }

    @Test
    fun theTileShowsAPendingWish() {
        // Stop asked, the old status still says running: the tile shows stopped.
        assertFalse(ProxyTileService.shownRunning(running = true, asked = false, askedAt = 9_500, now = 10_000))
        assertTrue(ProxyTileService.shownRunning(running = true, asked = null, askedAt = 0, now = 10_000))
    }
}
