package io.github.oruviyex18.andmtproto

import android.content.Context
import android.os.SystemClock
import org.json.JSONObject
import java.io.File

/**
 * The AndMTProto root mode Magisk module (android/magisk/): on a rooted phone it runs
 * zapret's nfqws on this app's own TLS connections, so TLS to the Cloudflare proxy
 * gets past the provider's DPI. The app itself needs no root: the module's service
 * writes [FILE_NAME] into the app's files directory every 30 s while it works, and
 * deletes it when the module is disabled or removed in Magisk.
 *
 * With the module active, "Choose automatically" prefers plain TLS and never picks
 * the app's own TLS bypass: both reshape the same ClientHello, and together they
 * broke Telegram's connections in tests (8 Dec 2026).
 */
object RootModule {
    const val FILE_NAME = "root_module.json"

    /**
     * Slack for the boot time worked out from two clocks, and for a phone clock set
     * a little after the module wrote.
     */
    private const val BOOT_SLACK_S = 120L

    data class Status(val version: String, val strategy: String)

    /** The module's status if it is running nfqws for this app now, else null. */
    fun active(context: Context): Status? {
        val bootS = (System.currentTimeMillis() - SystemClock.elapsedRealtime()) / 1000
        return read(File(context.filesDir, FILE_NAME), bootS)
    }

    internal fun read(file: File, bootS: Long): Status? {
        val text = runCatching { file.readText() }.getOrNull() ?: return null
        return parse(text, bootS)
    }

    /**
     * The status if the file says the module runs and it was written since the phone
     * started ([bootS], wall-clock seconds). Its age doesn't count: the service's
     * 30-second loop pauses in deep sleep while the wall clock goes on, so after a
     * long sleep the file is old until the service's next round. A file from before
     * the last boot means the service didn't start this time.
     */
    internal fun parse(text: String, bootS: Long): Status? {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (o.optString("module") != "andmtproto-nfqws" || o.optString("state") != "running") return null
        val updated = o.optLong("updated", 0)
        if (updated <= 0 || updated < bootS - BOOT_SLACK_S) return null
        return Status(o.optString("version"), o.optString("strategy"))
    }
}
