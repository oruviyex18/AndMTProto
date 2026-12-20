package io.github.oruviyex18.andmtproto.ui

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.StringRes
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.oruviyex18.andmtproto.AppUpdater
import io.github.oruviyex18.andmtproto.ProxyCore
import io.github.oruviyex18.andmtproto.ProxyService
import io.github.oruviyex18.andmtproto.ProxySettings
import io.github.oruviyex18.andmtproto.ProxyStatus
import io.github.oruviyex18.andmtproto.ProxyWatch
import io.github.oruviyex18.andmtproto.SettingsStore
import io.github.oruviyex18.andmtproto.UpdateCheck
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Saved settings, the draft being edited, and the proxy status for the screens. */
class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val store = SettingsStore(app)
    private val uiPrefs = app.getSharedPreferences("ui", Context.MODE_PRIVATE)

    private val _saved = MutableStateFlow(store.load())
    private val _draft = MutableStateFlow(SettingsDraft(_saved.value))
    private val _telegramLinked = MutableStateFlow(isLinked(_saved.value))
    private val _update = MutableStateFlow(UpdateCheck.available(app))
    private val _stop = MutableStateFlow(ProxyWatch.stopToExplain(app))
    private val _setupDone = MutableStateFlow(readSetupDone(app))

    /** Edits survive rotation because they live here, not in the composable. */
    val draft: StateFlow<SettingsDraft> = _draft.asStateFlow()
    val status: StateFlow<ProxyStatus> = ProxyCore.state

    /** The saved settings: what the proxy runs with, including the CF connection it uses now. */
    val saved: StateFlow<ProxySettings> = _saved.asStateFlow()

    /**
     * Telegram has used the proxy with the current port and secret. Remembered
     * across restarts; a new port or secret needs a new link, so it starts over.
     */
    val telegramLinked: StateFlow<Boolean> = _telegramLinked.asStateFlow()
    val update: StateFlow<UpdateCheck.Available?> = _update.asStateFlow()

    /** Why the phone last stopped the proxy, until the user dismisses it ([ProxyWatch]). */
    val stop: StateFlow<ProxyWatch.Stop?> = _stop.asStateFlow()

    /** "Update the app": checking GitHub (see [AppUpdater]). */
    val updater: StateFlow<AppUpdater.State> = AppUpdater.state

    /** Checklist steps the user ticked ("Done") or skipped ("Not needed") by hand ([SetupChecklist]). */
    val setupDone: StateFlow<Set<SetupStep>> = _setupDone.asStateFlow()

    /** ProxyService may move the port on the first start (see SettingsStore.autoPort). */
    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        val saved = store.load()
        if (saved == _saved.value) return@OnSharedPreferenceChangeListener
        val untouched = _draft.value == SettingsDraft(_saved.value)
        _saved.value = saved
        _telegramLinked.value = isLinked(saved)
        if (untouched) _draft.value = SettingsDraft(saved)
    }

    init {
        store.registerListener(settingsListener)
        ProxyCore.refresh()
        viewModelScope.launch {
            status.collect { if (it.running && it.routed > 0) markLinked() }
        }
    }

    fun edit(draft: SettingsDraft) {
        _draft.value = draft
    }

    sealed interface SaveResult {
        data object Unchanged : SaveResult
        data class Saved(val restarted: Boolean) : SaveResult
        /** [field] is the label of the first field that isn't a whole number. */
        data class Invalid(@StringRes val field: Int) : SaveResult
        /** [part] of the TLS bypass strategy isn't valid. */
        data class BadStrategy(val part: String) : SaveResult
    }

    /** Saves the draft if it changed and restarts a running proxy with it. */
    fun save(): SaveResult {
        var settings = when (val parsed = _draft.value.parse()) {
            is SettingsDraft.Parsed.NotANumber -> return SaveResult.Invalid(parsed.field)
            is SettingsDraft.Parsed.Valid -> parsed.settings
        }
        if (settings.cfAuto && _saved.value.cfAuto) {
            // "Choose automatically" stays on: keep the way ProxyService picked meanwhile.
            settings = settings.withCurrentCfTransport(_saved.value.cfTransport)
        }
        if (settings == _saved.value) return SaveResult.Unchanged
        if (settings.tlsBypass && settings.tlsStrategy != _saved.value.tlsStrategy) {
            ProxyCore.badTlsStrategyPart(settings.tlsStrategy)?.let { return SaveResult.BadStrategy(it) }
        }
        if (settings.port != _saved.value.port) store.autoPort = false // the user's choice
        persist(settings)
        _draft.value = SettingsDraft(settings)
        val restart = status.value.running
        if (restart) ProxyService.start(getApplication(), restart = true)
        return SaveResult.Saved(restart)
    }

    /** Saves [newPort] (suggested after a bind error), keeping other unsaved edits. */
    fun usePort(newPort: Int) {
        store.autoPort = false
        persist(_saved.value.copy(port = newPort))
        _draft.update { it.edit { copy(port = newPort) }.copy(port = newPort.toString()) }
    }

    /** Link for the saved settings, which are what the proxy runs with. */
    fun link(): String? = ProxyCore.link(_saved.value)

    /** Address the proxy listens on, from the saved settings. */
    fun savedAddress(): String = "${_saved.value.host}:${_saved.value.port}"

    /** [link] with the secret hidden but for its last 4 characters, for display. */
    fun maskedLink(): String? {
        val secret = _saved.value.secret
        return link()?.replace(secret, "••••••••" + secret.takeLast(4))
    }

    /** "Update the app": a newer release then shows the update card. */
    fun startUpdate() {
        viewModelScope.launch {
            AppUpdater.check(getApplication())
            _update.value = UpdateCheck.available(getApplication())
        }
    }

    /** The main screen is shown again: pick up a release the daily check found meanwhile. */
    fun onScreenResumed() {
        _update.value = UpdateCheck.available(getApplication())
        _stop.value = ProxyWatch.stopToExplain(getApplication())
    }

    fun dismissStop() {
        ProxyWatch.dismissStop(getApplication())
        _stop.value = null
    }

    fun closeUpdate() {
        AppUpdater.acknowledge()
        _update.value = UpdateCheck.available(getApplication())
    }

    fun dismissUpdate() {
        _update.value?.let { UpdateCheck.dismiss(getApplication(), it.version) }
        _update.value = null
    }

    /** The user ticked or skipped [step] by hand; kept for good. */
    fun markSetupDone(step: SetupStep) {
        uiPrefs.edit { putBoolean(setupKey(step), true) }
        _setupDone.update { it + step }
    }

    /** The checklist's "Turn on" for Start on boot, keeping other unsaved edits. */
    fun turnOnStartOnBoot() {
        persist(_saved.value.copy(startOnBoot = true))
        _draft.update { it.edit { copy(startOnBoot = true) } }
    }

    private fun readSetupDone(app: Application): Set<SetupStep> {
        migrateMiuiDone(app)
        keepEarlierChoices(app)
        return SetupStep.entries.filterTo(mutableSetOf()) { uiPrefs.getBoolean(setupKey(it), false) }
    }

    /**
     * Once, on the first start after an update to the checklist: Start on boot off or
     * notifications off were the user's own choice in the earlier version (it never
     * asked about them), so they count as "Not needed" rather than as open steps.
     * A fresh install has no earlier choices and gets the steps.
     */
    private fun keepEarlierChoices(app: Application) {
        if (uiPrefs.getBoolean(KEY_SETUP_SEEDED, false)) return
        val updated = try {
            app.packageManager.getPackageInfo(app.packageName, 0).let { it.firstInstallTime != it.lastUpdateTime }
        } catch (_: Exception) {
            false
        }
        uiPrefs.edit {
            if (updated && !_saved.value.startOnBoot) putBoolean(setupKey(SetupStep.BOOT), true)
            if (updated && !app.proxyNotificationShown()) putBoolean(setupKey(SetupStep.NOTIFICATIONS), true)
            putBoolean(KEY_SETUP_SEEDED, true)
        }
    }

    /**
     * Android.3's single MIUI card had one "Done" for both settings. Both are read back
     * now, so it only still counts for Autostart where that can't be read; the old key
     * is removed either way.
     */
    private fun migrateMiuiDone(app: Application) {
        if (uiPrefs.contains(KEY_LEGACY_MIUI_DONE)) {
            val carry = uiPrefs.getBoolean(KEY_LEGACY_MIUI_DONE, false) && app.miuiAutostartEnabled() == null
            uiPrefs.edit {
                remove(KEY_LEGACY_MIUI_DONE)
                if (carry) putBoolean(KEY_MIUI_AUTOSTART_DONE, true)
            }
        }
    }

    private fun markLinked() {
        if (_telegramLinked.value) return
        uiPrefs.edit { putString(KEY_LINKED, linkKey(_saved.value)) }
        _telegramLinked.value = true
    }

    private fun isLinked(settings: ProxySettings) = uiPrefs.getString(KEY_LINKED, null) == linkKey(settings)

    private fun linkKey(settings: ProxySettings) =
        "${settings.port}:${settings.secret.hashCode()}:${settings.fakeTlsDomain}"

    override fun onCleared() {
        store.unregisterListener(settingsListener)
    }

    private fun persist(settings: ProxySettings) {
        store.save(settings)
        _saved.value = settings
        _telegramLinked.value = isLinked(settings)
    }

    private companion object {
        const val KEY_LINKED = "telegram_linked"
        const val KEY_MIUI_BACKGROUND_DONE = "miui_background_done"
        const val KEY_MIUI_AUTOSTART_DONE = "miui_autostart_done"
        const val KEY_OEM_AUTOSTART_DONE = "oem_autostart_done"

        /**
         * The keys the old separate cards used are kept, so a "Done" given there still
         * counts. Autostart's: MIUI's or another maker's, whichever this phone has.
         */
        fun setupKey(step: SetupStep): String = when (step) {
            SetupStep.BACKGROUND -> KEY_MIUI_BACKGROUND_DONE
            SetupStep.AUTOSTART -> if (isMiui) KEY_MIUI_AUTOSTART_DONE else KEY_OEM_AUTOSTART_DONE
            SetupStep.BOOT -> "setup_boot_skipped"
            SetupStep.NOTIFICATIONS -> "setup_notifications_skipped"
        }
        const val KEY_LEGACY_MIUI_DONE = "miui_done"
        const val KEY_SETUP_SEEDED = "setup_seeded"
    }
}
