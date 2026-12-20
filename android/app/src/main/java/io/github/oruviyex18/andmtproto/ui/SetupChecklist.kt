package io.github.oruviyex18.andmtproto.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import io.github.oruviyex18.andmtproto.App
import io.github.oruviyex18.andmtproto.R

/** The steps that keep the proxy running in the background, in the order the checklist shows them. */
enum class SetupStep { BACKGROUND, AUTOSTART, BOOT, NOTIFICATIONS }

/** Which autostart list this phone has: none (stock Android), MIUI's (readable) or another maker's (not readable). */
enum class AutostartKind { NONE, MIUI, OEM }

/**
 * One checklist step: [done] when the app read it as set or the user confirmed or
 * skipped it; [confirm]: the user can tick it by hand ("Done"), where the app can't
 * read the setting reliably; [skip]: the user can say it isn't needed.
 */
data class SetupItem(val step: SetupStep, val done: Boolean, val confirm: Boolean = false, val skip: Boolean = false)

/** What the app read on this phone and what the user ticked by hand. */
data class SetupFacts(
    val batteryExempt: Boolean,
    val miui: Boolean,
    val backgroundConfirmed: Boolean,
    val autostart: AutostartKind,
    /** MIUI's Autostart switch: on, off, or null where it can't be read. */
    val miuiAutostart: Boolean?,
    val autostartConfirmed: Boolean,
    val startOnBoot: Boolean,
    val bootSkipped: Boolean,
    val notifications: Boolean,
    val notificationsSkipped: Boolean,
)

/**
 * The checklist's steps. Background work counts as done once Android reports the
 * battery exemption; on MIUI / HyperOS the user may also confirm it, since some
 * builds don't grant the exemption for "No restrictions". Autostart: MIUI's switch is
 * read where possible, other makers' lists never, so there the user confirms it.
 */
fun setupItems(f: SetupFacts): List<SetupItem> = buildList {
    add(SetupItem(SetupStep.BACKGROUND, f.batteryExempt || (f.miui && f.backgroundConfirmed), confirm = f.miui))
    when (f.autostart) {
        AutostartKind.NONE -> Unit
        AutostartKind.MIUI -> add(SetupItem(SetupStep.AUTOSTART, f.miuiAutostart == true || f.autostartConfirmed, confirm = true))
        AutostartKind.OEM -> add(SetupItem(SetupStep.AUTOSTART, f.autostartConfirmed, confirm = true))
    }
    add(SetupItem(SetupStep.BOOT, f.startOnBoot || f.bootSkipped, skip = true))
    add(SetupItem(SetupStep.NOTIFICATIONS, f.notifications || f.notificationsSkipped, skip = true))
}

/**
 * Steps to count as "Not needed" once, on the first start after an update to the
 * checklist. Only Start on boot: the earlier version had its own switch, so off was
 * the user's choice. Notifications that are off are no such choice on Android 13+,
 * where the app asks only at the first Start, so they stay an open step.
 */
fun earlierChoices(updated: Boolean, startOnBoot: Boolean): Set<SetupStep> =
    if (updated && !startOnBoot) setOf(SetupStep.BOOT) else emptySet()

/**
 * After the notification permission came back refused: open the app's notification
 * settings only when Android showed no dialog, i.e. it's denied for good. The
 * rationale flag alone can't tell: it is false before a first ask, after a dialog
 * closed without an answer, and after a second "Don't allow" as well as when no
 * dialog shows. So the app must have asked before ([askedBefore]), and the flag must
 * be false both before and after (true before means the user just answered).
 */
fun settingsAfterRefusal(granted: Boolean, askedBefore: Boolean, rationaleBefore: Boolean, rationaleAfter: Boolean) =
    !granted && askedBefore && !rationaleBefore && !rationaleAfter

private const val KEY_NOTIFICATIONS_ASKED = "notifications_asked"

/**
 * The app has asked for the notification permission before: the checklist or the start
 * button since this version, and on an update every earlier version's start button
 * ([MainViewModel] sets it once then), so a permission denied for good before the
 * update opens the settings at the first tap.
 */
