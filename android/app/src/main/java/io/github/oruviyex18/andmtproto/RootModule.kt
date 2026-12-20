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
 *
 * The module may have several strategies ([Status.count]); when TLS doesn't get
 * through, the app asks it for another by writing its number into [REQUEST_NAME]
 * ([request]), and the module switches within about 5 s.
 */
object RootModule {
    const val FILE_NAME = "root_module.json"
    const val REQUEST_NAME = "root_strategy"

    /**
     * Slack for the boot time worked out from two clocks, and for a phone clock set
     * a little after the module wrote.
     */
    private const val BOOT_SLACK_S = 120L

    /**
     * [index]: the strategy in use (0 = the first) of [count]; modules up to android.9
     * have one. [setAside]: strategies nfqws wouldn't start with this boot, which the
     * module ignores requests for.
     */
    data class Status(
        val version: String,
        val strategy: String,
        val index: Int = 0,
        val count: Int = 1,
        val setAside: Set<Int> = emptySet(),
    )

    /** Asks the module for strategy [index] (0 = the first); it switches within about 5 s. */
    fun request(context: Context, index: Int) {
        try {
            val tmp = File(context.filesDir, ".$REQUEST_NAME.tmp")
            tmp.writeText(index.toString())
            if (!tmp.renameTo(File(context.filesDir, REQUEST_NAME))) tmp.delete()
        } catch (e: java.io.IOException) {
            android.util.Log.w("RootModule", "Cannot ask the root mode module for another strategy", e)
        }
    }

    /** The module's status if it is running nfqws for this app now, else null. */
    fun active(context: Context): Status? {
        val bootS = (System.currentTimeMillis() - SystemClock.elapsedRealtime()) / 1000
        val text = runCatching { File(context.filesDir, FILE_NAME).readText() }.getOrNull() ?: return null
        return parse(text, ProxyWatch.bootCount(context), bootS)
    }

    /**
     * The status if the file says the module runs and it was written in this boot.
     * Its age doesn't count: the service's 30-second loop pauses in deep sleep while
     * the wall clock goes on, so after a long sleep the file is old until the
     * service's next round. A file from an earlier boot means the service didn't
     * start this time. This boot is told by Android's boot counter ([bootCount],
     * Settings.Global.BOOT_COUNT, which the module writes too), which a clock set
     * after the write can't confuse; where either side doesn't know it (-1), by
     * the wall-clock time written against the boot time ([bootS]).
     */
    internal fun parse(text: String, bootCount: Int, bootS: Long): Status? {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (o.optString("module") != "andmtproto-nfqws" || o.optString("state") != "running") return null
        val boot = o.optInt("boot", -1)
        if (boot >= 0 && bootCount >= 0) {
            if (boot != bootCount) return null
        } else {
            val updated = o.optLong("updated", 0)
            if (updated <= 0 || updated < bootS - BOOT_SLACK_S) return null
        }
        val count = o.optInt("count", 1).coerceAtLeast(1)
        val setAside = o.optJSONArray("bad")?.let { a -> (0 until a.length()).map { a.optInt(it, -1) } }
            .orEmpty().filter { it in 0 until count }.toSet()
        return Status(
            o.optString("version"), o.optString("strategy"), o.optInt("index", 0).coerceIn(0, count - 1), count, setAside,
        )
    }
}
