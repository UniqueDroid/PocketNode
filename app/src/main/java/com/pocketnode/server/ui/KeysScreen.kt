package com.pocketnode.server.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pocketnode.server.R
import com.pocketnode.server.admin.ApiKey
import kotlinx.coroutines.launch

/** Longest key name, as in `ApiKeyStore`. */
private const val MAX_NAME = 40

private sealed interface KeyDialog {
    data object Create : KeyDialog
    data class Rename(val key: ApiKey) : KeyDialog
    data class Delete(val key: ApiKey) : KeyDialog
}

/** Copies [text] to the clipboard; a secret is marked sensitive so Android hides it in the clipboard preview. */
internal fun copyToClipboard(context: Context, text: String, sensitive: Boolean = false) {
    val clip = ClipData.newPlainText("PocketNode", text)
    // The flag exists from Android 13 (the minimum is 12); older versions have no clipboard preview to hide it from.
    if (sensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun KeysScreen(viewModel: KeysViewModel, modifier: Modifier = Modifier, createFirst: Boolean = false, onBack: () -> Unit) {
    val keys by viewModel.keys.collectAsStateWithLifecycle()
    val loaded by viewModel.loaded.collectAsStateWithLifecycle()
    val secret by viewModel.createdSecret.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    var dialog by remember { mutableStateOf<KeyDialog?>(if (createFirst) KeyDialog.Create else null) }

    BackHandler(onBack = onBack)
    // The secret lives in the activity-scoped ViewModel: when the screen is lost (rotation, theme change, back) it must
    // not wait there to reappear. It is deliberately not saved state.
    DisposableEffect(Unit) { onDispose { viewModel.dismissSecret() } }
    // Entering the screen reads the list again: keys change in the web admin as well.
    LaunchedEffect(Unit) {
        viewModel.clearMessage()
        viewModel.refresh()
    }

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TextButton(onClick = onBack) { Text(stringResource(R.string.keys_back)) }
        Text(stringResource(R.string.keys_title), style = MaterialTheme.typography.headlineMedium)
        Text(
            stringResource(R.string.keys_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(onClick = {
            viewModel.clearMessage()
            dialog = KeyDialog.Create
        }) { Text(stringResource(R.string.keys_create)) }
        if (message != null && dialog == null) {
            Text(keysMessageText(message), color = MaterialTheme.colorScheme.error)
        }
        if (loaded && keys.isEmpty()) {
            Text(stringResource(R.string.keys_empty))
        }
        keys.forEach { key ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(key.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f, fill = false))
                        if (key.blocked) {
                            Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.small) {
                                Text(
                                    stringResource(R.string.keys_blocked),
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                    Text("${key.prefix}…", fontFamily = FontFamily.Monospace)
                    Text(stringResource(R.string.keys_last_used, lastUsedText(key.lastUsedAt)), style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.keys_requests, key.requests), style = MaterialTheme.typography.bodySmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = {
                            viewModel.clearMessage()
                            dialog = KeyDialog.Rename(key)
                        }) { Text(stringResource(R.string.keys_rename)) }
                        TextButton(onClick = { viewModel.setBlocked(key.id, !key.blocked) }) {
                            Text(stringResource(if (key.blocked) R.string.keys_unblock else R.string.keys_block))
                        }
                        TextButton(onClick = { dialog = KeyDialog.Delete(key) }) {
                            Text(stringResource(R.string.keys_delete), color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }

    val scope = rememberCoroutineScope()
    when (val shown = dialog) {
        null -> Unit
        KeyDialog.Create -> NameDialog(
            title = R.string.keys_create,
            initial = "",
            message = message,
            onDismiss = {
                viewModel.clearMessage()
                dialog = null
            },
            onConfirm = { name, done ->
                scope.launch {
                    viewModel.clearMessage()
                    viewModel.create(name).join()
                    done()
                    // The secret dialog takes over on success; on an error the name dialog stays open with the text.
                    if (viewModel.message.value == null) dialog = null
                }
            },
        )
        is KeyDialog.Rename -> NameDialog(
            title = R.string.keys_rename,
            initial = shown.key.name,
            message = message,
            onDismiss = {
                viewModel.clearMessage()
                dialog = null
            },
            onConfirm = { name, done ->
                scope.launch {
                    viewModel.clearMessage()
                    viewModel.rename(shown.key.id, name).join()
                    done()
                    if (viewModel.message.value == null) dialog = null
                }
            },
        )
        is KeyDialog.Delete -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(stringResource(R.string.keys_delete)) },
            text = { Text(stringResource(R.string.keys_delete_text, shown.key.name)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.delete(shown.key.id)
                    dialog = null
                }) { Text(stringResource(R.string.keys_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    secret?.let { SecretDialog(it, onDone = viewModel::dismissSecret) }
}

@Composable
private fun NameDialog(title: Int, initial: String, message: KeysMessage?, onDismiss: () -> Unit, onConfirm: (String, done: () -> Unit) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    var busy by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(MAX_NAME) },
                    label = { Text(stringResource(R.string.keys_name)) },
                    singleLine = true,
                    isError = message != null,
                )
                if (message != null) Text(keysMessageText(message), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            // One tap per attempt: a second one would create the key twice (or report a stale "name taken").
            TextButton(enabled = !busy, onClick = {
                busy = true
                onConfirm(name) { busy = false }
            }) { Text(stringResource(R.string.confirm)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** The new secret, shown once. Dismissing (also by tapping outside) forgets it; nothing stores it. */
@Composable
private fun SecretDialog(secret: String, onDone: () -> Unit) {
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(stringResource(R.string.keys_secret_title)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(stringResource(R.string.keys_secret_once), color = MaterialTheme.colorScheme.error)
                SelectionContainer { Text(secret, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleMedium) }
                OutlinedButton(onClick = {
                    copyToClipboard(context, secret, sensitive = true)
                    copied = true
                }) { Text(stringResource(if (copied) R.string.keys_copied else R.string.keys_copy)) }
                QrCodeImage(secret, size = 180.dp)
            }
        },
        confirmButton = { TextButton(onClick = onDone) { Text(stringResource(R.string.keys_secret_done)) } },
    )
}

@Composable
private fun keysMessageText(message: KeysMessage?): String = when (message) {
    KeysMessage.NameTaken -> stringResource(R.string.keys_name_taken)
    KeysMessage.InvalidName -> stringResource(R.string.keys_name_invalid)
    KeysMessage.Unavailable -> stringResource(R.string.keys_unavailable)
    KeysMessage.Failed -> stringResource(R.string.keys_failed)
    null -> ""
}

/** Relative for the last week ("5 minutes ago"), a date after that, "never" without use. */
@Composable
private fun lastUsedText(lastUsedAt: Long?): String {
    if (lastUsedAt == null) return stringResource(R.string.keys_never_used)
    val now = System.currentTimeMillis()
    return if (now - lastUsedAt < DateUtils.WEEK_IN_MILLIS) {
        DateUtils.getRelativeTimeSpanString(lastUsedAt, now, DateUtils.MINUTE_IN_MILLIS).toString()
    } else {
        DateUtils.formatDateTime(LocalContext.current, lastUsedAt, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR)
    }
}
