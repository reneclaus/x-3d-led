package com.x3dled.app.ui.lab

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
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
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
import com.x3dled.app.lab.LabUiState
import com.x3dled.app.lab.LiveColorScan
import com.x3dled.core.lab.LabCameraMode
import com.x3dled.core.lab.LabExposureMode
import com.x3dled.core.lab.LabFocusMode
import com.x3dled.core.lab.LabLedPattern
import com.x3dled.core.lab.LabLedSegment
import com.x3dled.core.lab.LabPresets
import com.x3dled.core.lab.LabSettings
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Phase-0 capture lab: records high-fps colour video, GPU blobs, IMU and LED frames. */
@Composable
fun LabScreen(viewModel: LabViewModel, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val state by viewModel.state.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val preset by viewModel.preset.collectAsState()
    val bright by viewModel.brightPreview.collectAsState()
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

    Column(modifier = modifier.fillMaxSize().testTag("lab_screen")) {
        Box(
            modifier = Modifier.weight(1f).fillMaxWidth().background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            if (!hasCamera) {
                Button(onClick = { permLauncher.launch(Manifest.permission.CAMERA) }) {
                    Text("Grant camera permission")
                }
            } else {
                Box(Modifier.fillMaxHeight().aspectRatio(9f / 16f, matchHeightConstraintsFirst = true)) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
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
                    BlobOverlay(state, Modifier.fillMaxSize())
                    Hud(state, Modifier.align(Alignment.TopStart).padding(6.dp))
                    state.scan?.let { ScanBanner(it, Modifier.align(Alignment.BottomCenter).padding(8.dp)) }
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
            RecordRow(state, viewModel)
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            state.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            if (state.solvedTake != null) {
                Button(onClick = viewModel::saveSolvedAsProfile) { Text("Save as tree profile") }
            }
            if (state.recording) DistanceRow(state, viewModel)
            PresetPicker(preset.title, enabled = !state.recording) { viewModel.selectPreset(it) }
            Text(preset.instructions, style = MaterialTheme.typography.bodySmall)
            if (state.wledLabel == null) {
                Text(
                    "No WLED connected (Connect tab): takes will be camera-only.",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall
                )
            }
            var advanced by remember { mutableStateOf(false) }
            TextButton(onClick = { advanced = !advanced }) {
                Text(if (advanced) "Hide advanced settings" else "Advanced settings")
            }
            if (advanced) {
                AdvancedSettings(settings, enabled = !state.recording, onChange = viewModel::updateSettings)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = bright, onCheckedChange = viewModel::setBrightPreview)
                    Spacer(Modifier.width(8.dp))
                    Text("Brighten preview (display only)")
                }
            }
            HorizontalDivider()
            Recordings(state, viewModel)
        }
    }
}

@Composable
private fun RecordRow(state: LabUiState, vm: LabViewModel) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (state.recording) {
            Button(
                onClick = vm::stopRecording,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.testTag("lab_stop")
            ) { Text("Stop  %.0f s".format(state.elapsedSec)) }
        } else {
            Button(
                onClick = vm::startRecording,
                enabled = state.previewing && !state.saving && !state.solving,
                modifier = Modifier.testTag("lab_record")
            ) { Text(if (state.saving) "Saving…" else if (state.solving) "Solving…" else "Record") }
        }
        Column {
            Text(state.status, style = MaterialTheme.typography.bodyMedium)
            state.wledLabel?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DistanceRow(state: LabUiState, vm: LabViewModel) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (d in listOf("Far", "Mid", "Close")) {
            FilterChip(
                selected = state.distanceTag == d,
                onClick = { vm.mark("distance", d) },
                label = { Text(d) }
            )
        }
        OutlinedButton(onClick = { vm.mark("mark", "user") }) { Text("Mark") }
    }
}

@Composable
private fun PresetPicker(title: String, enabled: Boolean, onPick: (com.x3dled.core.lab.LabPreset) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, enabled = enabled) { Text(title) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (p in LabPresets.ALL) {
                DropdownMenuItem(text = { Text(p.title) }, onClick = {
                    open = false
                    onPick(p)
                })
            }
        }
    }
}

