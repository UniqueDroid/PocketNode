package com.pocketnode.server.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pocketnode.server.R
import com.pocketnode.server.profile.CandidateResult
import com.pocketnode.server.profile.EngineChoice
import com.pocketnode.server.profile.ProfileSource
import com.pocketnode.server.profile.typicalRequestSeconds
import java.io.File

/** "Engine optimization" card: progress, result table with winner, start, cancel and export. */
@Composable
fun OptimizationCard(viewModel: DiagnosisViewModel) {
    val context = LocalContext.current
    val status by viewModel.optimization.collectAsStateWithLifecycle()
    val canStart by viewModel.canStartOptimization.collectAsStateWithLifecycle()
    val npuChanged by viewModel.npuChanged.collectAsStateWithLifecycle()
    val exportFailed by viewModel.exportFailed.collectAsStateWithLifecycle()
    val run = status.optimizing
    val result = status.lastResult

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.opt_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.opt_hint), style = MaterialTheme.typography.bodySmall)
            Text(profileLineText(profileLine(status)), style = MaterialTheme.typography.bodyMedium)
            if (status.engineOutdated) {
                Text(stringResource(R.string.opt_outdated), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            // The hint applies as soon as there is a measurement it refers to.
            if (npuChanged && result != null) {
                Text(stringResource(R.string.opt_npu_changed), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (run != null) {
                Text(
                    stringResource(
                        R.string.opt_running, run.index, run.total,
                        candidateLabel(run.candidate.accelerator, run.candidate.cpuThreads, run.candidate.options),
                    ),
                )
                LinearProgressIndicator(progress = { run.index.toFloat() / run.total.coerceAtLeast(1) }, modifier = Modifier.fillMaxWidth())
                OutlinedButton(onClick = viewModel::cancelOptimization) { Text(stringResource(R.string.cancel)) }
            } else {
                Button(onClick = viewModel::startOptimization, enabled = canStart) { Text(stringResource(R.string.opt_start)) }
            }
            status.lastProblem?.let {
                Text(stringResource(optimizationProblemText(it)), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (result == null) {
                Text(stringResource(R.string.opt_no_result), style = MaterialTheme.typography.bodySmall)
            } else {
                Text(result.modelName, style = MaterialTheme.typography.labelMedium)
                ResultTable(result.candidates, result.choice)
                result.choice?.let { choice ->
                    Text(winnerText(choice), fontWeight = FontWeight.Bold)
                    val options = winnerOptionTexts(choice)
                    if (options.isNotEmpty()) {
                        Text(options.map { stringResource(it) }.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                    }
                }
                refinementHint(result)?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall) }
            }
            OutlinedButton(
                onClick = { viewModel.exportProfile { shareProfile(context, it) } },
                enabled = status.source == ProfileSource.MEASURED,
            ) { Text(stringResource(R.string.opt_export)) }
            if (exportFailed) {
                Text(stringResource(R.string.opt_export_failed), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/**
 * One block per candidate instead of a wide table: on a phone six columns wrapped in the middle of a word.
 * Row 1: candidate and result (winner in bold), row 2: measured values or the reason for the failure.
 */
@Composable
private fun ResultTable(candidates: List<CandidateResult>, choice: EngineChoice?) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        candidates.forEach { c ->
            val winner = isWinner(c, choice)
            val detail = candidateErrorDetail(c.error)?.let { candidateErrorText(it) }
            Column {
                Text(
                    stringResource(R.string.opt_row_title, candidateLabel(c), stringResource(candidateOutcomeText(c.outcome))),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (winner) FontWeight.Bold else FontWeight.Normal,
                )
                val metrics = listOfNotNull(
                    c.loadMs?.let { stringResource(R.string.opt_metric_load, oneDecimal(it / 1000.0)) },
                    c.prefillTps?.let { stringResource(R.string.opt_metric_prefill, oneDecimal(it)) },
                    c.decodeTps?.let { stringResource(R.string.opt_metric_decode, oneDecimal(it)) },
                    c.memoryMb?.let { stringResource(R.string.opt_metric_memory, it) },
                    typicalRequestSeconds(c)?.let { stringResource(R.string.opt_metric_typical, oneDecimal(it)) },
                )
                if (metrics.isNotEmpty()) Text(metrics.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                detail?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}

/** Share menu with the exported JSON file; the app grants read access only to exactly this file. */
private fun shareProfile(context: Context, file: File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.profiles", file)
    val send = Intent(Intent.ACTION_SEND)
        .setType("application/json")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        context.startActivity(Intent.createChooser(send, context.getString(R.string.opt_export_chooser)))
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, R.string.opt_export_failed, Toast.LENGTH_SHORT).show()
    }
}

/** "NPU libraries" card: list, add (with a one-time warning), remove all. */
@Composable
fun NpuLibrariesCard(viewModel: DiagnosisViewModel) {
    val context = LocalContext.current
    val libraries by viewModel.npuLibraries.collectAsStateWithLifecycle()
    val message by viewModel.npuMessage.collectAsStateWithLifecycle()
    val accepted by viewModel.npuWarningAccepted.collectAsStateWithLifecycle()
    var showWarning by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.importNpu(uris.map { uri -> displayName(context, uri) to { context.contentResolver.openInputStream(uri) } })
        }
    }
    // Different vendors assign different types to .so and ZIP; hence offer all files.
    val pick = { picker.launch(arrayOf("*/*")) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.npu_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.npu_hint), style = MaterialTheme.typography.bodySmall)
            if (libraries.isEmpty()) {
                Text(stringResource(R.string.npu_empty), style = MaterialTheme.typography.bodyMedium)
            } else {
                libraries.forEach {
                    Text(
                        stringResource(R.string.npu_item, it.name, stringResource(R.string.npu_size_mb, it.sizeBytes / 1_048_576.0), it.sha256.take(12)),
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = { if (accepted) pick() else showWarning = true }) { Text(stringResource(R.string.npu_add)) }
                OutlinedButton(onClick = viewModel::removeNpu, enabled = libraries.isNotEmpty()) { Text(stringResource(R.string.npu_remove_all)) }
            }
            when (val m = message) {
                is NpuMessage.Added -> Text(stringResource(R.string.npu_msg_added, m.count), style = MaterialTheme.typography.bodySmall)
                is NpuMessage.Rejected -> Text(stringResource(npuImportProblemText(m.problem)), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                NpuMessage.Removed -> Text(stringResource(R.string.npu_msg_removed), style = MaterialTheme.typography.bodySmall)
                NpuMessage.Failed -> Text(stringResource(R.string.npu_msg_failed), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                null -> Unit
            }
        }
    }

    if (showWarning) {
        AlertDialog(
            onDismissRequest = { showWarning = false },
            title = { Text(stringResource(R.string.npu_warning_title)) },
            text = { Text(stringResource(R.string.npu_warning_text)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.acceptNpuWarning()
                    showWarning = false
                    pick()
                }) { Text(stringResource(R.string.npu_warning_continue)) }
            },
            dismissButton = { TextButton(onClick = { showWarning = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/** File name from the file dialog; without one, the last path segment of the address. */
private fun displayName(context: Context, uri: Uri): String {
    val fromProvider = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()
    return fromProvider ?: uri.lastPathSegment.orEmpty().substringAfterLast('/')
}
