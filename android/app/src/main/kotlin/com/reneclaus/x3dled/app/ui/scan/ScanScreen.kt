package com.reneclaus.x3dled.app.ui.scan

import android.Manifest
import android.content.pm.PackageManager
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.reneclaus.x3dled.app.BuildConfig
import com.reneclaus.x3dled.app.scan.LiveColorScan
import com.reneclaus.x3dled.app.scan.RescanTarget
import com.reneclaus.x3dled.app.scan.ScanUiState
import com.reneclaus.x3dled.core.colorscan.ColorScanSession

/**
 * Color scan: the tree plays an RGB code while the user walks around it with the camera; the
 * phone identifies LEDs live and solves their 3D positions when the scan is finished.
 */
@Composable
fun ScanScreen(
    viewModel: ScanViewModel,
    /** The result was saved or applied to a tree: leave the scan page for that tree. */
    onTreeSaved: () -> Unit,
    modifier: Modifier = Modifier,
    /** Leave the scan page without a result (back to the trees). */
    onClose: () -> Unit = {},
    /** The top-right buttons shared with the other pages (the connection). */
    topBarActions: @Composable RowScope.() -> Unit = {}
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

    // Leaving: the page fades out over the next one, and a SurfaceView ignores the fade, so the
    // camera goes at once. A result being saved stays on screen while it is written and the page
    // fades (the controller clears it once saved).
    var leaving by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf<com.reneclaus.x3dled.app.scan.ScanResult?>(null) }
    fun leave(then: () -> Unit) {
        leaving = true
        then()
    }
    fun saved(ok: Boolean) {
        if (ok) leave(onTreeSaved) else saving = null
    }

    val result = state.result ?: saving
    if (result != null) {
        ScanResultPage(
            result = result,
            onSave = { name, heightM ->
                saving = result
                viewModel.saveResult(name, heightM, ::saved)
            },
            onUpdate = { heightM ->
                saving = result
                viewModel.updateRescannedTree(heightM, ::saved)
            },
            onDiscard = viewModel::discardResult,
            saving = saving != null,
            modifier = modifier
        )
        return
    }

    val close = { leave(onClose) }
    BackHandler(enabled = !state.busy && !leaving, onBack = close)

    ScanPage(
        state = state,
        actions = viewModel,
        onClose = close,
        topBarActions = topBarActions,
        modifier = modifier
    ) {
        if (leaving) {
            // No camera while the page fades out.
        } else if (!hasCamera) {
            Button(
                onClick = { permLauncher.launch(Manifest.permission.CAMERA) },
                modifier = Modifier.align(Alignment.Center).testTag("scan_grant_camera")
            ) {
                Text("Grant camera permission")
            }
        } else {
            AndroidView(
                modifier = Modifier.fillMaxSize().testTag("scan_camera"),
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        holder.addCallback(
                            object : SurfaceHolder.Callback {
                                override fun surfaceCreated(holder: SurfaceHolder) = Unit

                                override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) {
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
        }
    }
}

/** Scanning, paused, finishing or solving: the page cannot be left. */
private val ScanUiState.busy: Boolean get() = scanning || calibrating || solving || finishing

/**
 * The scan page without its camera and view model: the camera ([camera], 9:16) in the top two
 * thirds with the identified LEDs over it and the progress bar on the left; the guide views of
 * the tree (side and top) below it, or before a scan what to do; the controls at the bottom.
 */
@Composable
fun ScanPage(
    state: ScanUiState,
    actions: ScanActions,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    topBarActions: @Composable RowScope.() -> Unit = {},
    camera: @Composable BoxScope.() -> Unit = {}
) {
    val live = state.live
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
    Column(modifier = modifier.fillMaxSize().background(Color.Black).testTag("scan_screen")) {
        Box(modifier = Modifier.weight(2f).fillMaxWidth()) {
            Box(
                Modifier
                    .align(Alignment.Center)
                    .fillMaxHeight()
                    .aspectRatio(9f / 16f, matchHeightConstraintsFirst = true)
            ) {
                camera()
                LedOverlay(state, Modifier.fillMaxSize())
            }
            if (state.scanning && live != null) {
                ScanProgressBar(
                    live,
                    Modifier
                        .align(Alignment.CenterStart)
                        .padding(start = 10.dp, top = 56.dp, bottom = 24.dp)
                        .fillMaxHeight()
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().align(Alignment.TopStart).padding(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (!state.busy) {
                    IconButton(
                        onClick = onClose,
                        colors = IconButtonDefaults.iconButtonColors(containerColor = Color(0x99000000)),
                        modifier = Modifier.testTag("scan_close")
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Close scan", tint = Color.White)
                    }
                }
                Spacer(Modifier.weight(1f))
                if (BuildConfig.DEBUG) {
                    IconToggleButton(
                        checked = state.keepRawRecording,
                        onCheckedChange = actions::setKeepRawRecording,
                        enabled = !state.scanning,
                        modifier = Modifier.testTag("scan_keep_raw")
                    ) {
                        Icon(
                            Icons.Filled.FiberManualRecord,
                            contentDescription = "Save raw recordings",
                            tint = if (state.keepRawRecording) Color(0xFFEF4444) else Color(0xFF8A8F98)
                        )
                    }
                }
                topBarActions()
            }
            if (state.scanning) {
                TimeChip(state, Modifier.align(Alignment.TopCenter).padding(top = 14.dp))
            }
            Column(
                // Clear of the progress bar on the left.
                modifier = Modifier.align(Alignment.BottomCenter).padding(start = 64.dp, end = 12.dp, bottom = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) { StatusPills(state) }
        }
        Column(
            modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    state.solving || state.finishing -> Solving(state, Modifier.align(Alignment.Center))
                    state.scanning -> Row(
                        modifier = Modifier.fillMaxSize(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        val coverage = live?.coverage ?: ByteArray(0)
                        val azimuth = live?.viewAzimuth ?: Double.NaN
                        TreeSideView(
                            live?.guide,
                            coverage,
                            azimuth,
                            Modifier.weight(1f).fillMaxHeight().testTag("scan_side_view")
                        )
                        TreeTopView(
                            live?.guide,
                            coverage,
                            azimuth,
                            Modifier.weight(1f).fillMaxHeight().testTag("scan_top_view")
                        )
                    }
                    else -> BeforeScan(state, actions, Modifier.fillMaxSize())
                }
            }
            ScanControls(state, actions)
        }
    }
    }
}

/** Pause/Resume, Inspect (paused only) and Start/Finish. */
@Composable
private fun ScanControls(state: ScanUiState, actions: ScanActions) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        val wide = Modifier.weight(1f).height(48.dp)
        val tonal = ButtonDefaults.filledTonalButtonColors(containerColor = ControlGray, contentColor = Color.White)
        FilledTonalButton(
            onClick = if (state.paused) actions::resumeScan else actions::pauseScan,
            enabled = state.scanning,
            colors = tonal,
            modifier = wide.testTag("scan_pause")
        ) { Text(if (state.paused) "Resume" else "Pause", maxLines = 1) }
        // Inspect is a toggle: filled while the tree shows the progress.
        if (state.inspecting) {
            Button(onClick = { actions.setInspecting(false) }, modifier = wide.testTag("scan_inspect")) {
                Text("Inspect", maxLines = 1)
            }
        } else {
            FilledTonalButton(
                onClick = { actions.setInspecting(true) },
                enabled = state.paused,
                colors = tonal,
                modifier = wide.testTag("scan_inspect")
            ) { Text("Inspect", maxLines = 1) }
        }
        if (state.scanning) {
            Button(onClick = actions::stopScan, modifier = wide.testTag("scan_finish")) { Text("Finish", maxLines = 1) }
        } else {
            Button(
                onClick = actions::startScan,
                enabled = state.previewing && state.wledLabel != null && !state.calibrating && !state.finishing &&
                    !state.solving && state.result == null,
                modifier = wide.testTag("scan_start")
            ) { Text("Start", maxLines = 1) }
        }
    }
}

/** Before a scan: the controller, what to do, the rescan, the last message; debug recordings. */
@Composable
private fun BeforeScan(state: ScanUiState, actions: ScanActions, modifier: Modifier) {
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Without a controller the connection button pulses red (the top bar); Start waits for it.
        if (state.wledLabel != null) {
            Text(
                "${state.status} · ${state.wledLabel}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("scan_status")
            )
        }
        state.rescan?.let { RescanBanner(it, onCancel = actions::cancelRescan) }
        CameraWarnings(state.cameraWarnings)
        state.error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        state.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        Text(
            if (state.rescan != null) {
                "Earlier views count: walk to where the dashed rings are, the LEDs that still need a view. " +
                    "Green LEDs are placed, yellow ones found but still need views from elsewhere."
            } else {
                "Press Start, then walk slowly all the way around the tree, keeping the whole tree in view. " +
                    "Green LEDs are placed, yellow ones found but still need views from elsewhere, and " +
                    "dashed rings mark LEDs not found yet. Pause, then Inspect, to see them on the tree."
            },
            style = MaterialTheme.typography.bodySmall
        )
        if (BuildConfig.DEBUG) Takes(state, actions)
    }
}

