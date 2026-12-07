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

    private fun status(
        state: String = "running",
        updated: Long = 1_000,
        module: String = "andmtproto-nfqws",
        boot: Int? = 6,
    ) = """{"module":"$module","version":"1.12.0-android.8","state":"$state",""" +
        """"strategy":"--dpi-desync=multisplit","updated":$updated""" +
        (if (boot != null) ""","boot":$boot}""" else "}")

    private val running = RootModule.Status("1.12.0-android.8", "--dpi-desync=multisplit")

    @Test
    fun aRunningStatusFromThisBootMeansActive() {
        // Same boot count: active however old the file is, and whatever the clock says
        // (deep sleep pauses the service's loop; network time can move the clock).
        assertEquals(running, RootModule.parse(status(updated = 1_000), bootCount = 6, bootS = 99_999))
        // An older module without the count, or a phone without it: by the clock.
        assertEquals(running, RootModule.parse(status(boot = null), bootCount = 6, bootS = 900))
        assertEquals(running, RootModule.parse(status(), bootCount = -1, bootS = 900))
    }

    @Test
    fun aStatusFromAnotherBootFailedOrForeignDoesNot() {
        assertNull("written in the last boot", RootModule.parse(status(boot = 5), bootCount = 6, bootS = 0))
        assertNull(
            "by the clock, before this boot",
            RootModule.parse(status(boot = null, updated = 1_000), bootCount = 6, bootS = 5_000),
        )
        assertNull("nfqws failed", RootModule.parse(status(state = "failed"), bootCount = 6, bootS = 900))
        assertNull("another module", RootModule.parse(status(module = "other"), bootCount = 6, bootS = 900))
        assertNull("not JSON", RootModule.parse("x", bootCount = 6, bootS = 900))
        assertNull("no time, no count", RootModule.parse(status(updated = 0, boot = null), bootCount = 6, bootS = 0))
    }
}