@Composable
private fun Hud(state: LabUiState, modifier: Modifier) {
    val focus = state.focusM?.let { "%.2f m".format(it) } ?: "-"
    val lines =
        listOf(
            "cam %.0f fps  proc %.0f fps  %.1f ms".format(state.camFps, state.procFps, state.procMs),
            "exp %.0f us  ISO %d  focus %s".format(state.exposureUs, state.iso, focus),
            "blobs %d (%d)  video %d".format(state.blobs, state.blobsDetected, state.encodedFrames),
            "LED %s %.0f Hz  steps %d  late %.1f ms".format(
                state.ledPattern, state.ledHz, state.ledSteps, state.ledMaxLateMs
            )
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
private fun BlobOverlay(state: LabUiState, modifier: Modifier) {
    Canvas(modifier) {
        for (d in state.dots) {
            val c = Color(d.r, d.g, d.b)
            val rad = (2f + sqrt(d.size.coerceAtLeast(1f))) * size.width / 1080f * 2f
            drawCircle(c, radius = rad.coerceAtLeast(3f), center = Offset(d.x * size.width, d.y * size.height), style = Stroke(1.5f))
        }
        // Identified LEDs (live colour scan): small filled white dots inside the blob rings.
        for (d in state.scanDots) {
            drawCircle(Color.White, radius = 2.5f, center = Offset(d.x * size.width, d.y * size.height))
        }
        // Not yet captured LEDs, placed between their identified strand neighbours: yellow rings.
        val pxScale = size.width / 1080f
        for (h in state.scanHints) {
            drawCircle(
                Color(1f, 0.85f, 0f),
                radius = (h.size * pxScale).coerceIn(10f, 80f),
                center = Offset(h.x * size.width, h.y * size.height),
                style = Stroke(4f)
            )
        }
    }
}

/** Live colour-scan progress: identified LEDs, image speed (keep it under ~300 px/s). */
@Composable
private fun ScanBanner(s: LiveColorScan.Snapshot, modifier: Modifier) {
    val fast = s.speedPxPerSec > SPEED_LIMIT_PX_S
    val text =
        buildString {
            append("%d / %d captured".format(s.captured, s.ledCount))
            if (s.weak > 0) append(" · %d need more views".format(s.weak))
            if (s.unseen > 0) append(" · %d not found".format(s.unseen))
            append("\nspeed %.0f px/s".format(s.speedPxPerSec))
            if (fast) append("  SLOW DOWN")
            append("   latency %.0f ms%s".format(s.latencyMs, if (s.latencyLocked) "" else "?"))
            append("   kf %d".format(s.keyframes))
            if (s.backlog > 30) append("   lag %d".format(s.backlog))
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
    )
}

/**
 * Image speed warning. At 2 ms exposure the decode yield collapsed above ~300 px/s (6.22); at
 * the scan's 1 ms it held from 0.44 (100-200 px/s) to 0.38 (450-700 px/s) on 2026-12-10 (6.24).
 */
private const val SPEED_LIMIT_PX_S = 600.0

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> ChipRow(label: String, options: List<T>, selected: T, enabled: Boolean, text: (T) -> String, onPick: (T) -> Unit) {
    Text(label, style = MaterialTheme.typography.labelMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (o in options) {
            FilterChip(selected = o == selected, enabled = enabled, onClick = { onPick(o) }, label = { Text(text(o)) })
        }
    }
}

@Composable
private fun LabeledSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    enabled: Boolean,
    format: (Float) -> String,
    onChange: (Float) -> Unit
) {
    Text("$label: ${format(value)}", style = MaterialTheme.typography.labelMedium)
    Slider(value = value, onValueChange = onChange, valueRange = range, enabled = enabled)
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
        Spacer(Modifier.width(8.dp))
        Text(label)
    }
}

