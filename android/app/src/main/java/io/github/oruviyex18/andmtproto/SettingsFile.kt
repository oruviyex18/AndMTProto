package io.github.oruviyex18.andmtproto

import org.json.JSONObject

/**
 * Settings saved to a file and read back, e.g. to move them to a new phone. The
 * file holds every setting, the proxy key too, so the link in Telegram keeps working.
 */
object SettingsFile {
    private const val FORMAT = "andmtproto-settings"
    private const val VERSION = 1
    /** Larger than any real settings file; a bigger one isn't ours. */
    const val MAX_BYTES = 64 * 1024
    const val FILE_NAME = "andmtproto-settings.json"

    fun write(settings: ProxySettings): String = JSONObject()
        .put("format", FORMAT)
        .put("version", VERSION)
        .put("settings", settings.toJson())
        .toString(2)

    /**
     * The settings in [text], or null if it isn't a settings file. Settings it
     * lacks (from an older version) get their defaults; a file without a key keeps
     * [current]'s, so the link in Telegram stays valid.
     */
    fun read(text: String, current: ProxySettings): ProxySettings? {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (o.optString("format") != FORMAT) return null
        val json = o.optJSONObject("settings") ?: return null
        val settings = runCatching { ProxySettings.fromJson(json) }.getOrNull() ?: return null
        return if (settings.secret.isBlank()) settings.copy(secret = current.secret) else settings
    }
}
