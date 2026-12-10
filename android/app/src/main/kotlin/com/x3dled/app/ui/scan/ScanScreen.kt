package com.x3dled.app.ui.scan

import android.Manifest
import android.content.pm.PackageManager
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.x3dled.app.scan.LiveColorScan
import com.x3dled.app.scan.RescanTarget
import com.x3dled.app.scan.ScanResult
import com.x3dled.app.scan.ScanUiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Colour scan: the tree plays an RGB code while the user walks around it with the camera; the
 * phone identifies LEDs live and solves their 3D positions when the scan is stopped.
 */
@Composable
fun ScanScreen(
    viewModel: ScanViewModel,
    onTreeSaved: () -> Unit,
    onOpenConnect: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val state by viewModel.state.collectAsState()
    var hasCamera by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val permLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            hasCamera = granted
            if (granted) viewModel.onResume()
        }

    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    DisposableEffect(lifecycleOwner, hasCamera) {
        val obs =
            LifecycleEventObserver { _, e ->
                if (!hasCamera) return@LifecycleEventObserver
                when (e) {
                    Lifecycle.Event.ON_RESUME -> viewModel.onResume()
                    Lifecycle.Event.ON_PAUSE -> viewModel.onPause()
                    else -> Unit
                }
            }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(obs)
            viewModel.onPause()
        }
    }

    var details by remember { mutableStateOf(false) }
    Column(modifier = modifier.fillMaxSize().testTag("scan_screen")) {
        Box(
            modifier = Modifier.weight(1f).fillMaxWidth().background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            if (!hasCamera) {
                Button(
                    onClick = { permLauncher.launch(Manifest.permission.CAMERA) },
                    modifier = Modifier.testTag("scan_grant_camera")
                ) {
                    Text("Grant camera permission")
                }
            } else {
                Box(
                    Modifier.fillMaxHeight().aspectRatio(
                        9f / 16f,
                        matchHeightConstraintsFirst = true
                    )
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            SurfaceView(ctx).apply {
                                holder.addCallback(
                                    object : SurfaceHolder.Callback {
                                        override fun surfaceCreated(holder: SurfaceHolder) = Unit

                                        override fun surfaceChanged(
                                            h: SurfaceHolder,
                                            f: Int,
                                            w: Int,
                                            ht: Int
                                        ) {
                                            viewModel.setPreviewSurface(h.surface, w, ht)
                                        }

                                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                                            viewModel.setPreviewSurface(null, 0, 0)
                                        }
                                    }
                                )
                            }
                        }
                    )
                    LedOverlay(state, Modifier.fillMaxSize())
                    if (details) Hud(state, Modifier.align(Alignment.TopStart).padding(6.dp))
                    state.live?.let {
                        if (state.scanning) {
                            ScanBanner(
                                it,
                                Modifier.align(Alignment.BottomCenter).padding(8.dp)
                            )
                        }
                    }
                }
            }
        }
        Column(
            modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (state.wledLabel == null && !state.scanning) {
                Text(
                    "Connect to the tree's WLED controller to scan: the tree's LEDs play a colour " +
                        "code that identifies each one.",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("scan_no_wled")
                )
                OutlinedButton(
                    onClick = onOpenConnect,
                    modifier = Modifier.testTag("scan_open_connect")
                ) {
                    Text("Go to Connect")
                }
            }
            state.rescan?.let { t ->
                if (state.result == null && !state.solving) {
                    RescanBanner(t, enabled = !state.scanning, onCancel = viewModel::cancelRescan)
                }
            }
            ScanControls(state, viewModel)
            state.error?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall
                )
            }
            state.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            if (state.solving) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.testTag("scan_solving")
                ) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (state.rescan != null) {
                            "Solving 3D positions with the earlier scans… (up to two minutes)"
                        } else {
                            "Solving 3D positions… (up to a minute)"
                        },
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
            state.result?.let { r ->
                ResultCard(
                    result = r,
                    onSave = { name -> if (viewModel.saveResult(name) != null) onTreeSaved() },
                    onUpdate = { if (viewModel.updateRescannedTree() != null) onTreeSaved() },
                    onDiscard = viewModel::discardResult
                )
            }
            if (!state.scanning && state.result == null && !state.solving) {
                Text(
                    if (state.rescan != null) {
                        "Earlier views count, so walk to where the yellow rings are: they mark " +
                            "LEDs that still need a view. White dots are identified LEDs."
                    } else {
                        "Walk slowly all the way around the tree, keeping the whole tree in view. " +
                            "White dots are identified LEDs; yellow rings mark LEDs that still need a view."
                    },
                    style = MaterialTheme.typography.bodySmall
                )
            }
            HorizontalDivider()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = state.keepRawRecording,
                    onCheckedChange = viewModel::setKeepRawRecording,
                    enabled = !state.scanning,
                    modifier = Modifier.testTag("scan_keep_raw")
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "Keep raw recording (for desktop replay)",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = details, onCheckedChange = { details = it })
                Spacer(Modifier.width(8.dp))
                Text("Show camera details", style = MaterialTheme.typography.bodySmall)
            }
            Takes(state, viewModel)
        }
    }
}