@Composable
private fun Solving(state: ScanUiState, modifier: Modifier) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier.testTag("scan_solving")) {
        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        Spacer(Modifier.width(10.dp))
        Text(
            when {
                state.finishing -> "Finishing…"
                state.rescan != null -> "Solving 3D positions with the earlier scans… (up to two minutes)"
                else -> "Solving 3D positions… (up to a minute)"
            },
            style = MaterialTheme.typography.bodySmall
        )
    }
}

/** Scan time (without pauses), with a red dot while scanning and "Paused" while paused. */
@Composable
private fun TimeChip(state: ScanUiState, modifier: Modifier) {
    val sec = state.elapsedSec.toInt()
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(Color(0x99000000))
            .padding(horizontal = 10.dp, vertical = 4.dp)
            .testTag("scan_time")
    ) {
        if (!state.paused) {
            Spacer(Modifier.size(8.dp).clip(CircleShape).background(Color(0xFFEF4444)))
            Spacer(Modifier.width(6.dp))
        }
        Text(
            (if (state.paused) "Paused · " else "") + "%d:%02d".format(sec / 60, sec % 60),
            color = Color.White,
            style = MaterialTheme.typography.labelLarge
        )
    }
}

/** Where the camera falls short of what the scan asks for, before a scan (amber). */
@Composable
private fun CameraWarnings(warnings: List<String>) {
    if (warnings.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.testTag("scan_camera_warnings")) {
        for (w in warnings) Text(w, color = WarningAmber, style = MaterialTheme.typography.bodySmall)
    }
}

