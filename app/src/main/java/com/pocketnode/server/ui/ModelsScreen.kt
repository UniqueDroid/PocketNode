package com.pocketnode.server.ui

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import com.pocketnode.server.models.FileNotReadableException
import kotlinx.coroutines.delay
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pocketnode.server.R
import com.pocketnode.server.container

@Composable
fun ModelsScreen(viewModel: ModelsViewModel, modifier: Modifier = Modifier) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val loadProgress by viewModel.loadProgress.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var confirmDelete by remember { mutableStateOf<String?>(null) }
    var showDownload by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { viewModel.refresh() }
    // Only query the progress while the screen is visible.
    LaunchedEffect(Unit) {
        while (true) {
            viewModel.pollDownloads()
            delay(1_000)
        }
    }

    val scope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            // The ContentResolver can block with cloud providers.
            val name = withContext(Dispatchers.IO) {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null }
            } ?: uri.lastPathSegment.orEmpty()
            viewModel.import(name) { context.contentResolver.openInputStream(uri) ?: throw FileNotReadableException() }
        }
    }

    Column(modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.tab_models), style = MaterialTheme.typography.headlineMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = { picker.launch(arrayOf("*/*")) }, enabled = state.importProgressMb == null) {
                Text(stringResource(R.string.models_import))
            }
            OutlinedButton(onClick = { showDownload = true }) { Text(stringResource(R.string.models_download)) }
        }
        state.downloads.forEach { (id, p) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (p.totalBytes > 0) stringResource(R.string.models_downloading_of, id, (p.bytes / MIB).toInt(), (p.totalBytes / MIB).toInt())
                    else stringResource(R.string.models_downloading, id, (p.bytes / MIB).toInt()),
                    Modifier.weight(1f),
                )
                TextButton(onClick = { viewModel.cancelDownload(id) }) { Text(stringResource(R.string.cancel)) }
            }
            if (p.totalBytes > 0) LinearProgressIndicator(progress = { p.bytes.toFloat() / p.totalBytes }, modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        state.importProgressMb?.let {
            Text(stringResource(R.string.models_importing, it.toInt()))
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        state.message?.let { message ->
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(messageText(message), Modifier.weight(1f))
                    TextButton(onClick = { viewModel.dismissMessage() }) { Text("OK") }
                }
                if (message is ModelsMessage.LoadFailed && loadAnywayOffered(message)) {
                    Column(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp)) {
                        OutlinedButton(onClick = { viewModel.loadAnyway(message.id) }) { Text(stringResource(R.string.models_load_anyway)) }
                        Text(stringResource(R.string.models_load_anyway_hint), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        if (state.models.isEmpty()) {
            Text(stringResource(R.string.models_empty, context.container.modelsDir.absolutePath))
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(state.models, key = { it.id }) { row ->
                Card(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(row.id, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f, fill = false))
                                if (row.vision) {
                                    // A badge, not an icon library: the app has no icon dependency.
                                    Surface(
                                        shape = MaterialTheme.shapes.small,
                                        color = MaterialTheme.colorScheme.secondaryContainer,
                                        modifier = Modifier.padding(start = 8.dp),
                                    ) {
                                        Text(
                                            stringResource(R.string.models_vision),
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        )
                                    }
                                }
                            }
                            val detail = stringResource(R.string.models_size, row.sizeMb.toInt()) + when {
                                row.loaded -> " · " + stringResource(R.string.models_loaded)
                                row.loading -> " · " + stringResource(R.string.models_loading)
                                else -> ""
                            } + if (row.fromFolder) " · " + stringResource(R.string.models_from_folder) else ""
                            Text(detail, style = MaterialTheme.typography.bodySmall)
                            if (row.loading) loadProgress?.let { LoadProgressBar(it, Modifier.padding(top = 4.dp)) }
                        }
                        if (!row.loaded && !row.loading) {
                            TextButton(onClick = { viewModel.load(row.id) }) { Text(stringResource(R.string.models_load)) }
                            if (!row.fromFolder) {
                                TextButton(onClick = { confirmDelete = row.id }) { Text(stringResource(R.string.models_delete)) }
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier)
    }

    if (showDownload) {
        DownloadDialog(onDismiss = { showDownload = false }) { url, token ->
            viewModel.download(url, token)
            showDownload = false
        }
    }

    confirmDelete?.let { id ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text(stringResource(R.string.models_delete_title, id)) },
            text = { Text(stringResource(R.string.models_delete_text)) },
            confirmButton = {
                TextButton(onClick = { viewModel.delete(id); confirmDelete = null }) { Text(stringResource(R.string.models_delete)) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun DownloadDialog(onDismiss: () -> Unit, onStart: (url: String, token: String?) -> Unit) {
    var url by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.models_download)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = url, onValueChange = { url = it }, singleLine = true,
                    label = { Text(stringResource(R.string.models_download_url)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
                OutlinedTextField(
                    value = token, onValueChange = { token = it }, singleLine = true,
                    label = { Text(stringResource(R.string.models_download_token)) },
                    visualTransformation = PasswordVisualTransformation(),
                )
                Text(stringResource(R.string.models_download_hint), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = { onStart(url, token.ifBlank { null }) }, enabled = url.isNotBlank()) {
                Text(stringResource(R.string.models_download_start))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

private const val MIB = 1024L * 1024

@Composable
private fun messageText(message: ModelsMessage): String = when (message) {
    is ModelsMessage.Imported -> stringResource(R.string.msg_imported, message.id)
    is ModelsMessage.NameTaken -> stringResource(R.string.msg_name_taken, message.id)
    is ModelsMessage.ImportFailed -> stringResource(R.string.msg_import_failed, reasonString(message.reason))
    is ModelsMessage.DeleteLoaded -> stringResource(R.string.msg_delete_loaded, message.id)
    is ModelsMessage.LoadFailed ->
        // A typed failure and a refusal for lack of memory are full sentences already; others keep the generic prefix.
        if (isTypedLoadFailure(message.error) || loadAnywayOffered(message)) engineErrorString(message.error, loadFailureContext = true)
        else stringResource(R.string.msg_load_failed, message.id, engineErrorString(message.error, loadFailureContext = true))
    ModelsMessage.ServerStopped -> stringResource(R.string.msg_server_stopped)
    is ModelsMessage.DownloadStarted -> stringResource(R.string.msg_download_started, message.id)
    is ModelsMessage.DownloadRejected -> stringResource(R.string.msg_download_rejected, reasonString(message.reason))
    is ModelsMessage.Downloaded -> stringResource(R.string.msg_downloaded, message.id)
    is ModelsMessage.DownloadFailed -> stringResource(R.string.msg_download_failed, message.id, reasonString(message.reason))
}