@Composable
private fun ScanControls(state: ScanUiState, vm: ScanViewModel) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (state.scanning) {
            Button(
                onClick = vm::stopScan,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error
                ),
                modifier = Modifier.testTag("scan_stop")
            ) { Text("Stop  %.0f s".format(state.elapsedSec)) }
        } else {
            Button(
                onClick = vm::startScan,
                enabled =
                state.previewing &&
                    state.wledLabel != null &&
                    !state.finishing &&
                    !state.solving &&
                    state.result == null,
                modifier = Modifier.testTag("scan_start")
            ) { Text("Start scan") }
        }
        Column {
            Text(state.status, style = MaterialTheme.typography.bodyMedium)
            state.wledLabel?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
private fun RescanBanner(target: RescanTarget, enabled: Boolean, onCancel: () -> Unit) {
    Card(Modifier.fillMaxWidth().testTag("scan_rescan_banner")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Rescan of \"${target.name}\"", style = MaterialTheme.typography.titleSmall)
            Text(
                "${target.measured} of ${target.ledCount} LEDs are measured from " +
                    (
                        if (target.scans ==
                            1
                        ) {
                            "one earlier scan"
                        } else {
                            "${target.scans} earlier scans"
                        }
                        ) +
                    "; ${target.needViews} still need views. This scan is solved together with " +
                    (if (target.scans == 1) "it." else "them."),
                style = MaterialTheme.typography.bodySmall
            )
            TextButton(
                onClick = onCancel,
                enabled = enabled,
                modifier = Modifier.testTag("scan_rescan_cancel")
            ) { Text("Scan a new tree instead") }
        }
    }
}

