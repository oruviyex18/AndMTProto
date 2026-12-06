package io.github.oruviyex18.andmtproto

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.edit

/**
 * Starts the proxy after boot when "Start on boot" is enabled, once per boot.
 * HyperOS delivers BOOT_COMPLETED again when a force-stopped app is next opened
 * (seen on the Android 16 phone on 6 Dec 2026, with Autostart allowed), which
 * started the proxy the user had just stopped; a boot already handled is skipped.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!SettingsStore(context).load().startOnBoot) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val boot = ProxyWatch.bootCount(context)
        if (!firstForBoot(prefs.getInt(KEY_HANDLED_BOOT, NO_BOOT), boot)) {
            Log.i("BootReceiver", "BOOT_COMPLETED again in boot $boot; not starting the proxy")
            return
        }
        prefs.edit { putInt(KEY_HANDLED_BOOT, boot) }
        try {
            // specialUse foreground services may be started from BOOT_COMPLETED.
            ProxyService.start(context)
        } catch (e: Exception) {
            Log.w("BootReceiver", "Cannot start proxy after boot", e)
        }
    }

    companion object {
        private const val PREFS = "boot_receiver"
        private const val KEY_HANDLED_BOOT = "handled_boot"
        private const val NO_BOOT = Int.MIN_VALUE

        /**
         * True for the first BOOT_COMPLETED of [boot] (Settings.Global.BOOT_COUNT);
         * [handledBoot] is the boot last handled. Where the count is unknown (-1) every
         * delivery counts, as before.
         */
        internal fun firstForBoot(handledBoot: Int, boot: Int): Boolean = boot < 0 || boot != handledBoot

        /**
         * The user stopped the proxy: a BOOT_COMPLETED that still arrives in this boot
         * (late, or delivered again by HyperOS) mustn't start it again.
         */
        fun markBootHandled(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
                putInt(KEY_HANDLED_BOOT, ProxyWatch.bootCount(context))
            }
        }

        /**
         * The receiver is disabled in the manifest, so the app doesn't wake up at boot
         * unless the user asked for it; [SettingsStore.save] keeps it in step. Only a
         * change is applied: App.onCreate calls this at every start, and right after
         * such a call HyperOS delivered BOOT_COMPLETED again (6 Dec 2026).
         */
        fun setEnabled(context: Context, enabled: Boolean) {
            val state = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            }
            val component = ComponentName(context, BootReceiver::class.java)
            val pm = context.packageManager
            if (pm.getComponentEnabledSetting(component) == state) return
            // Turning it on in the middle of a boot mustn't start the proxy right away
            // if HyperOS delivers BOOT_COMPLETED on the change: the next boot is the first.
            if (enabled) markBootHandled(context)
            pm.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
        }
    }
}