@Composable
private fun AdvancedSettings(s: LabSettings, enabled: Boolean, onChange: (LabSettings) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ChipRow("Camera", LabCameraMode.entries, s.cameraMode, enabled, { "${it.fps} fps" + if (it.highSpeed) " HS" else "" }) {
            onChange(s.copy(cameraMode = it, presetId = "custom"))
        }
        ChipRow("Exposure", LabExposureMode.entries, s.exposureMode, enabled, { it.label }) {
            onChange(s.copy(exposureMode = it, presetId = "custom"))
        }
        if (s.exposureMode == LabExposureMode.MANUAL) {
            ChipRow("Exposure time", listOf(250, 500, 1000, 2000, 4000, 8000, 16000), s.exposureUs, enabled, {
                if (it < 1000) "$it us" else "${it / 1000} ms"
            }) { onChange(s.copy(exposureUs = it, presetId = "custom")) }
            ChipRow("ISO", listOf(100, 200, 400, 800, 1600, 3200), s.iso, enabled, { "$it" }) {
                onChange(s.copy(iso = it, presetId = "custom"))
            }
        } else {
            LabeledSlider("EV compensation", s.evCompensation.toFloat(), -4f..2f, enabled, { "%+.1f".format(it) }) {
                onChange(s.copy(evCompensation = (it * 3).roundToInt() / 3.0, presetId = "custom"))
            }
        }
        ChipRow("Focus", LabFocusMode.entries, s.focusMode, enabled, { it.label }) {
            onChange(s.copy(focusMode = it, presetId = "custom"))
        }
        if (s.focusMode == LabFocusMode.FIXED) {
            LabeledSlider("Focus distance", s.focusDistanceM.toFloat(), 0.3f..4f, enabled, { "%.2f m".format(it) }) {
                onChange(s.copy(focusDistanceM = (it * 20).roundToInt() / 20.0, presetId = "custom"))
            }
        }
        SwitchRow("Optical stabilisation", s.opticalStabilization, enabled) {
            onChange(s.copy(opticalStabilization = it, presetId = "custom"))
        }
        val seg = s.ledSegments.firstOrNull() ?: LabLedSegment(LabLedPattern.CODE_RGB, 30.0)
        if (s.ledSegments.size > 1 || seg.durationSec != null) {
            Text(
                "Preset schedule: " + s.ledSegments.joinToString { "${it.pattern.label} ${it.stepHz.roundToInt()} Hz ${it.durationSec?.let { d -> "${d.roundToInt()} s" } ?: "open"}" } +
                    ". Changing pattern or rate below replaces it with one open-ended segment.",
                style = MaterialTheme.typography.bodySmall
            )
        }
        ChipRow("LED pattern", LabLedPattern.entries, seg.pattern, enabled, { it.label }) {
            onChange(s.copy(ledSegments = listOf(LabLedSegment(it, seg.stepHz)), presetId = "custom"))
        }
        Text(seg.pattern.description, style = MaterialTheme.typography.bodySmall)
        ChipRow("Step rate", listOf(10.0, 15.0, 20.0, 25.0, 30.0, 40.0, 50.0, 60.0), seg.stepHz, enabled, { "${it.roundToInt()} Hz" }) {
            onChange(s.copy(ledSegments = listOf(LabLedSegment(seg.pattern, it)), presetId = "custom"))
        }
        ChipRow("Active LEDs", listOf(1.0, 0.5, 0.25, 0.1), s.activeFraction, enabled, { "${(it * 100).roundToInt()}%" }) {
            onChange(s.copy(activeFraction = it, presetId = "custom"))
        }
        LabeledSlider("LED level", s.colors.level.toFloat(), 16f..255f, enabled, { "${it.roundToInt()}" }) {
            onChange(s.copy(colors = s.colors.copy(level = it.roundToInt()), presetId = "custom"))
        }
        LabeledSlider("Green gain", s.colors.greenGain.toFloat(), 0.2f..1f, enabled, { "%.2f".format(it) }) {
            onChange(s.copy(colors = s.colors.copy(greenGain = (it * 20).roundToInt() / 20.0), presetId = "custom"))
        }
        SwitchRow("Record video", s.recordVideo, enabled) { onChange(s.copy(recordVideo = it, presetId = "custom")) }
        if (s.recordVideo) {
            ChipRow("Video bitrate", listOf(20, 50, 80), s.videoBitrateMbps, enabled, { "$it Mbps" }) {
                onChange(s.copy(videoBitrateMbps = it, presetId = "custom"))
            }
        }
        LabeledSlider("Blob threshold", s.blobThreshold.toFloat(), 10f..200f, true, { "${it.roundToInt()}" }) {
            onChange(s.copy(blobThreshold = it.roundToInt()))
        }
        SwitchRow("Light tree white while aiming", s.aimLights, true) { onChange(s.copy(aimLights = it)) }
        SwitchRow("Live colour scan (decode RGB code, solve 3D at stop)", s.colorScan, enabled) {
            onChange(s.copy(colorScan = it, presetId = "custom"))
        }
    }
}

@Composable
private fun Recordings(state: LabUiState, vm: LabViewModel) {
    Text("Recordings (${state.recordings.size})", style = MaterialTheme.typography.titleSmall)
    Text(
        "Pull with: adb exec-out run-as com.x3dled.app tar cf - -C files/lab <name> | tar xf -",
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
                    vm.delete(name)
                    pendingDelete = null
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("Cancel") } }
        )
    }
    for (r in state.recordings) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(r.name, style = MaterialTheme.typography.bodySmall)
                Text(
                    "%.0f MB".format(r.sizeBytes / 1048576.0) + (r.durationSec?.let { " · %.0f s".format(it) } ?: ""),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            IconButton(onClick = { pendingDelete = r.name }, enabled = !(state.recording && state.recordingName == r.name)) {
                Icon(Icons.Filled.Delete, contentDescription = "Delete ${r.name}")
            }
        }
    }
}
