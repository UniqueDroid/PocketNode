package com.pocketnode.server.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Button
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.pocketnode.server.models.ModelFolderState
import com.pocketnode.server.models.modelFolderState
import java.io.File
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pocketnode.server.R
import com.pocketnode.server.settings.AcceleratorPreference

@Composable
fun SettingsScreen(viewModel: SettingsViewModel, modifier: Modifier = Modifier) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val current = settings ?: return
    var portText by remember(current.port) { mutableStateOf(current.port.toString()) }
    var confirm by remember { mutableStateOf<Confirm?>(null) }

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.tab_settings), style = MaterialTheme.typography.headlineMedium)
        Text(stringResource(R.string.settings_restart_hint), style = MaterialTheme.typography.bodySmall)

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = portText,
                onValueChange = { portText = it.filter(Char::isDigit).take(5) },
                label = { Text(stringResource(R.string.settings_port)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                isError = message == SettingsMessage.InvalidPort,
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(onClick = { viewModel.setPort(portText) }) { Text(stringResource(R.string.settings_port_save)) }
        }
        if (message == SettingsMessage.InvalidPort) {
            Text(stringResource(R.string.settings_port_invalid), color = MaterialTheme.colorScheme.error)
        }
        HorizontalDivider()

        Text(stringResource(R.string.settings_accelerator), style = MaterialTheme.typography.titleMedium)
        listOf(
            AcceleratorPreference.AUTO to R.string.settings_acc_auto,
            AcceleratorPreference.GPU to R.string.settings_acc_gpu,
            AcceleratorPreference.CPU to R.string.settings_acc_cpu,
        ).forEach { (value, label) ->
            Row(
                Modifier.fillMaxWidth().selectable(selected = current.accelerator == value, onClick = { viewModel.setAccelerator(value) }),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = current.accelerator == value, onClick = { viewModel.setAccelerator(value) })
                Text(stringResource(label))
            }
        }
        HorizontalDivider()

        SwitchRow(stringResource(R.string.settings_auto_switch), current.autoSwitch) { viewModel.setAutoSwitch(it) }
        SwitchRow(stringResource(R.string.settings_cors), current.corsEnabled) { viewModel.setCors(it) }
        SwitchRow(stringResource(R.string.settings_autostart), current.autostart) { viewModel.setAutostart(it) }
        SwitchRow(stringResource(R.string.settings_server_mode_on_start), current.serverModeOnStart) { viewModel.setServerModeOnStart(it) }
        SwitchRow(stringResource(R.string.settings_conversation_reuse), current.conversationReuse) { viewModel.setConversationReuse(it) }
        Text(
            stringResource(R.string.settings_conversation_reuse_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(stringResource(R.string.settings_idle_unload))
        // Wrap instead of squeezing: in one row the five chips do not fit on every display.
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            IDLE_UNLOAD_CHOICES.forEach { minutes ->
                FilterChip(
                    selected = current.idleUnloadMinutes == minutes,
                    onClick = { viewModel.setIdleUnloadMinutes(minutes) },
                    label = {
                        Text(if (minutes == 0) stringResource(R.string.settings_idle_off) else stringResource(R.string.settings_idle_minutes, minutes))
                    },
                )
            }
        }
        SwitchRow(stringResource(R.string.settings_auth_off), current.authDisabled) { off ->
            if (off) confirm = Confirm.AuthOff else viewModel.setAuthDisabled(false)
        }
        HorizontalDivider()
        ModelFolderSection(current.modelFolder, message == SettingsMessage.FolderNotOnDevice, viewModel)
        HorizontalDivider()
        OutlinedButton(onClick = { confirm = Confirm.NewKey }) { Text(stringResource(R.string.settings_new_key)) }
    }

    confirm?.let { kind ->
        val (title, text) = when (kind) {
            Confirm.AuthOff -> R.string.settings_auth_off to R.string.settings_auth_off_text
            Confirm.NewKey -> R.string.settings_new_key to R.string.settings_new_key_text
        }
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(stringResource(title)) },
            text = { Text(stringResource(text)) },
            confirmButton = {
                TextButton(onClick = {
                    when (kind) {
                        Confirm.AuthOff -> viewModel.setAuthDisabled(true)
                        Confirm.NewKey -> viewModel.regenerateApiKey()
                    }
                    confirm = null
                }) { Text(stringResource(R.string.confirm)) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

private enum class Confirm { AuthOff, NewKey }

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

private val IDLE_UNLOAD_CHOICES = listOf(0, 15, 30, 60, 120)

@Composable
private fun ModelFolderSection(folder: String?, rejected: Boolean, viewModel: SettingsViewModel) {
    val context = LocalContext.current
    // Read again on resume (the user comes back from the system screen), not polled.
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumes++ }
    val hasAccess = remember(resumes) { Environment.isExternalStorageManager() }
    // The directory check touches the file system, so it runs off the main thread.
    val readable by produceState<Boolean?>(null, resumes, folder) {
        value = folder?.let { withContext(Dispatchers.IO) { File(it).let { dir -> dir.isDirectory && dir.canRead() } } }
    }
    val state = modelFolderState(folder, hasAccess) { readable ?: true }
    var settingsMissing by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        val documentId = try {
            DocumentsContract.getTreeDocumentId(uri)
        } catch (_: IllegalArgumentException) {
            null
        }
        viewModel.onFolderPicked(uri.authority, documentId, Environment.getExternalStorageDirectory().absolutePath)
    }

    Text(stringResource(R.string.settings_model_folder), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.settings_model_folder_hint), style = MaterialTheme.typography.bodySmall)
    val path = folder.orEmpty()
    Text(
        when (state) {
            ModelFolderState.NONE -> stringResource(R.string.settings_model_folder_none)
            ModelFolderState.NO_PERMISSION -> stringResource(R.string.settings_model_folder_no_permission, path)
            ModelFolderState.UNREADABLE -> stringResource(R.string.settings_model_folder_unreadable, path)
            ModelFolderState.OK -> stringResource(R.string.settings_model_folder_ok, path)
        },
        color = if (state == ModelFolderState.NO_PERMISSION || state == ModelFolderState.UNREADABLE) MaterialTheme.colorScheme.error else Color.Unspecified,
    )
    if (rejected) Text(stringResource(R.string.settings_model_folder_not_on_device), color = MaterialTheme.colorScheme.error)
    if (settingsMissing) Text(stringResource(R.string.settings_model_folder_no_settings), color = MaterialTheme.colorScheme.error)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!hasAccess) {
            Button(onClick = { settingsMissing = !openAllFilesAccessSettings(context) }) {
                Text(stringResource(R.string.settings_model_folder_grant))
            }
        }
        OutlinedButton(onClick = { picker.launch(null) }) { Text(stringResource(R.string.settings_model_folder_choose)) }
        if (folder != null) {
            OutlinedButton(onClick = { viewModel.clearFolder() }) { Text(stringResource(R.string.settings_model_folder_remove)) }
        }
    }
}

/** Opens the "All files access" screen of this app, or the general list; `false` if neither exists. */
private fun openAllFilesAccessSettings(context: Context): Boolean {
    val own = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.fromParts("package", context.packageName, null))
    return try {
        context.startActivity(own)
        true
    } catch (_: ActivityNotFoundException) {
        try {
            context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }
}
