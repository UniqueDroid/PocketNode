package com.pocketnode.server.ui

import android.content.ClipData
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.height
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pocketnode.server.R
import com.pocketnode.server.hardware.BatteryExemption
import com.pocketnode.server.hardware.ThermalLevel
import com.pocketnode.server.service.ServerStatus

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OverviewScreen(viewModel: OverviewViewModel, modifier: Modifier = Modifier, onOpenServerMode: () -> Unit = {}) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val loadProgress by viewModel.loadProgress.collectAsStateWithLifecycle()
    val current = state ?: return
    var showKey by remember { mutableStateOf(false) }

    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Image(
            painter = painterResource(R.drawable.pocketnode_logo),
            contentDescription = stringResource(R.string.app_name),
            modifier = Modifier.height(44.dp),
        )
        Text(stringResource(R.string.tagline), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        StatusLine(current.status)

        if (current.fallbackNotice) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Text(
                    stringResource(R.string.overview_fallback, current.requestedAccelerator.orEmpty(), current.accelerator.orEmpty()),
                    modifier = Modifier.padding(12.dp),
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
        if (current.localNetworkWarning) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.overview_local_network), color = MaterialTheme.colorScheme.onErrorContainer)
                    val context = LocalContext.current
                    OutlinedButton(onClick = {
                        context.startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }) { Text(stringResource(R.string.overview_local_network_action)) }
                }
            }
        }
        if (current.batteryOptimized) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.overview_battery), color = MaterialTheme.colorScheme.onSecondaryContainer)
                    val context = LocalContext.current
                    OutlinedButton(onClick = { context.startActivity(BatteryExemption.requestIntent(context)) }) {
                        Text(stringResource(R.string.overview_battery_action))
                    }
                }
            }
        }
        if (current.chargeHint) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.overview_charge_hint), color = MaterialTheme.colorScheme.onSecondaryContainer)
                    val context = LocalContext.current
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { openBatterySettings(context) }) {
                            Text(stringResource(R.string.overview_charge_hint_settings))
                        }
                        TextButton(onClick = viewModel::dismissChargeHint) {
                            Text(stringResource(R.string.overview_charge_hint_hide))
                        }
                    }
                }
            }
        }
        if (current.authDisabled) {
            Text(stringResource(R.string.overview_auth_off), color = MaterialTheme.colorScheme.error)
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (current.status is ServerStatus.Running) {
                    if (current.addresses.isEmpty()) {
                        Text(stringResource(R.string.overview_no_address))
                    } else {
                        SelectionContainer {
                            Column {
                                current.addresses.forEach {
                                    Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleMedium)
                                }
                            }
                        }
                    }
                }
                val model = when {
                    current.loading != null -> stringResource(R.string.overview_loading, current.loading)
                    current.modelId != null -> stringResource(R.string.overview_model, "${current.modelId}   ${current.accelerator}")
                    else -> stringResource(R.string.overview_no_model)
                }
                Text(model)
                if (current.loading != null) loadProgress?.let { LoadProgressBar(it) }
                current.tokensPerSecond?.let { Text(stringResource(R.string.overview_speed, it, current.queue)) }
                    ?: Text(stringResource(R.string.overview_queue, current.queue))
                Text(stringResource(R.string.overview_ram, current.ramAvailableMb / 1024.0, current.ramTotalMb / 1024.0))
                ThermalLine(current)
                Text(profileLineText(current.profileLine))
                Text(stringResource(R.string.overview_soc, current.socModel), style = MaterialTheme.typography.bodySmall)
                current.lastError?.let {
                    Text(stringResource(R.string.overview_last_error, engineErrorString(it)), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        // FlowRow: on a narrow screen a button moves to the next line instead of wrapping its label.
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (current.status) {
                ServerStatus.Stopped, is ServerStatus.Failed, ServerStatus.BlockedByOptimization ->
                    Button(onClick = { viewModel.start() }) { ButtonLabel(stringResource(R.string.action_start)) }
                else -> Button(onClick = { viewModel.stop() }) { ButtonLabel(stringResource(R.string.action_stop)) }
            }
            OutlinedButton(onClick = { showKey = true }) { ButtonLabel(stringResource(R.string.action_show_key)) }
            if (current.status is ServerStatus.Running) {
                OutlinedButton(onClick = onOpenServerMode) { ButtonLabel(stringResource(R.string.overview_server_mode)) }
            }
        }
    }

    if (showKey) ApiKeyDialog(current.apiKey) { showKey = false }
}

/** Button label on one line; the guard against wrapping inside the button. */
@Composable
private fun ButtonLabel(text: String) = Text(text, maxLines = 1, softWrap = false)

@Composable
private fun ThermalLine(state: OverviewUiState) {
    val level = stringResource(thermalLabel(state.thermalLevel))
    val text = state.batteryTempC?.let { stringResource(R.string.overview_thermal_battery, level, it) }
        ?: stringResource(R.string.overview_thermal, level)
    Text(text, color = if (state.thermalWarning) MaterialTheme.colorScheme.error else LocalContentColor.current)
    if (state.thermalWarning) {
        val battery = state.batteryTempC?.let { "%.1f".format(it) } ?: "–"
        Text(stringResource(R.string.overview_thermal_paused, level, battery), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun StatusLine(status: ServerStatus) {
    val (text, color) = when (status) {
        is ServerStatus.Running -> stringResource(R.string.status_running) to Color(0xFF2E7D32)
        ServerStatus.Starting -> stringResource(R.string.status_starting) to MaterialTheme.colorScheme.onSurfaceVariant
        ServerStatus.Stopped -> stringResource(R.string.status_stopped) to MaterialTheme.colorScheme.onSurfaceVariant
        is ServerStatus.Failed -> stringResource(R.string.status_failed, causeString(status.cause)) to MaterialTheme.colorScheme.error
        ServerStatus.BlockedByOptimization -> stringResource(R.string.status_blocked_by_optimization) to MaterialTheme.colorScheme.error
    }
    Text("● $text", color = color, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun ApiKeyDialog(key: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val copied = stringResource(R.string.key_copied)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.key_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SelectionContainer { Text(key, fontFamily = FontFamily.Monospace) }
                QrCode(key)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("PocketNode API key", key))
                Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
            }) { Text(stringResource(R.string.action_copy)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) } },
    )
}

@Composable
private fun QrCode(text: String) {
    val matrix = remember(text) { qrMatrix(text) }
    Canvas(Modifier.size(220.dp).background(Color.White).padding(12.dp)) {
        val cell = size.minDimension / matrix.size
        matrix.forEachIndexed { y, row ->
            row.forEachIndexed { x, dark ->
                if (dark) drawRect(Color.Black, Offset(x * cell, y * cell), Size(cell + 0.5f, cell + 0.5f))
            }
        }
    }
}

/** Opens the system battery page, or the main settings when the device has no such page. */
private fun openBatterySettings(context: Context) {
    try {
        context.startActivity(Intent(Intent.ACTION_POWER_USAGE_SUMMARY).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        try {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            // No settings app at all: nothing sensible left to open.
        }
    }
}
