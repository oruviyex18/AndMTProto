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
    fun aFreshRunningStatusMeansActive() {
        assertEquals(
            RootModule.Status("1.12.0-android.8", "--dpi-desync=multisplit"),
            RootModule.parse(status(), nowS = 1_030),
        )
    }

    @Test
    fun aStaleFailedOrForeignStatusDoesNot() {
        assertNull("the service stopped writing", RootModule.parse(status(), nowS = 1_200))
        assertNull("nfqws failed", RootModule.parse(status(state = "failed"), nowS = 1_000))
        assertNull("another module", RootModule.parse(status(module = "other"), nowS = 1_000))
        assertNull("not JSON", RootModule.parse("x", nowS = 1_000))
        assertNull("a clock far behind", RootModule.parse(status(updated = 5_000), nowS = 1_000))
    }
}
