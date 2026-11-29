package io.github.oruviyex18.andmtproto

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Starts the proxy again right after the app is updated, if it was on: installing
 * the update kills the app's process. Always enabled, unlike [BootReceiver]: this
 * doesn't depend on "Start on boot". By then [App.onCreate] has run
 * [ProxyWatch.checkLastExit], so a force-stop before the update has already
 * dropped the want, and an update keeps it. Android 12+ lets an app start a
 * foreground service from MY_PACKAGE_REPLACED; if it still can't,
 * [ProxyWatch.revive] posts its "Proxy stopped" notification.
 */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!handles(intent.action)) return
        ProxyWatch.revive(context, "app updated")
    }

    companion object {
        fun handles(action: String?): Boolean = action == Intent.ACTION_MY_PACKAGE_REPLACED
    }
}
