package io.github.oruviyex18.andmtproto

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * The AndMTProto root mode Magisk module (android/magisk/): on a rooted phone it runs
 * zapret's nfqws on this app's own TLS connections, so TLS to the Cloudflare proxy
 * gets past the provider's DPI. The app itself needs no root: the module's service
 * writes [FILE_NAME] into the app's files directory every 30 s while it works.
 *
 * With the module active, "Choose automatically" prefers plain TLS and never picks
 * the app's own TLS bypass: both reshape the same ClientHello, and together they
 * broke Telegram's connections in tests (8 Dec 2026).
 */
object RootModule {
    const val FILE_NAME = "root_module.json"

    /** The service writes every 30 s; older than this, it has stopped. */
    private const val FRESH_S = 90L

    data class Status(val version: String, val strategy: String)

    /** The module's status if it is running nfqws for this app now, else null. */
    fun active(context: Context): Status? =
        read(File(context.filesDir, FILE_NAME), System.currentTimeMillis() / 1000)

    internal fun read(file: File, nowS: Long): Status? {
        val text = runCatching { file.readText() }.getOrNull() ?: return null
        return parse(text, nowS)
    }

    internal fun parse(text: String, nowS: Long): Status? {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (o.optString("module") != "andmtproto-nfqws" || o.optString("state") != "running") return null
        val updated = o.optLong("updated", 0)
        if (updated <= 0 || nowS - updated > FRESH_S || updated - nowS > FRESH_S) return null
        return Status(o.optString("version"), o.optString("strategy"))
    }
}