internal fun Context.notificationsAsked(): Boolean = uiPrefs().getBoolean(KEY_NOTIFICATIONS_ASKED, false)

internal fun Context.markNotificationsAsked() {
    uiPrefs().edit { putBoolean(KEY_NOTIFICATIONS_ASKED, true) }
}

/** The app's small UI flags file, shared by the main screen and the checklist. */
internal fun Context.uiPrefs(): SharedPreferences = getSharedPreferences("ui", Context.MODE_PRIVATE)

/** What the user ticked or skipped by hand, and the actions the checklist needs from the screen. */
class SetupActions(
    val backgroundConfirmed: Boolean,
    val autostartConfirmed: Boolean,
    val bootSkipped: Boolean,
    val notificationsSkipped: Boolean,
    val confirm: (SetupStep) -> Unit,
    val skip: (SetupStep) -> Unit,
    val turnOnBoot: () -> Unit,
)

/**
 * One card with every step that keeps the proxy running in the background. Each step
 * opens the right system screen; the app reads the setting back when the user returns
 * and ticks the step, or the user ticks it by hand where it can't be read. Only the
 * first open step is expanded, so it reads as one thing to do at a time; tapping
 * another step's title opens that one. The card is gone once every step is done.
 */
@Composable
fun SetupChecklist(startOnBoot: Boolean, actions: SetupActions) {
    val context = LocalContext.current
    val pm = remember { context.getSystemService(PowerManager::class.java) }
    val exempt = rememberOnResume { pm.isIgnoringBatteryOptimizations(context.packageName) }
    val miuiAutostart = rememberOnResume { if (isMiui) context.miuiAutostartEnabled() else null }
    val notifications = rememberOnResume { context.proxyNotificationShown() }
    val items = setupItems(
        SetupFacts(
            batteryExempt = exempt,
            miui = isMiui,
            backgroundConfirmed = actions.backgroundConfirmed,
            autostart = when {
                isMiui -> AutostartKind.MIUI
                oemAutostart != null -> AutostartKind.OEM
                else -> AutostartKind.NONE
            },
            miuiAutostart = miuiAutostart,
            autostartConfirmed = actions.autostartConfirmed,
            startOnBoot = startOnBoot,
            bootSkipped = actions.bootSkipped,
            notifications = notifications,
            notificationsSkipped = actions.notificationsSkipped,
        )
    )
    if (items.all { it.done }) return
    var chosen by rememberSaveable { mutableStateOf<SetupStep?>(null) }
    val open = items.firstOrNull { it.step == chosen && !it.done } ?: items.first { !it.done }

    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        ),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.setup_title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.setup_progress, items.count { it.done }, items.size),
                style = MaterialTheme.typography.labelLarge,
            )
            Text(stringResource(R.string.setup_intro), style = MaterialTheme.typography.bodyMedium)
            items.forEachIndexed { index, item ->
                val title = stringResource(item.step.title)
                if (item.done) {
                    Text("✓  $title", style = MaterialTheme.typography.bodyLarge)
                } else if (item != open) {
                    // A button for screen readers, at least 48 dp tall to tap.
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable(role = Role.Button) { chosen = item.step },
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Text("${index + 1}.  $title", style = MaterialTheme.typography.bodyLarge)
                    }
                } else {
                    OpenStep(index + 1, title, item, miuiAutostart, actions)
                }
            }
        }
    }
}

