package io.github.oruviyex18.andmtproto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Turning H2 for media off on a network where it keeps failing. */
class H2TroubleTest {
    private fun at(failed: Int) = ProxyStatus(h2Failed = failed)

    @Test
    fun manyFailedH2RequestsAreNoticed() {
        val d = H2TroubleDetector()
        assertFalse(d.update(at(0), 0))
        assertFalse(d.update(at(4), 60_000))
        assertFalse(d.update(at(9), 90_000))
        assertTrue(d.update(at(12), 120_000))
        assertEquals(12, d.errors)
    }

    @Test
    fun oneDroppedConnectionIsNotTrouble() {
        // All 15 requests on a connection that reset fail in the same poll.
        val d = H2TroubleDetector()
        d.update(at(0), 0)
        assertFalse(d.update(at(15), 2_000))
        // Another burst 10 s later is still the same moment.
        assertFalse(d.update(at(30), 12_000))
        assertFalse(d.update(at(31), 50_000))
        assertTrue("a third moment, 30 s on", d.update(at(32), 80_000))
    }

    @Test
    fun failedSetupsDontCount() {
        // The core falls back to the CF WebSocket after them: no media is lost.
        val d = H2TroubleDetector()
        d.update(ProxyStatus(h2Errors = 0), 0)
        assertFalse(d.update(ProxyStatus(h2Errors = 40, h2Failed = 2), 60_000))
    }

    @Test
    fun onlyTheLastFiveMinutesCount() {
        val d = H2TroubleDetector()
        d.update(at(0), 0)
        d.update(at(6), 120_000)
        // 12 failures in total, but only 6 within the last five minutes.
        assertFalse(d.update(at(12), 420_000))
        // 10 within the window, but seen at two moments only (the one at 2 minutes is out).
        assertFalse(d.update(at(16), 450_000))
        assertTrue(d.update(at(20), 480_000))
        // The failures at 0-2 minutes are out of the window: moments at 7 and 7.5 minutes only.
        val late = H2TroubleDetector()
        late.update(at(0), 0)
        late.update(at(1), 10_000)
        late.update(at(2), 60_000)
        assertFalse(late.update(at(20), 400_000))
    }

    @Test
    fun h2StaysOffOnThatNetworkOnlyForAWhile() {
        val off = H2Off(keepMs = 1000)
        assertFalse(off.on("wifi", 0))
        off.add("wifi", 100)
        assertTrue(off.on("wifi", 500))
        assertFalse("another network", off.on("lte", 500))
        assertFalse("kept long enough", off.on("wifi", 1100))
        off.add("lte", 1200)
        assertFalse("one network at a time", off.on("wifi", 1300))
    }
}