@Composable
private fun ResultCard(
    result: ScanResult,
    onSave: (String) -> Unit,
    onUpdate: () -> Unit,
    onDiscard: () -> Unit
) {
    val rescan = result.rescan
    var name by remember(result) {
        mutableStateOf(
            rescan?.let { "${it.name} (rescan)" }
                ?: ("Tree " + SimpleDateFormat("MMM d HH:mm", Locale.getDefault()).format(Date()))
        )
    }
    Card(Modifier.fillMaxWidth().testTag("scan_result")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val cloud = result.cloud
            if (cloud != null) {
                Text(
                    "Placed ${cloud.measuredCount} of ${result.ledCount} LEDs" +
                        (rescan?.let { " (was ${it.measured})" } ?: "") +
                        (result.treeHeightM?.let { " · tree %.2f m tall".format(it) } ?: ""),
                    style = MaterialTheme.typography.titleSmall
                )
                result.keyframes?.takeIf { rescan != null }?.let { k ->
                    Text("Solved from ${k.takes} scans", style = MaterialTheme.typography.bodySmall)
                }
                if (result.notPlaced.isNotEmpty()) {
                    val shown = result.notPlaced.take(12).joinToString(", ")
                    Text(
                        "Interpolated from neighbours: $shown" +
                            if (result.notPlaced.size > 12) ", …" else "",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
            Text(result.summary, style = MaterialTheme.typography.bodySmall)
            if (cloud != null) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Tree name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("scan_tree_name")
                )
            }
            if (cloud != null && rescan != null) {
                Button(onClick = onUpdate, modifier = Modifier.testTag("scan_update")) {
                    Text("Update \"${rescan.name}\"")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (cloud != null) {
                    val save = { onSave(name.trim().ifEmpty { "Tree" }) }
                    if (rescan == null) {
                        Button(onClick = save, modifier = Modifier.testTag("scan_save")) {
                            Text("Save tree")
                        }
                    } else {
                        OutlinedButton(onClick = save, modifier = Modifier.testTag("scan_save")) {
                            Text("Save as new tree")
                        }
                    }
                }
                OutlinedButton(onClick = onDiscard, modifier = Modifier.testTag("scan_discard")) {
                    Text("Discard")
                }
            }
        }
    }
}

@Composable
private fun Hud(state: ScanUiState, modifier: Modifier) {
    val lines =
        listOf(
            "cam %.0f fps  proc %.0f fps  %.1f ms".format(
                state.camFps,
                state.procFps,
                state.procMs
            ),
            "blobs %d".format(state.blobs),
            "LED steps %d  late %.1f ms".format(state.ledSteps, state.ledMaxLateMs)
        )
    Text(
        lines.joinToString("\n"),
        color = Color.White,
        fontFamily = FontFamily.Monospace,
        fontSize = 10.sp,
        lineHeight = 12.sp,
        modifier = modifier.background(Color(0x99000000)).padding(4.dp)
    )
}

@Composable
private fun LedOverlay(state: ScanUiState, modifier: Modifier) {
    Canvas(modifier) {
        // Identified LEDs: small filled white dots.
        for (d in state.identifiedDots) {
            drawCircle(
                Color.White,
                radius = 2.5f,
                center = Offset(
                    d.x * size.width,
                    d.y * size.height
                )
            )
        }
        // Not yet captured LEDs, placed between their identified strand neighbours: yellow rings.
        val pxScale = size.width / 1080f
        for (h in state.hintDots) {
            drawCircle(
                Color(1f, 0.85f, 0f),
                radius = (h.size * pxScale).coerceIn(10f, 80f),
                center = Offset(h.x * size.width, h.y * size.height),
                style = Stroke(4f)
            )
        }
    }
}

/** Live progress: captured LEDs and image speed. */
@Composable
private fun ScanBanner(s: LiveColorScan.Snapshot, modifier: Modifier) {
    val fast = s.speedPxPerSec > SPEED_LIMIT_PX_S
    val text =
        buildString {
            append("%d / %d captured".format(s.captured, s.ledCount))
            if (s.weak > 0) append(" · %d need more views".format(s.weak))
            if (s.unseen > 0) append(" · %d not found".format(s.unseen))
            if (s.mapKeyframes > 0) {
                append("\n3D map: %d/%d views".format(s.mapRegistered, s.mapKeyframes))
                if (s.ledsOff > 0) append(" · %d LEDs done (dark)".format(s.ledsOff))
            }
            if (fast) append("\nSLOW DOWN")
            if (!s.latencyLocked) append("\nsyncing with the tree…")
            if (s.backlog > 30) append("\nphone is falling behind (%d frames)".format(s.backlog))
        }
    Text(
        text,
        color = Color.White,
        fontFamily = FontFamily.Monospace,
        fontSize = 13.sp,
        lineHeight = 16.sp,
        modifier =
        modifier
            .background(if (fast) Color(0xCCB00020) else Color(0x99000000))
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .testTag("scan_banner")
    )
}

/**
 * Image speed warning. At 2 ms exposure the decode yield collapsed above ~300 px/s (6.22); at
 * the scan's 1 ms it held from 0.44 (100-200 px/s) to 0.38 (450-700 px/s) on 2026-12-10 (6.24).
 */
private const val SPEED_LIMIT_PX_S = 600.0

@Composable
private fun Takes(state: ScanUiState, vm: ScanViewModel) {
    if (state.takes.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = !open }, modifier = Modifier.testTag("scan_takes_toggle")) {
        Text((if (open) "Hide" else "Show") + " raw recordings (${state.takes.size})")
    }
    if (!open) return
    Text(
        "Pull with: adb exec-out run-as com.x3dled.app tar cf - -C files/scans <name> | tar xf -",
        style = MaterialTheme.typography.bodySmall,
        fontFamily = FontFamily.Monospace,
        fontSize = 10.sp
    )
    var pendingDelete by remember { mutableStateOf<String?>(null) }
    pendingDelete?.let { name ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Delete recording?") },
            text = { Text(name) },
            confirmButton = {
                TextButton(onClick = {
                    vm.deleteTake(name)
                    pendingDelete = null
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("Cancel") } }
        )
    }
    for (t in state.takes) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(t.name, style = MaterialTheme.typography.bodySmall)
                Text(
                    "%.0f MB".format(t.sizeBytes / 1048576.0) +
                        (t.durationSec?.let { " · %.0f s".format(it) } ?: ""),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            IconButton(onClick = { pendingDelete = t.name }, enabled = !state.scanning) {
                Icon(Icons.Filled.Delete, contentDescription = "Delete ${t.name}")
            }
        }
    }
}
