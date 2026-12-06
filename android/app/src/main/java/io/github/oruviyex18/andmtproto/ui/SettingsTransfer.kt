package io.github.oruviyex18.andmtproto.ui

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.oruviyex18.andmtproto.ProxySettings
import io.github.oruviyex18.andmtproto.R
import io.github.oruviyex18.andmtproto.SettingsFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * Saves the settings on screen to a file and loads them from one, e.g. on a new
 * phone. Loaded settings fill the form; like any change they're saved when the
 * user leaves Settings. The file holds the proxy key, so saving asks first.
 */
@Composable
fun SettingsTransfer(draft: SettingsDraft, onLoaded: (ProxySettings) -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var warning by rememberSaveable { mutableStateOf(false) }
    // The settings on screen when the user chose to save, without the key and the
    // Worker and domain addresses: they survive Android closing the app while the
    // file picker is open, and saved UI state holds nothing private. The private
    // fields come from the form when the file is written.
    var keyless by rememberSaveable { mutableStateOf<String?>(null) }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val chosen = keyless
        keyless = null
        val onScreen = (draft.parse() as? SettingsDraft.Parsed.Valid)?.settings ?: draft.settings
        val settings = chosen?.let { SettingsFile.read(it, onScreen) }?.withPrivateFrom(onScreen)
        if (uri == null || settings == null) return@rememberLauncherForActivityResult
        val text = SettingsFile.write(settings)
        scope.launch {
            val ok = withContext(Dispatchers.IO) { writeText(context, uri, text) }
            context.toast(if (ok) R.string.settings_file_saved else R.string.settings_file_write_failed)
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = withContext(Dispatchers.IO) { readText(context, uri) }
            val loaded = text?.let { SettingsFile.read(it, draft.settings) }
            if (loaded == null) {
                context.toast(R.string.settings_file_not_ours, long = true)
            } else {
                onLoaded(loaded)
                context.toast(R.string.settings_file_loaded, long = true)
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.section_transfer).uppercase(),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(top = 12.dp),
        )
        Text(stringResource(R.string.settings_transfer_hint), style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                when (val parsed = draft.parse()) {
                    is SettingsDraft.Parsed.NotANumber -> context.toast(
                        resources.getString(R.string.invalid_number, resources.getString(parsed.field))
                    )
                    is SettingsDraft.Parsed.Valid -> warning = true
                }
            }) { Text(stringResource(R.string.settings_export)) }
            OutlinedButton(onClick = {
                open.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
            }) { Text(stringResource(R.string.settings_import)) }
        }
    }

    if (warning) {
        AlertDialog(
            onDismissRequest = { warning = false },
            title = { Text(stringResource(R.string.settings_export)) },
            text = { Text(stringResource(R.string.settings_export_warning)) },
            confirmButton = {
                TextButton(onClick = {
                    warning = false
                    val parsed = draft.parse() as? SettingsDraft.Parsed.Valid ?: return@TextButton
                    keyless = SettingsFile.write(parsed.settings.withoutPrivate())
                    create.launch(SettingsFile.FILE_NAME)
                }) { Text(stringResource(R.string.settings_export_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { warning = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}

private fun writeText(context: Context, uri: Uri, text: String): Boolean = try {
    context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray()) } != null
} catch (e: IOException) {
    Log.w(TAG, "Cannot write the settings file", e)
    false
} catch (e: SecurityException) {
    Log.w(TAG, "Cannot write the settings file", e)
    false
}

/** The file's text, or null if it can't be read or is too large to be a settings file. */
private fun readText(context: Context, uri: Uri): String? = try {
    context.contentResolver.openInputStream(uri)?.use { input ->
        val bytes = input.readAtMost(SettingsFile.MAX_BYTES + 1)
        if (bytes.size > SettingsFile.MAX_BYTES) null else bytes.toString(Charsets.UTF_8)
    }
} catch (e: IOException) {
    Log.w(TAG, "Cannot read the settings file", e)
    null
} catch (e: SecurityException) {
    Log.w(TAG, "Cannot read the settings file", e)
    null
}

private fun InputStream.readAtMost(limit: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (out.size() < limit) {
        val n = read(buf, 0, minOf(buf.size, limit - out.size()))
        if (n < 0) break
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}

private const val TAG = "SettingsTransfer"

/** The settings without the key and the user's Worker and domain addresses. */
private fun ProxySettings.withoutPrivate() =
    copy(secret = "", cfUserDomains = "", cfWorkerDomains = "", fakeTlsDomain = "", cfIp = "")

/** These settings with the key and addresses from [from]. */
private fun ProxySettings.withPrivateFrom(from: ProxySettings) = copy(
    secret = from.secret, cfUserDomains = from.cfUserDomains,
    cfWorkerDomains = from.cfWorkerDomains, fakeTlsDomain = from.fakeTlsDomain, cfIp = from.cfIp,
)