/**
 * Warnings over the bottom of the camera: calibrating, too fast, not yet in sync, falling behind,
 * a calibration that did not fully work, errors; the Inspect key.
 */
@Composable
private fun StatusPills(state: ScanUiState) {
    val s = state.live
    if (state.calibrating) {
        Pill("Calibrating colors: keep the whole tree in view", Color(0xCC000000), "scan_calibrating")
    }
    if (state.inspecting) {
        Pill("The tree shows green placed, yellow found, red not found", Color(0xCC000000), "scan_inspect_key")
    }
    if (state.scanning && !state.paused && s != null) {
        if (s.speedPxPerSec > SPEED_LIMIT_PX_S) Pill("Slow down", Color(0xE6B00020), "scan_slow_down")
        if (!s.latencyLocked) Pill("Syncing with the tree…", Color(0x99000000), "scan_syncing")
        if (s.backlog > 30) Pill("Phone is falling behind (${s.backlog} frames)", Color(0x99000000), "scan_backlog")
    }
    if (state.scanning && !state.paused) {
        state.calibrationWarning?.let { Pill(it, Color(0xE6A15C00), "scan_calibration_warning") }
    }
    if (state.scanning || state.calibrating) {
        (state.error ?: s?.error)?.let { Pill(it, Color(0xE6B00020), "scan_error") }
    }
}

@Composable
private fun Pill(text: String, background: Color, tag: String) {
    Text(
        text,
        color = Color.White,
        style = MaterialTheme.typography.labelLarge,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(background)
            .padding(horizontal = 12.dp, vertical = 5.dp)
            .testTag(tag)
    )
}

/**
 * Vertical progress: the share of LEDs localized (green, from the bottom) and identified but not
 * yet localized (yellow, above it), the percentage localized on top, and the three counts
 * along the bar, read bottom to top.
 */
@Composable
private fun ScanProgressBar(s: LiveColorScan.Snapshot, modifier: Modifier) {
    val n = s.ledCount.coerceAtLeast(1)
    val localized = s.captured.toFloat() / n
    val partial = s.weak.toFloat() / n
    Column(
        modifier = modifier
            .semantics { contentDescription = "${s.captured} of ${s.ledCount} LEDs localized" }
            .testTag("scan_progress"),
        horizontalAlignment = Alignment.Start
    ) {
        Text(
            "%d%%".format((100 * localized).toInt()),
            color = ScanColors.Localized,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xCC0E2A18))
                .padding(horizontal = 6.dp, vertical = 2.dp)
        )
        Spacer(Modifier.height(6.dp))
        Row(Modifier.weight(1f), verticalAlignment = Alignment.Bottom) {
            Canvas(Modifier.width(10.dp).fillMaxHeight().padding(start = 1.dp)) {
                val w = size.width
                val r = androidx.compose.ui.geometry.CornerRadius(w / 2, w / 2)
                drawRoundRect(Color(0x99FFFFFF).copy(alpha = 0.18f), cornerRadius = r)
                val hLoc = size.height * localized
                val hPart = size.height * partial
                if (hPart > 0f) {
                    drawRoundRect(
                        ScanColors.Partial.copy(alpha = 0.8f),
                        topLeft = Offset(0f, size.height - hLoc - hPart),
                        size = androidx.compose.ui.geometry.Size(w, hLoc + hPart),
                        cornerRadius = r
                    )
                }
                if (hLoc > 0f) {
                    drawRoundRect(
                        ScanColors.Localized,
                        topLeft = Offset(0f, size.height - hLoc),
                        size = androidx.compose.ui.geometry.Size(w, hLoc),
                        cornerRadius = r
                    )
                }
            }
            Spacer(Modifier.width(6.dp))
            Row(
                modifier = Modifier.verticalText(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                LegendEntry(ColorScanSession.CAPTURED, "${s.captured} Localized")
                LegendEntry(ColorScanSession.WEAK, "${s.weak} Partial")
                LegendEntry(ColorScanSession.UNSEEN, "${s.unseen} Unseen")
            }
        }
    }
}

