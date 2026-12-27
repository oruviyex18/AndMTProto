package io.github.oruviyex18.andmtproto

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Foreground service that keeps the Python proxy running and shows its notification. */
class ProxyService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var session: Job? = null
    private var settings = ProxySettings()

    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private var network: Network? = null
    private var networkLost = false

    /** The service started with no network; the first one isn't a return ([onDefaultNetwork]). */
    private var startedWithoutNetwork = false
    private var pendingRestart: Job? = null

    /** The network the running core started on, and whether it was lost since. */
    private var coreNetwork: Network? = null
    private var lostSinceStart = false

    /** The network "Choose automatically" last checked once the core listened (see [checkCf]). */
    private var startCheckedOn: Network? = null

    /** The network it last checked because nothing got through (see [watchStall]). */
    private var stallCheckedOn: Network? = null

    /** The running "Choose automatically" check ([checkCf]); it runs beside the session's poll loop. */
    private var cfCheckJob: Job? = null

    /** The next core start checks the TLS strategies afresh ([ProxyCore.forgetCfPick]). */
    private var freshPickNext = true

    /** The watchdog restarted the core: once it listens, check again even on the same network. */
    private var checkAfterRestart = false

    /** The root mode module's strategy last asked for, until it runs ([awaitRootStrategy]). */
    private var pendingRootStrategy: Int? = null

    /**
     * The root mode module's strategies tried on one network since plain TLS last
     * got through; tried again after [ROOT_RETRY_MS], since on some networks each
     * gets through only some of the time.
     */
    private class RootTried(val network: Network, val since: Long) {
        val indexes = mutableSetOf<Int>()
        var noted = false
    }

    private var rootTried: RootTried? = null

    /** When CF connections failing started the last check ([watchCfFailures]; elapsedRealtime). */
    private var cfFailureCheckAt = NEVER

    /** The log already says why the watchdog doesn't restart on a network that cuts Cloudflare off. */
    private var cutOffNoted = false

    /** When the watchdog last restarted the core (elapsedRealtime); at most once per cooldown. */
    private var autoRestartAt = NEVER

    /**
     * Follows the system's default network. Connections the core opened on the old
     * network (its WebSocket and CF pools) die silently when it changes, so the core
     * is restarted on the new one; see [onDefaultNetwork].
     */
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) {
            scope.launch { onDefaultNetwork(n) }
        }

        override fun onLost(n: Network) {
            scope.launch { onNetworkLost(n) }
        }
    }

    /** Pauses the WebSocket pool a while after the screen goes off; see [onScreen]. */
    private var poolPause: Job? = null

    /** The screen has been off for [POOL_PAUSE_DELAY_MS]; see [onScreen]. */
    private var screenPaused = false

    /**
     * The pool waits while the screen is off ([screenPaused]) or the phone has no
     * network at all: with none, the core would retry every pool connection every
     * second until it's back, keeping the CPU awake for nothing.
     */
    private fun applyPoolPause() {
        ProxyCore.setPoolPaused(poolPaused(screenPaused, networkLost))
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> onScreen(on = true)
                Intent.ACTION_SCREEN_OFF -> onScreen(on = false)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        // Started with no network at all (airplane mode, or at boot before Wi-Fi is up):
        // as after a loss, the pool waits and the first network restarts the core.
        // Set before the callback is registered, so its first report sees it.
        if (connectivity.activeNetwork == null) {
            networkLost = true
            startedWithoutNetwork = true
        }
        try {
            connectivity.registerDefaultNetworkCallback(networkCallback)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Cannot follow network changes", e)
            // Nothing would tell when the network is up: don't wait for it.
            networkLost = false
            startedWithoutNetwork = false
        }
        // Before the first start, so a core started with the screen off starts paused.
        screenPaused = !getSystemService(PowerManager::class.java).isInteractive
        applyPoolPause()
        // Screen broadcasts come only from the system, which still reaches a not-exported receiver.
        val screen = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        ContextCompat.registerReceiver(this, screenReceiver, screen, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    /**
     * The core's pool of WebSockets opened ahead of time renews them every 2
     * minutes whether or not Telegram uses them, which keeps the radio busy (see
     * ws_pool_control.py). With the screen off for [POOL_PAUSE_DELAY_MS]
     * it pauses, and new connections open their WebSocket themselves; with the
     * screen on it fills again at once. The delay keeps a glance at the lock
     * screen from closing and reopening it.
     */
    private fun onScreen(on: Boolean) {
        poolPause?.cancel()
        if (on) {
            screenPaused = false
            applyPoolPause()
        } else {
            poolPause = scope.launch {
                delay(POOL_PAUSE_DELAY_MS)
                screenPaused = true
                applyPoolPause()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            ProxyWatch.setWanted(this, false)
            BootReceiver.markBootHandled(this)
            stopSelf()
            return START_NOT_STICKY
        }
        settings = SettingsStore(this).load()
        if (!enterForeground()) {
            stopSelf() // still wanted: the revive job or opening the app tries again
            return START_NOT_STICKY
        }
        ProxyWatch.setWanted(this, true)
        // Running in this boot: a BOOT_COMPLETED that comes later (HyperOS delivers it
        // again after a force-stop) mustn't start a proxy the user has since stopped.
        BootReceiver.markBootHandled(this)
        getSystemService(NotificationManager::class.java).cancel(ProxyWatch.NOTIFICATION_ID)
        val restart = intent?.action == ACTION_RESTART
        // A start or a restart by the user (e.g. new settings) checks the CF connection again.
        startCheckedOn = null
        stallCheckedOn = null
        freshPickNext = true
        checkAfterRestart = false
        cfFailureCheckAt = NEVER
        cfCheckJob?.cancel()
        // One session at a time: a restart replaces the running poll loop.
        session?.cancel()
        if (restart) ProxyCore.setStalled(false) // the user asked; the card returns only if still stuck
        session = scope.launch { runSession(settings, restart) }
        return START_STICKY
    }

    override fun onDestroy() {
        try {
            connectivity.unregisterNetworkCallback(networkCallback)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Cannot stop following network changes", e)
        }
        unregisterReceiver(screenReceiver)
        scope.cancel()
        ProxyCore.setCfCheck(null)
        ProxyCore.stopInBackground()
        running = false
        super.onDestroy()
    }

    private suspend fun runSession(current: ProxySettings, restart: Boolean) {
        if (restart) ProxyCore.stop(keepStalled = true)
        if (freshPickNext) {
            // A restart that checkCf caused keeps the strategy its check found.
            freshPickNext = false
            ProxyCore.forgetCfPick()
        }
        val startOn = network ?: connectivity.activeNetwork
        val h2OffHere = current.h2 && startOn != null && h2Off.on(startOn, SystemClock.elapsedRealtime())
        val rootModule = RootModule.active(this)
        var base = current
        if (rootModule != null && current.cfAuto && current.cfTransport == CfTransport.BYPASS) {
            // Automatic mode starts from plain TLS under the root mode module, not from
            // the bypass that clashes with its nfqws. Saved now, so the check that
            // follows finds it current and doesn't restart the core for it.
            base = current.withCurrentCfTransport(CfTransport.TLS)
            settings = base
            SettingsStore(this).save(base)
        }
        // A network seen before starts with the way that worked there (NetworkMemory);
        // the check once the core listens confirms it, or moves on without a wasted restart.
        val startKey = networkKey(startOn)
        val remembered = startWay(
            startKey?.let { memory.get(it, System.currentTimeMillis()) }, base,
            startOn?.let { stalledWays.on(it, SystemClock.elapsedRealtime()) } ?: emptySet(),
            rootMode = rootModule != null,
        )
        var rememberedNote: String? = null
        if (remembered != null && remembered.transport != base.cfTransport) {
            rememberedNote = "Starting with ${label(remembered.transport)}, which worked on " +
                "${describeNetwork(startOn)} on ${day(remembered.atMillis)} (was ${label(base.cfTransport)})"
            base = base.withCurrentCfTransport(remembered.transport)
            settings = base
            SettingsStore(this).save(base)
        }
        // The root mode module's strategy that got plain TLS through here last time,
        // else its first (the one tested on most networks), not whichever another
        // network left it on; the check once the core listens waits for the switch.
        // A check still running (its result restarted the core) is trying the
        // module's strategies itself, so it is left to it.
        val rootRemembered = remembered?.rootStrategy
            ?.takeIf { rootModule != null && it < rootModule.count && it !in rootModule.setAside }
        val rootWanted = rootRemembered ?: 0
        if (rootModule != null && rootWanted != rootModule.index && cfCheckJob?.isActive != true) {
            RootModule.request(this, rootWanted)
            pendingRootStrategy = rootWanted
            val why = if (rootRemembered != null) {
                "which got plain TLS through on ${describeNetwork(startOn)} on ${day(remembered.atMillis)}"
            } else if (remembered?.rootStrategy != null) {
                "strategy ${remembered.rootStrategy + 1}, which worked on ${describeNetwork(startOn)}, " +
                    "is set aside until reboot (nfqws didn't start with it)"
            } else {
                "nothing is remembered for ${describeNetwork(startOn)}"
            }
            rememberedNote = listOfNotNull(
                rememberedNote,
                "Asking the root mode module for its strategy ${rootWanted + 1} of ${rootModule.count}: $why",
            ).joinToString("; ")
        }
        val tlsHint = remembered?.strategy?.takeIf { remembered.transport == CfTransport.BYPASS }.orEmpty()
        val effective = if (h2OffHere) base.copy(h2 = false) else base
        if (ProxyCore.start(this, effective, tlsHint) != null) {
            ProxyWatch.setWanted(this, false) // starting again wouldn't help
            stopSelf()  // config error; it stays in ProxyCore.state for the UI
            return
        }
        coreNetwork = network ?: connectivity.activeNetwork
        lostSinceStart = false
        ProxyCore.note(deviceSummary())
        ProxyCore.note(settingsSummary(effective))
        rememberedNote?.let(ProxyCore::note)
        if (h2OffHere) ProxyCore.note("H2 for media stays off on ${describeNetwork(startOn)} for now: it kept failing there")
        rootModule?.let {
            ProxyCore.note("Root mode module ${it.version} active (nfqws ${it.strategy}); CF over plain TLS where it gets through, never the app's own bypass")
            if (base.cfproxy && !base.cfAuto && base.cfTransport == CfTransport.BYPASS) {
                ProxyCore.note(
                    "TLS with the bypass was chosen by hand: with the root mode module both reshape the same " +
                        "packets and Telegram's CF connections may stall; plain TLS or \"Choose automatically\" avoids that"
                )
            }
        }
        ProxyCore.note("Network: ${describeNetwork(coreNetwork)}")
        ProxyCore.note(networkDetails(coreNetwork))
        ProxyWatch.takeStopNote(this)?.let(ProxyCore::note)
        delay(STARTUP_POLL_MS)
        var shown: ProxyStatus? = null
        var listened = false
        var checkCfNow = false
        val stalls = StallDetector()
        val cfFailures = CfFailureDetector()
        val h2Trouble = H2TroubleDetector()
        var rootActive = rootModule != null
        var rootCheckedAt = SystemClock.elapsedRealtime()
        while (true) {
            val (rootNow, readAt) = watchRootModule(rootActive, rootCheckedAt)
            rootCheckedAt = readAt
            if (rootNow != rootActive) {
                // The module started after the proxy (both wait for the end of boot) or
                // stopped: the way to the CF proxy has to be chosen again.
                rootActive = rootNow
                if (settings.cfproxy && settings.cfAuto) {
                    ProxyCore.note(
                        if (rootActive) "Root mode module started; choosing the CF connection again"
                        else "Root mode module stopped; choosing the CF connection again"
                    )
                    freshPickNext = true
                    checkAfterRestart = true
                    startCheckedOn = null
                    restartSession()
                    return
                }
            }
            val status = ProxyCore.poll()
            if (!status.running) {
                val free = firstRunFreePort(status)
                if (free != null) {
                    // First start after install and the default port is taken: move on.
                    Log.i(TAG, "Port ${current.port} is in use on first start; using $free")
                    settings = current.copy(port = free)
                    SettingsStore(this).save(settings)
                    runSession(settings, restart = false)
                } else {
                    ProxyWatch.setWanted(this, false) // the error needs the user, not a restart
                    stopSelf()  // bind error or crash; the error stays in ProxyCore.state
                }
                return
            }
            if (status.listening && !listened) {
                listened = true
                SettingsStore(this).autoPort = false // the port works; never change it again
                checkCfNow = true
            }
            if (status.listening && watchStall(stalls, status)) return
            if (status.listening) watchCfFailures(cfFailures, status)
            if (status.listening && effective.cfproxy && effective.h2 && watchH2(h2Trouble, status)) return
            if (status.active != shown?.active || status.listening != shown.listening) {
                notify(buildNotification(status))
                shown = status
            }
            if (checkCfNow) {
                checkCfNow = false
                // Once per network, so a restart it causes doesn't check again; and
                // after each watchdog restart (see [watchStall]).
                val on = network ?: connectivity.activeNetwork
                if (on != null && (on != startCheckedOn || checkAfterRestart)) {
                    startCheckedOn = on
                    checkAfterRestart = false
                    launchCheckCf(on, fresh = false)
                }
            }
            delay(POLL_MS)
        }
    }

    /**
     * Whether the root mode module is active, read at most every [ROOT_CHECK_MS]
     * (the module writes its status every 30 s); returns it with the time of reading.
     */
    private fun watchRootModule(was: Boolean, checkedAt: Long): Pair<Boolean, Long> {
        val now = SystemClock.elapsedRealtime()
        if (now - checkedAt < ROOT_CHECK_MS) return was to checkedAt
        return (RootModule.active(this) != null) to now
    }

    /**
     * When nothing has got through for a minute although Telegram keeps trying,
     * first lets "Choose automatically" check the CF connection again ([checkCf],
     * once per network: blocking can start mid-session). If that keeps the way in use
     * while Telegram's CF connections still get nothing, moves to the next way the check
     * passes ([StalledWays]). Then restarts the core once per [AUTO_RESTART_COOLDOWN_MS]
     * (fresh pools, DNS and CF domain choice, and a new CF check once it listens); if that
     * doesn't help either, tells the UI. Returns true when this session was replaced.
     */
    private suspend fun watchStall(stalls: StallDetector, status: ProxyStatus): Boolean {
        val now = SystemClock.elapsedRealtime()
        val stuck = stalls.update(status, now)
        if (stalls.progressed && ProxyCore.stalled.value) ProxyCore.setStalled(false)
        if (!stuck) return false
        if (networkLost) return false // nothing can get through; the network's return restarts the core
        if (cfCheckJob?.isActive == true) return false // its result decides what comes next
        val on = network ?: connectivity.activeNetwork
        val step = cfStallStep(
            auto = on != null && settings.cfproxy && settings.cfAuto,
            checkedHere = on == stallCheckedOn,
            cfOpened = stalls.cfOpened,
            current = settings.cfTransport,
            stalled = on?.let { stalledWays.on(it, now) } ?: emptySet(),
        )
        if (on != null && step == CfStallStep.RECHECK) {
            stallCheckedOn = on
            launchCheckCf(on, fresh = true)
            return false
        }
        if (on != null && step == CfStallStep.SET_ASIDE) {
            stalledWays.add(on, settings.cfTransport, now)
            ProxyCore.note(
                "Nothing gets through over ${label(settings.cfTransport)} on ${describeNetwork(on)} " +
                    "although ${stalls.cfOpened} CF connections opened; trying another way"
            )
            launchCheckCf(on, fresh = false)
            return false
        }
        val check = ProxyCore.cfCheck.value
        if (on != null && check?.network == on && check.cutOff) {
            // A fresh core can't get past that (an MTS network restarted it 6 times in an
            // hour on 18 Nov 2026, dropping what did work); the main screen says why.
            if (!cutOffNoted) {
                cutOffNoted = true
                ProxyCore.note("Not restarting the proxy core: ${describeNetwork(on)} cuts connections to Cloudflare off after about 16 KB")
            }
            return false
        }
        if (now - autoRestartAt >= AUTO_RESTART_COOLDOWN_MS) {
            autoRestartAt = now
            ProxyCore.note(
                "Nothing got through for a minute although Telegram keeps connecting; restarting the proxy core"
            )
            // The network may have changed how it treats each way since the check that
            // passed the way in use: on a Wi-Fi on 29 Nov 2026 a check during a stall passed
            // the bypass at 14:29 and Telegram still got nothing; at 14:50 the core's own
            // check found the bypass cut off after a few KB, but with one check per network
            // nothing moved to no TLS, which had passed. So the new core's start checks all
            // ways again, unless a check finished on this network in the last 2 minutes
            // (e.g. the recheck above, moments ago).
            val checkedLately = on != null && check != null && check.network == on && !check.failed &&
                System.currentTimeMillis() - check.atMillis in 0 until RECHECK_AFTER_RESTART_MS
            if (!checkedLately) {
                freshPickNext = true
                checkAfterRestart = true
            }
            restartSession()
            return true
        }
        if (!ProxyCore.stalled.value) {
            ProxyCore.note("Still nothing gets through after the restart, over ${describeNetwork(network)}")
            ProxyCore.setStalled(true)
        }
        return false
    }

    /**
     * When most connections to the CF proxy fail although other traffic flows (so
     * [watchStall] sees no stall), checks the CF connection again: the way in use may
     * have stopped working mid-session. At most once per [CF_FAILURE_RECHECK_MS], and
     * again on a new network.
     */
    private fun watchCfFailures(cfFailures: CfFailureDetector, status: ProxyStatus) {
        val now = SystemClock.elapsedRealtime()
        if (!cfFailures.update(status, now)) return
        if (!settings.cfproxy || !settings.cfAuto || cfCheckJob?.isActive == true) return
        if (now - cfFailureCheckAt < CF_FAILURE_RECHECK_MS) return
        val on = network ?: connectivity.activeNetwork ?: return
        cfFailureCheckAt = now
        val reason = cfTrouble(status.cfRecent)?.takeIf { it.route == CfRoute.CF_PROXY }?.reason?.key
        ProxyCore.note(
            "Connections to the CF proxy keep failing (${cfFailures.failed} failed, " +
                "${cfFailures.opened} opened in 2 minutes${reason?.let { ", mostly $it" } ?: ""}) " +
                "over ${label(settings.cfTransport)}; checking the CF connection again"
        )
        launchCheckCf(on, fresh = true)
    }

    /**
     * When requests on the CF H2 media route keep failing ([H2TroubleDetector]),
     * turns H2 off on this network for a while ([H2Off]) and restarts the core:
     * media then goes over the CF WebSockets. Returns true when this session was replaced.
     */
    private fun watchH2(h2Trouble: H2TroubleDetector, status: ProxyStatus): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (!h2Trouble.update(status, now)) return false
        if (cfCheckJob?.isActive == true) return false // its result may restart the core anyway
        val on = network ?: connectivity.activeNetwork ?: return false
        h2Off.add(on, now)
        ProxyCore.note(
            "CF H2 media requests keep failing (${h2Trouble.errors} in 5 minutes) on ${describeNetwork(on)}; " +
                "turning H2 off there for 6 hours and restarting the proxy core"
        )
        restartSession()
        return true
    }

    /**
     * Runs [checkCf] beside the session's poll loop: with the large check it can take
     * a minute, while the status, the notification and the watchdog go on.
     */
    private fun launchCheckCf(on: Network, fresh: Boolean) {
        cfCheckJob?.cancel()
        cfCheckJob = scope.launch {
            awaitRootStrategy()
            var probe = checkCf(on, fresh)
            // With the root mode module: while plain TLS doesn't get through, its
            // other strategies are tried, each with a fresh check.
            while (probe != null && tryNextRootStrategy(on, probe)) {
                probe = checkCf(on, fresh = true)
            }
        }
    }

    /**
     * Where plain TLS doesn't get through ([probe]) under the root mode module,
     * asks it for a strategy not yet tried on [on] ([nextRootStrategy]) and waits
     * until it runs. True when it does, so the caller checks again; false when TLS
     * works, there's no other strategy, or the module didn't switch.
     */
    private suspend fun tryNextRootStrategy(on: Network, probe: ProxyCore.CfProbe): Boolean {
        if (!settings.cfproxy || !settings.cfAuto) return false
        val module = RootModule.active(this) ?: return false
        if (probe.worksFully(CfTransport.TLS)) {
            rootTried = null
            return false
        }
        if (module.count <= 1) return false
        val now = SystemClock.elapsedRealtime()
        val tried = rootTried?.takeIf { it.network == on && now - it.since < ROOT_RETRY_MS }
            ?: RootTried(on, now).also { rootTried = it }
        tried.indexes += module.index
        tried.indexes += module.setAside // nfqws wouldn't start with them this boot
        val next = nextRootStrategy(module.count, tried.indexes)
        if (next == null) {
            if (!tried.noted) {
                tried.noted = true
                ProxyCore.note(
                    "None of the root mode module's ${module.count} strategies gets plain TLS through on ${describeNetwork(on)}"
                )
            }
            return false
        }
        ProxyCore.note(
            "Plain TLS doesn't get through on ${describeNetwork(on)} with the root mode module's strategy " +
                "${module.index + 1} of ${module.count}; asking it for strategy ${next + 1}"
        )
        tried.indexes += next // asked once: a strategy the module refuses isn't asked again
        RootModule.request(this, next)
        pendingRootStrategy = next
        return awaitRootStrategy() && on == (network ?: connectivity.activeNetwork)
    }

    /**
     * Waits up to [ROOT_SWITCH_WAIT_MS] for the root mode module to run the strategy
     * last asked for ([pendingRootStrategy]); true once it does (or nothing was asked).
     */
    private suspend fun awaitRootStrategy(): Boolean {
        val want = pendingRootStrategy ?: return true
        val until = SystemClock.elapsedRealtime() + ROOT_SWITCH_WAIT_MS
        while (true) {
            val module = RootModule.active(this)
            if (module == null || module.index == want) {
                pendingRootStrategy = null
                return module != null
            }
            if (SystemClock.elapsedRealtime() >= until) {
                pendingRootStrategy = null
                ProxyCore.note("The root mode module didn't switch to strategy ${want + 1} in time")
                return false
            }
            delay(ROOT_POLL_MS)
        }
    }

    /**
     * "Choose automatically" for the CF connection: checks TLS with the bypass,
     * plain TLS and no TLS on [on] and moves to the first that works, in
     * [CF_AUTO_ORDER] (see [chooseCfTransport]). Since 16 Nov 2026 Russian DPI cuts
     * TLS to the shared CF proxy domains by name; the bypass usually gets past that,
     * and plain TLS covers networks that break its split packets. A way the user
     * picked themselves is never changed. [fresh]: don't take the result of the
     * core's own check at its start (blocking can start mid-session).
     */
    private suspend fun checkCf(on: Network, fresh: Boolean): ProxyCore.CfProbe? {
        if (!settings.cfproxy || !settings.cfAuto) return null
        if (fresh) ProxyCore.forgetCfPick()
        // Under the root mode module the app's own bypass is never used: not checked
        // (its strategies' large checks would add about 40 s).
        val rootMode = RootModule.active(this) != null
        val probe = ProxyCore.probeCf(skipBypass = rootMode)
        if (on != (network ?: connectivity.activeNetwork)) return null // a result for a network that's gone
        if (probe == null) {
            ProxyCore.setCfCheck(
                ProxyCore.CfCheck(on, describeNetwork(on), System.currentTimeMillis(), settings.cfTransport, failed = true)
            )
            return null
        }
        noteProbe(on, probe, bypassChecked = !rootMode)
        // The cards and the cut-off state come from the check alone; the ways set
        // aside only change which of the working ways is used.
        val (target, cutOff, takeBack) =
            cfCheckOutcome(probe, stalledWays.on(on, SystemClock.elapsedRealtime()), settings.cfTransport, rootMode)
        ProxyCore.setCfCheck(
            ProxyCore.CfCheck(on, describeNetwork(on), System.currentTimeMillis(), target, cutOff)
        )
        if (target == null) {
            ProxyCore.note("No way to reach the CF proxy works on ${describeNetwork(on)}; keeping ${label(settings.cfTransport)}")
            return probe
        }
        remember(on, target)
        if (takeBack) {
            stalledWays.remove(on, target)
            ProxyCore.note("Only ${label(target)} works on ${describeNetwork(on)}, which carried nothing earlier; trying it again")
        }
        if (cutOff) {
            ProxyCore.note(
                "${describeNetwork(on)} cuts every way to the CF proxy off after about 16 KB; only another network or a VPN helps"
            )
        } else {
            cutOffNoted = false
        }
        if (target == settings.cfTransport) return probe
        ProxyCore.note("Choosing the CF connection automatically: ${label(target)} (was ${label(settings.cfTransport)})")
        settings = settings.withCurrentCfTransport(target)
        SettingsStore(this).save(settings)
        restartSession()
        return probe
    }

    /**
     * Keeps [target] (and the TLS strategy the check picked for it) as the way that
     * works on [on], so the next start there begins with it ([NetworkMemory]).
     */
    private suspend fun remember(on: Network, target: CfTransport) {
        val key = networkKey(on) ?: return
        val strategy = if (target == CfTransport.BYPASS) ProxyCore.pickedStrategy() else ""
        val root = if (target == CfTransport.TLS) RootModule.active(this)?.index else null
        memory.put(key, RememberedWay(target, strategy, System.currentTimeMillis(), root))
    }

    private val memory by lazy { NetworkMemory(this) }

    private fun day(millis: Long): String =
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(java.util.Date(millis))

    private fun label(t: CfTransport) = when (t) {
        CfTransport.BYPASS -> "TLS with the bypass"
        CfTransport.TLS -> "plain TLS"
        CfTransport.PLAIN -> "no TLS"
    }

    private fun noteProbe(on: Network, probe: ProxyCore.CfProbe, bypassChecked: Boolean) {
        fun word(t: CfTransport) = when {
            t == CfTransport.BYPASS && !bypassChecked -> "not checked (root mode)"
            probe.worksFully(t) -> "works"
            probe.works(t) -> "answers, but cut off after a few KB"
            else -> "blocked"
        }
        ProxyCore.note(
            "CF proxy check over ${describeNetwork(on)}: TLS ${word(CfTransport.TLS)}, " +
                "TLS with the bypass ${word(CfTransport.BYPASS)}, without TLS ${word(CfTransport.PLAIN)}"
        )
    }

    /** Replaces the running session with a fresh core; safe to call from that session. */
    private fun restartSession() {
        val old = session
        session = scope.launch {
            old?.cancel()
            runSession(settings, restart = true)
        }
    }

    private fun onDefaultNetwork(n: Network) {
        val previous = network
        network = n
        if (previous == n) return
        if (previous == null && !networkLost) return // the first report after the service starts
        val back = networkLost
        ProxyCore.note(
            when {
                startedWithoutNetwork -> "Network is up (${describeNetwork(n)})"
                back -> "Network is back (${describeNetwork(n)})"
                else -> "Network changed to ${describeNetwork(n)}"
            }
        )
        startedWithoutNetwork = false
        networkLost = false
        applyPoolPause()
        forgetCfCheck()
        // Networks flap while switching: Wi-Fi reconnected 3 times in 20 s once, and
        // weak Wi-Fi swapped with mobile data every ~12 s on 16 Nov. A return after a
        // loss restarts soon; a switch waits longer, and is dropped if the phone is
        // back on the network the core runs on by then.
        pendingRestart?.cancel()
        pendingRestart = scope.launch {
            delay(if (back) NETWORK_BACK_SETTLE_MS else NETWORK_SWITCH_SETTLE_MS)
            val now = network
            if (now == coreNetwork && !lostSinceStart) {
                ProxyCore.note("Back on ${describeNetwork(now)}, where the proxy core runs; not restarting")
                return@launch
            }
            ProxyCore.note("Restarting the proxy core on ${describeNetwork(now)}")
            autoRestartAt = NEVER // a new network gets its own watchdog restart
            cfFailureCheckAt = NEVER
            freshPickNext = true
            restartSession()
        }
    }

    private fun onNetworkLost(n: Network) {
        if (n != network) return
        network = null
        networkLost = true
        lostSinceStart = true
        pendingRestart?.cancel()
        forgetCfCheck()
        applyPoolPause()
        ProxyCore.note("Network lost; waiting for it to come back (connection pool paused)")
    }

    /** The last CF check was for a network the phone has left: its cards and status go. */
    private fun forgetCfCheck() {
        cfCheckJob?.cancel()
        ProxyCore.setCfCheck(null)
    }

    /** The free port the core suggested, if the port was busy and may still be changed. */
    private fun firstRunFreePort(status: ProxyStatus): Int? {
        val error = status.error?.takeIf { it.code == "port_in_use" } ?: return null
        val store = SettingsStore(this)
        if (!store.autoPort) return null
        store.autoPort = false // once: a port that is busy again stays an error for the user
        return error.suggestedPort
    }

    private fun enterForeground(): Boolean = try {
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, buildNotification(null),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        )
        true
    } catch (e: Exception) {
        // E.g. a sticky restart that the system no longer allows to go foreground.
        Log.w(TAG, "Cannot enter foreground", e)
        false
    }

    private fun notify(n: Notification) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, n)
    }

    private fun buildNotification(status: ProxyStatus?): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ProxyService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val text = if (status?.running == true && status.listening) {
            getString(R.string.notif_running, settings.host, settings.port, status.active)
        } else {
            getString(R.string.notif_starting)
        }
        val builder = NotificationCompat.Builder(this, App.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, getString(R.string.action_stop), stop)

        ProxyCore.link(settings)?.let { link ->
            val tg = PendingIntent.getActivity(
                this, 2, Intent(Intent.ACTION_VIEW, link.toUri()), PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, getString(R.string.action_open_telegram), tg)
        }
        return builder.build()
    }

    companion object {
        private const val TAG = "ProxyService"
        private const val NOTIFICATION_ID = 1
        private const val POLL_MS = 2_000L
        private const val ROOT_CHECK_MS = 10_000L
        private const val ROOT_POLL_MS = 2_000L

        /** The module looks for a request every 5 s; then it restarts nfqws and writes its status. */
        private const val ROOT_SWITCH_WAIT_MS = 40_000L
        private const val ROOT_RETRY_MS = 30 * 60_000L
        private const val STARTUP_POLL_MS = 500L
        private const val NETWORK_BACK_SETTLE_MS = 3_000L
        private const val NETWORK_SWITCH_SETTLE_MS = 15_000L
        private const val AUTO_RESTART_COOLDOWN_MS = 10 * 60_000L

        /** A watchdog restart checks the CF connection again unless a check finished this lately. */
        private const val RECHECK_AFTER_RESTART_MS = 2 * 60_000L
        private const val CF_FAILURE_RECHECK_MS = 10 * 60_000L
        private const val POOL_PAUSE_DELAY_MS = 60_000L
        private const val NEVER = Long.MIN_VALUE / 2
        private const val ACTION_START = "start"
        private const val ACTION_RESTART = "restart"
        private const val ACTION_STOP = "stop"

        /**
         * Ways "Choose automatically" saw carry nothing although its check passed them;
         * kept for the app process, so a stop and start doesn't go through the stall again.
         */
        private val stalledWays = StalledWays()

        /** Networks where H2 for media kept failing; kept for the app process like [stalledWays]. */
        private val h2Off = H2Off()

        /** H2 for media is off on [on] for now because it kept failing there (for the report). */
        fun h2OffOn(on: Any?): Boolean = on != null && h2Off.on(on, SystemClock.elapsedRealtime())

        /** Starts the proxy, or restarts it with the saved settings when [restart] is true. */
        fun start(context: Context, restart: Boolean = false) {
            startRequestedAt = android.os.SystemClock.elapsedRealtime()
            val intent = Intent(context, ProxyService::class.java)
                .setAction(if (restart) ACTION_RESTART else ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            ProxyWatch.setWanted(context, false)
            BootReceiver.markBootHandled(context)
            context.stopService(Intent(context, ProxyService::class.java))
        }

        /** When [start] was last called (elapsedRealtime); [ProxyWatch.revive] waits for it. */
        @Volatile
        var startRequestedAt = Long.MIN_VALUE / 2
            private set

        /** The service exists in this process (between onCreate and onDestroy). */
        @Volatile
        var running = false
            private set
    }
}

/** Whether the core's WebSocket pool waits: the screen has been off a while, or there's no network. */
internal fun poolPaused(screenPaused: Boolean, networkLost: Boolean): Boolean = screenPaused || networkLost
