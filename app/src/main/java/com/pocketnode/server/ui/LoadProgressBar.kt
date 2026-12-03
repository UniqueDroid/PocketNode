package com.pocketnode.server.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.pocketnode.server.R
import com.pocketnode.server.hardware.LoadProgress

private const val GIB = 1024.0 * 1024.0 * 1024.0

/** Bar plus "RAM 2.1 / 4.9 GB" while a model loads; determinate only with a memory estimate. */
@Composable
fun LoadProgressBar(progress: LoadProgress, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth()) {
        val fraction = progress.fraction
        if (fraction != null) LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
        else LinearProgressIndicator(Modifier.fillMaxWidth())
        val used = progress.labelUsedBytes / GIB
        Text(
            progress.requiredBytes?.takeIf { it > 0 }
                ?.let { stringResource(R.string.load_progress, used, it / GIB) }
                ?: stringResource(R.string.load_progress_unknown, used),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
