package io.github.oruviyex18.andmtproto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NetworkMemoryTest {
    private val day = 24 * 60 * 60_000L
    private val auto = ProxySettings()
    private val bypass = RememberedWay(CfTransport.BYPASS, "--sni-parent", 1_000L)
    private val plain = RememberedWay(CfTransport.PLAIN, "", 1_000L)

    @Test
    fun storedWayReadsBackWithinItsTime() {
        val text = rememberedJson(bypass)
        assertEquals(bypass, rememberedFrom(text, 1_000L + day))
        assertNull(rememberedFrom(text, 1_000L + NetworkMemory.KEEP_MS))
        assertNull(rememberedFrom(text, 500L)) // a clock set back: not trusted
        assertNull(rememberedFrom("not json", 2_000L))
        assertNull(rememberedFrom("""{"t":"SOMETHING","at":1000}""", 2_000L))
        assertNull(rememberedFrom(null, 2_000L))
    }

    @Test
    fun oldestNetworksGoFirst() {
        val ats = mapOf("a" to 5L, "b" to 1L, "c" to 3L, "d" to 4L)
        assertEquals(listOf("c", "b"), keysToDrop(ats, "new", 3))
        // Writing one that's already kept doesn't count it twice.
        assertEquals(listOf("b"), keysToDrop(ats, "c", 3))
        assertEquals(emptyList<String>(), keysToDrop(ats, "new", 30))
    }

    @Test
    fun startsWithTheRememberedWayOnlyInAutomaticMode() {
        assertEquals(bypass, startWay(bypass, auto, emptySet(), rootMode = false))
        assertNull(startWay(null, auto, emptySet(), rootMode = false))
        assertNull(startWay(bypass, auto.withCfTransport(CfTransport.TLS), emptySet(), rootMode = false))
        assertNull(startWay(bypass, auto.copy(cfproxy = false), emptySet(), rootMode = false))
    }

    @Test
    fun aWaySetAsideOrClashingWithRootIsNotUsed() {
        assertNull(startWay(bypass, auto, setOf(CfTransport.BYPASS), rootMode = false))
        assertEquals(plain, startWay(plain, auto, setOf(CfTransport.BYPASS), rootMode = false))
        assertNull(startWay(bypass, auto, emptySet(), rootMode = true))
        assertEquals(plain, startWay(plain, auto, emptySet(), rootMode = true))
        // Plain TLS remembered with a root strategy needs the module.
        val underRoot = RememberedWay(CfTransport.TLS, "", 1_000L, rootStrategy = 1)
        assertEquals(underRoot, startWay(underRoot, auto, emptySet(), rootMode = true))
        assertNull(startWay(underRoot, auto, emptySet(), rootMode = false))
    }

    @Test
    fun keysTellNetworksApartAndHideWhatTheyAreMadeOf() {
        val home = networkKeyOf(listOf("wifi"), listOf("192.168.1.0/24", "|", "192.168.1.1", "|", "192.168.1.1"))
        assertEquals(home, networkKeyOf(listOf("wifi"), listOf("192.168.1.0/24", "|", "192.168.1.1", "|", "192.168.1.1")))
        assertNotEquals(home, networkKeyOf(listOf("wifi"), listOf("192.168.1.0/24", "|", "192.168.1.1", "|", "8.8.8.8")))
        assertNotEquals(home, networkKeyOf(listOf("eth"), listOf("192.168.1.0/24", "|", "192.168.1.1", "|", "192.168.1.1")))
        assertNotEquals(
            networkKeyOf(listOf("cell"), listOf("25099", "home")),
            networkKeyOf(listOf("cell"), listOf("25001", "home")),
        )
        assertEquals(24, home.length)
        assert(!home.contains("192"))
    }

    @Test
    fun dcSummaryForTheReport() {
        assertEquals("none used", dcSummary(emptyMap()))
        assertEquals(
            "DC2 WebSocket (data back 4×, failed connections: 0), DC5 fails (data back 0×, failed connections: 3), " +
                "DC1 own CF Worker (data back 1×, failed connections: 1)",
            dcSummary(linkedMapOf(2 to DcStatus("ws", 4, 0), 5 to DcStatus(null, 0, 3), 1 to DcStatus("worker", 1, 1))),
        )
    }
}
