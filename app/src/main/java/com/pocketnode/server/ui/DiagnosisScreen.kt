package com.pocketnode.server.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pocketnode.server.LocalNetworkAccess
import com.pocketnode.server.R
import com.pocketnode.server.container
import com.pocketnode.server.hardware.BatteryExemption
import com.pocketnode.server.hardware.DeviceSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.ZoneId

/** Geräteprofil und Protokoll, zum Kopieren in einen Fehlerbericht. */
@Composable
fun DiagnosisScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val app = context.container
    val entries by app.eventLog.entries.collectAsStateWithLifecycle()
    val thermal by app.thermalMonitor.level.collectAsStateWithLifecycle()
    var snapshot by remember { mutableStateOf<DeviceSnapshot?>(null) }
    LaunchedEffect(Unit) {
        while (true) {
            snapshot = withContext(Dispatchers.IO) { app.deviceInfo.snapshot() }
            delay(5_000)
        }
    }
    val profile = snapshot?.let { s ->
        listOf(
            stringResource(R.string.diag_soc, s.socModel),
            stringResource(R.string.diag_cores, s.cpuCores, s.recommendedThreads),
            stringResource(R.string.overview_ram, s.availableRamMb / 1024.0, s.totalRamMb / 1024.0),
            stringResource(R.string.diag_addresses, s.addresses.joinToString { "${it.label} ${it.ip}" }.ifEmpty { "–" }),
            stringResource(R.string.diag_local_network, yesNo(LocalNetworkAccess.isGranted(context))),
            stringResource(R.string.diag_battery_exempt, yesNo(BatteryExemption.isExempt(context))),
            stringResource(R.string.diag_thermal, thermal.name.lowercase()),
        )
    }.orEmpty()
    val log = formatLog(entries.takeLast(200), ZoneId.systemDefault())

    Column(
        modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.tab_diagnosis), style = MaterialTheme.typography.headlineMedium)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                profile.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
            }
        }
        // Stufe 4: Hier kommt der NPU-Test hin.
        OutlinedButton(onClick = {
            val text = (profile + "" + log).joinToString("\n")
            context.getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("PocketNode", text))
        }) { Text(stringResource(R.string.diag_copy)) }
        Text(stringResource(R.string.diag_log), style = MaterialTheme.typography.titleMedium)
        SelectionContainer {
            Text(
                log.ifEmpty { stringResource(R.string.diag_log_empty) },
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun yesNo(value: Boolean): String = stringResource(if (value) R.string.yes else R.string.no)
