package io.github.oruviyex18.andmtproto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SettingsFileTest {
    private val current = ProxySettings(secret = "11".repeat(16))

    @Test
    fun settingsComeBackAsTheyWere() {
        val settings = ProxySettings(
            port = 1500, secret = "ab".repeat(16), cfWorkerEnabled = true,
            cfWorkerDomains = "w.example.workers.dev", bufKb = 1024, startOnBoot = false,
        )
        assertEquals(settings, SettingsFile.read(SettingsFile.write(settings), current))
    }

    @Test
    fun aFileWithoutAKeyKeepsThisPhonesKey() {
        val text = """{"format":"andmtproto-settings","version":1,"settings":{"port":1600}}"""
        val read = SettingsFile.read(text, current)!!
        assertEquals(1600, read.port)
        assertEquals(current.secret, read.secret)
        assertEquals(ProxySettings().bufKb, read.bufKb)
    }

    @Test
    fun otherFilesAreRefused() {
        assertNull(SettingsFile.read("not json", current))
        assertNull(SettingsFile.read("""{"port":1600}""", current))
        assertNull(SettingsFile.read("""{"format":"andmtproto-settings"}""", current))
    }
}