@Composable
private fun LegendEntry(state: Int, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.size(10.dp)) {
            val r = size.minDimension / 2
            when (state) {
                ColorScanSession.CAPTURED -> drawCircle(ScanColors.Localized, r)
                ColorScanSession.WEAK -> drawCircle(ScanColors.Partial, r)
                else -> drawCircle(
                    ScanColors.Unseen,
                    r - 1.dp.toPx(),
                    style = Stroke(1.2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 3f)))
                )
            }
        }
        Spacer(Modifier.width(4.dp))
        Text(
            text,
            color = Color.White.copy(alpha = 0.85f),
            fontSize = 12.sp,
            maxLines = 1,
            modifier = Modifier
        )
    }
}

/** Lays the content out turned a quarter counterclockwise, so it reads from bottom to top. */
private fun Modifier.verticalText(): Modifier =
    this
        .layout { measurable, constraints ->
            val p = measurable.measure(
                Constraints(maxWidth = if (constraints.hasBoundedHeight) constraints.maxHeight else Constraints.Infinity)
            )
            layout(p.height, p.width) {
                p.place(x = (p.height - p.width) / 2, y = (p.width - p.height) / 2)
            }
        }
        .rotate(-90f)

@Composable
private fun RescanBanner(target: RescanTarget, onCancel: () -> Unit) {
    Card(Modifier.fillMaxWidth().testTag("scan_rescan_banner")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Rescan of \"${target.name}\"", style = MaterialTheme.typography.titleSmall)
            Text(
                "${target.measured} of ${target.ledCount} LEDs are measured from " +
                    (if (target.scans == 1) "one earlier scan" else "${target.scans} earlier scans") +
                    "; ${target.needViews} still need views. This scan is solved together with " +
                    (if (target.scans == 1) "it." else "them."),
                style = MaterialTheme.typography.bodySmall
            )
            TextButton(onClick = onCancel, modifier = Modifier.testTag("scan_rescan_cancel")) {
                Text("Scan a new tree instead")
            }
        }
    }
}

/**
 * The latest frame's identified LEDs (green localized, yellow not yet) and dashed rings where
 * LEDs not yet localized should be.
 */
@Composable
private fun LedOverlay(state: ScanUiState, modifier: Modifier) {
    Canvas(modifier) {
        val dot = 3.5.dp.toPx()
        for (d in state.identifiedDots) {
            val c = when (d.state) {
                ColorScanSession.CAPTURED -> ScanColors.Localized
                ColorScanSession.WEAK -> ScanColors.Partial
                else -> Color.White
            }
            val at = Offset(d.x * size.width, d.y * size.height)
            drawCircle(c.copy(alpha = 0.35f), dot * 2.2f, at)
            drawCircle(c, dot, at)
        }
        val pxScale = size.width / 1080f
        val dash = 3.dp.toPx()
        for (h in state.hintDots) {
            drawCircle(
                ScanColors.Unseen,
                radius = (h.size * pxScale).coerceIn(8.dp.toPx(), 30.dp.toPx()),
                center = Offset(h.x * size.width, h.y * size.height),
                style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(dash, dash)))
            )
        }
    }
}

/**
 * Image speed warning. At 2 ms exposure the decode yield collapsed above ~300 px/s (HISTORY.md 6.22); at
 * the scan's 1 ms it held from 0.44 (100-200 px/s) to 0.38 (450-700 px/s) on 2026-12-10 (HISTORY.md 6.24; DECISIONS.md S10).
 */
private const val SPEED_LIMIT_PX_S = 600.0

private val ControlGray = Color(0xFF262C35)

@Composable
private fun Takes(state: ScanUiState, actions: ScanActions) {
    if (state.takes.isEmpty()) return
    HorizontalDivider()
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = !open }, modifier = Modifier.testTag("scan_takes_toggle")) {
        Text((if (open) "Hide" else "Show") + " raw recordings (${state.takes.size})")
    }
    if (!open) return
    Text(
        "Pull with: adb exec-out run-as ${BuildConfig.APPLICATION_ID} tar cf - -C files/scans <name> | tar xf -",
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
                    actions.deleteTake(name)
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

/** Text color of the camera warnings before a scan. */
private val WarningAmber = Color(0xFFFBBF24)