@Composable
private fun OpenStep(number: Int, title: String, item: SetupItem, miuiAutostart: Boolean?, actions: SetupActions) {
    val context = LocalContext.current
    // Android 13+ before the permission is granted: the system's one-tap dialog. Where
    // Android no longer shows it (denied for good), the app's notification settings
    // ([settingsAfterRefusal]); never right after the user refused or closed it.
    val prompt = item.step == SetupStep.NOTIFICATIONS && Build.VERSION.SDK_INT >= 33 &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED
    fun rationale() = Build.VERSION.SDK_INT >= 33 && context.findActivity()
        ?.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS) == true
    var rationaleBefore by rememberSaveable { mutableStateOf(false) }
    var askedBefore by rememberSaveable { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (settingsAfterRefusal(granted, askedBefore, rationaleBefore, rationale())) context.openNotificationSettings()
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row {
            Text("$number.", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.width(8.dp))
            Text(title, style = MaterialTheme.typography.titleSmall)
        }
        Text(stringResource(stepHint(item.step, miuiAutostart)), style = MaterialTheme.typography.bodyMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                if (prompt) {
                    rationaleBefore = rationale()
                    askedBefore = context.notificationsAsked()
                    context.markNotificationsAsked()
                    permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
                else stepAction(context, item.step, actions)
            }) {
                Text(stringResource(if (prompt) R.string.setup_notifications_allow else stepButton(item.step)))
            }
            if (item.confirm) TextButton(onClick = { actions.confirm(item.step) }) { Text(stringResource(R.string.card_done)) }
            if (item.skip) TextButton(onClick = { actions.skip(item.step) }) { Text(stringResource(R.string.setup_skip)) }
        }
    }
}

private val SetupStep.title: Int
    @StringRes get() = when (this) {
        SetupStep.BACKGROUND -> R.string.card_background_title
        SetupStep.AUTOSTART -> R.string.card_autostart_title
        SetupStep.BOOT -> R.string.setup_boot_title
        SetupStep.NOTIFICATIONS -> R.string.setup_notifications_title
    }

@StringRes
private fun stepHint(step: SetupStep, miuiAutostart: Boolean?): Int = when (step) {
    SetupStep.BACKGROUND -> if (isMiui) R.string.miui_background_hint else R.string.battery_hint
    SetupStep.AUTOSTART -> when {
        isMiui -> if (miuiAutostart == null) R.string.miui_autostart_unknown else R.string.miui_autostart_hint
        else -> oemAutostart?.hint ?: R.string.miui_autostart_unknown
    }
    SetupStep.BOOT -> R.string.setup_boot_hint
    SetupStep.NOTIFICATIONS -> R.string.setup_notifications_hint
}

@StringRes
private fun stepButton(step: SetupStep): Int = when (step) {
    SetupStep.BACKGROUND -> R.string.battery_button
    SetupStep.AUTOSTART -> R.string.miui_button
    SetupStep.BOOT -> R.string.setup_boot_button
    SetupStep.NOTIFICATIONS -> R.string.setup_notifications_button
}

private fun stepAction(context: Context, step: SetupStep, actions: SetupActions) {
    when (step) {
        SetupStep.BACKGROUND -> context.openBatteryOptimizationSettings()
        SetupStep.AUTOSTART -> oemAutostart?.let { context.openOemAutostart(it) } ?: context.openMiuiAutostart()
        SetupStep.BOOT -> actions.turnOnBoot()
        SetupStep.NOTIFICATIONS -> context.openNotificationSettings()
    }
}

/** The proxy's notification can show: the app's notifications are on, and on Android 8+ its channel too. */
internal fun Context.proxyNotificationShown(): Boolean =
    NotificationManagerCompat.from(this).areNotificationsEnabled() && !proxyChannelOff()

private fun Context.proxyChannelOff(): Boolean = Build.VERSION.SDK_INT >= 26 &&
    getSystemService(NotificationManager::class.java)?.getNotificationChannel(App.CHANNEL_ID)
        ?.importance == NotificationManager.IMPORTANCE_NONE

/**
 * Where the proxy's notification is turned on: the proxy channel's settings when only
 * that channel is off, else the app's notification settings (Android 8+), else the
 * app's system settings page.
 */
internal fun Context.openNotificationSettings() {
    val appOn = NotificationManagerCompat.from(this).areNotificationsEnabled()
    val opened = Build.VERSION.SDK_INT >= 26 && startActivitySafely(
        if (appOn && proxyChannelOff()) {
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, App.CHANNEL_ID)
        } else {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        }
    )
    if (!opened) startActivitySafely(appDetailsIntent())
}
