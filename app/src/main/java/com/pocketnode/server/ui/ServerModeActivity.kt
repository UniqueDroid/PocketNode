package com.pocketnode.server.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color as AndroidColor
import androidx.core.graphics.drawable.toDrawable
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.pocketnode.server.R
import com.pocketnode.server.container
import com.pocketnode.server.service.ServerStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.random.Random

private const val REPOSITION_MS = 60_000L
private const val HINT_MS = 5_000L
private const val ADDRESS_REFRESH_MS = 30_000L

/**
 * Dark always-on screen for a phone that only serves: minimal brightness, screen kept on, no system bars,
 * status lines that move every minute (burn-in protection). Exit with a double tap or back; the server keeps running.
 */
class ServerModeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply { screenBrightness = 0.01f }
        window.setBackgroundDrawable(AndroidColor.BLACK.toDrawable())
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        val app = container
        setContent {
            ServerModeScreen(
                status = app.controller.status,
                heat = app.thermalMonitor.heat,
                primaryAddress = { app.deviceInfo.primaryAddress() },
                onExit = { finish() },
            )
        }
    }

    companion object {
        fun intent(context: Context) = Intent(context, ServerModeActivity::class.java)
    }
}

@Composable
private fun ServerModeScreen(
    status: kotlinx.coroutines.flow.StateFlow<ServerStatus>,
    heat: kotlinx.coroutines.flow.StateFlow<com.pocketnode.server.hardware.HeatReading>,
    primaryAddress: () -> String?,
    onExit: () -> Unit,
) {
    val current by status.collectAsStateWithLifecycle()
    val reading by heat.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    // IP lookup on IO, only while visible.
    val ip by produceState<String?>(null, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = withContext(Dispatchers.IO) { primaryAddress() }
                delay(ADDRESS_REFRESH_MS)
            }
        }
    }
    val port = (current as? ServerStatus.Running)?.port
    val address = if (ip != null && port != null) "http://$ip:$port" else null
    val lines = serverModeLines(current, address, reading)

    var screenW by remember { mutableIntStateOf(0) }
    var screenH by remember { mutableIntStateOf(0) }
    var blockW by remember { mutableIntStateOf(0) }
    var blockH by remember { mutableIntStateOf(0) }
    var position by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var tick by remember { mutableIntStateOf(0) }
    val random = remember { Random.Default }

    // The 60 s reposition timer runs only while the activity is visible.
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(REPOSITION_MS)
                tick++
            }
        }
    }
    LaunchedEffect(tick, screenW, screenH, blockW > 0) {
        if (screenW > 0 && blockW > 0) position = nextPosition(screenW, screenH, blockW, blockH, random)
    }

    val gesture = remember { ExitGesture { System.currentTimeMillis() } }
    var hintVisible by remember { mutableStateOf(false) }
    var hintTap by remember { mutableIntStateOf(0) }
    LaunchedEffect(hintTap) {
        if (hintTap > 0) {
            hintVisible = true
            delay(HINT_MS)
            hintVisible = false
        }
    }

    val grey = Color(0xFF8A8A8A)
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged { screenW = it.width; screenH = it.height }
            .pointerInput(Unit) {
                detectTapGestures(onTap = { if (gesture.tap()) onExit() else hintTap++ })
            },
    ) {
        // Clamp so a changing text height can never push the block off screen between repositions.
        val (x, y) = position?.let { (px, py) ->
            px.coerceIn(0, (screenW - blockW).coerceAtLeast(0)) to py.coerceIn(0, (screenH - blockH).coerceAtLeast(0))
        } ?: (0 to 0)
        Column(
            Modifier
                .offset { IntOffset(x, y) }
                .onSizeChanged { blockW = it.width; blockH = it.height }
                .padding(16.dp),
        ) {
            ServerModeText(lines, hintVisible, grey)
        }
    }
}

@Composable
private fun ServerModeText(lines: ServerModeLines, hintVisible: Boolean, color: Color) {
    val style = androidx.compose.ui.text.TextStyle(color = color, fontSize = 12.sp)
    Text(
        when (lines.kind) {
            ServerModeKind.RUNNING -> stringResource(R.string.server_mode_running)
            ServerModeKind.STARTING -> stringResource(R.string.server_mode_starting)
            ServerModeKind.BLOCKED -> stringResource(R.string.server_mode_blocked)
            ServerModeKind.FAILED ->
                lines.failureReason?.let { stringResource(R.string.server_mode_failed, causeString(it)) } ?: stringResource(R.string.server_mode_stopped)
            ServerModeKind.STOPPED -> stringResource(R.string.server_mode_stopped)
        },
        style = style,
    )
    if (lines.running) {
        Text(lines.address ?: stringResource(R.string.server_mode_no_address), style = style)
        Text(
            lines.model?.let { stringResource(R.string.server_mode_model, it, lines.accelerator.orEmpty()) }
                ?: stringResource(R.string.server_mode_no_model),
            style = style,
        )
        Text(
            lines.lastTokensPerSecond?.let { stringResource(R.string.server_mode_speed, it, lines.queue) }
                ?: stringResource(R.string.server_mode_queue, lines.queue),
            style = style,
        )
    }
    val level = stringResource(thermalLabel(lines.thermal))
    Text(
        lines.batteryC?.let { stringResource(R.string.overview_thermal_battery, level, it) } ?: stringResource(R.string.overview_thermal, level),
        style = style,
    )
    if (hintVisible) Text(stringResource(R.string.server_mode_hint), style = style)
}
