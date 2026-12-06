package io.github.oruviyex18.andmtproto

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Quick Settings tile that shows and toggles the proxy. */
class ProxyTileService : TileService() {

    private var listening: Job? = null

    override fun onStartListening() {
        listening = CoroutineScope(Dispatchers.Main).launch {
            ProxyCore.state.collect { update(it) }
        }
        ProxyCore.refresh()
    }

    override fun onStopListening() {
        listening?.cancel()
        listening = null
    }

    override fun onClick() {
        val now = SystemClock.elapsedRealtime()
        val start = nextStart(ProxyCore.state.value.running, asked, askedAt, now)
        asked = start
        askedAt = now
        qsTile?.let {
            it.state = if (start) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            it.updateTile()
        }
        if (!start) {
            ProxyService.stop(this)
            return
        }
        try {
            ProxyService.start(this)
        } catch (e: IllegalStateException) {
            // Android 12+ may refuse a foreground-service start from here;
            // the activity is allowed to, so let it start the proxy.
            Log.i(TAG, "Starting proxy via activity", e)
            openAppAndStart()
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openAppAndStart() {
        val intent = Intent(this, MainActivity::class.java)
            .setAction(MainActivity.ACTION_START)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun update(status: ProxyStatus) {
        val tile = qsTile ?: return
        // While a tap's wish is pending, the tile keeps showing it rather than the old state.
        val shown = shownRunning(status.running, asked, askedAt, SystemClock.elapsedRealtime())
        tile.state = if (shown) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= 29) {
            val settings = SettingsStore(this).load()
            tile.subtitle = if (status.running) "${settings.host}:${settings.port}" else null
        }
        tile.updateTile()
    }

    companion object {
        private const val TAG = "ProxyTileService"
        private const val PENDING_MS = 5_000L

        // What the last tap asked for, and when; kept here because the system may
        // create a new tile service between taps.
        private var asked: Boolean? = null
        private var askedAt = Long.MIN_VALUE / 2

        /**
         * Whether a tap starts the proxy (else it stops it). A tap toggles what the
         * last tap asked for while the state hasn't caught up with it yet (for up to
         * [PENDING_MS]): a quick second tap after "stop" starts the proxy again
         * instead of stopping it twice.
         */
        internal fun nextStart(running: Boolean, asked: Boolean?, askedAt: Long, now: Long): Boolean =
            !shownRunning(running, asked, askedAt, now)

        /** The state the tile shows: the last tap's wish while pending, else [running]. */
        internal fun shownRunning(running: Boolean, asked: Boolean?, askedAt: Long, now: Long): Boolean {
            val pending = asked != null && asked != running && now - askedAt < PENDING_MS
            return if (pending) asked!! else running
        }
    }
}
