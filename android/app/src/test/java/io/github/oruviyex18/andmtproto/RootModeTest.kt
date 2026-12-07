package io.github.oruviyex18.andmtproto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RootModeTest {
    private fun probe(bypass: Boolean, tls: Boolean, plain: Boolean) =
        ProxyCore.CfProbe(tls, bypass, plain, tls, bypass, plain)

    @Test
    fun rootModePrefersPlainTlsAndNeverTheBypass() {
        // nfqws makes plain TLS work; the app's bypass on top of it would clash.
        assertEquals(CfChoice(CfTransport.TLS, false), chooseCfTransport(probe(true, true, true), rootMode = true))
        assertEquals(CfChoice(CfTransport.PLAIN, false), chooseCfTransport(probe(true, false, true), rootMode = true))
        assertEquals(CfChoice(null, false), chooseCfTransport(probe(true, false, false), rootMode = true))
        // Without the module nothing changes.
        assertEquals(CfChoice(CfTransport.BYPASS, false), chooseCfTransport(probe(true, true, true)))
    }

    @Test
    fun rootModeDoesNotKeepTheBypass() {
        // Only the set-aside way passes and the bypass is current: without the module
        // it's kept; with it, the check moves off it to what works.
        val aside = setOf(CfTransport.PLAIN)
        assertEquals(
            CfOutcome(CfTransport.BYPASS, false),
            cfCheckOutcome(probe(true, false, true), aside, CfTransport.BYPASS),
        )
        assertEquals(
            CfOutcome(CfTransport.PLAIN, false, takeBack = true),
            cfCheckOutcome(probe(true, false, true), aside, CfTransport.BYPASS, rootMode = true),
        )
        assertEquals(
            CfOutcome(CfTransport.TLS, false),
            cfCheckOutcome(probe(true, true, true), emptySet(), CfTransport.BYPASS, rootMode = true),
        )
    }

    private fun status(state: String = "running", updated: Long = 1_000, module: String = "andmtproto-nfqws") =
        """{"module":"$module","version":"1.12.0-android.8","state":"$state",""" +
            """"strategy":"--dpi-desync=multisplit","updated":$updated}"""

    @Test
    fun aRunningStatusFromThisBootMeansActive() {
        // Written after the phone started (boot at 900): active however old it is, since
        // parse() doesn't look at the time now (deep sleep pauses the service's loop).
        assertEquals(
            RootModule.Status("1.12.0-android.8", "--dpi-desync=multisplit"),
            RootModule.parse(status(updated = 1_000), bootS = 900),
        )
    }

    @Test
    fun aStatusFromBeforeThisBootFailedOrForeignDoesNot() {
        assertNull("written before the last boot", RootModule.parse(status(updated = 1_000), bootS = 5_000))
        assertNull("nfqws failed", RootModule.parse(status(state = "failed"), bootS = 900))
        assertNull("another module", RootModule.parse(status(module = "other"), bootS = 900))
        assertNull("not JSON", RootModule.parse("x", bootS = 900))
        assertNull("no time", RootModule.parse(status(updated = 0), bootS = 0))
    }
}
