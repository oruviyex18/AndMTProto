package io.github.oruviyex18.andmtproto

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Start on boot" acts once per boot. */
class BootReceiverTest {
    @Test
    fun theFirstDeliveryOfABootStartsTheProxy() {
        assertTrue("never handled", BootReceiver.firstForBoot(Int.MIN_VALUE, 47))
        assertTrue("a new boot", BootReceiver.firstForBoot(46, 47))
    }

    @Test
    fun anotherDeliveryInTheSameBootDoesnt() {
        // HyperOS delivers BOOT_COMPLETED again when a force-stopped app is opened.
        assertFalse(BootReceiver.firstForBoot(47, 47))
    }

    @Test
    fun withoutABootCountEveryDeliveryCounts() {
        assertTrue(BootReceiver.firstForBoot(-1, -1))
    }
}
