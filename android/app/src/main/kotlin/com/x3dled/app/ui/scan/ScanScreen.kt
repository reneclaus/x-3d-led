package com.x3dled.app.ui.scan

import android.Manifest
import android.content.pm.PackageManager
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
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PlayCircleOutline
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.x3dled.app.scan.ScanLiveDiagnostics
import com.x3dled.app.scan.TrackingHealth
import com.x3dled.app.ui.components.LedStripStatusBar
import com.x3dled.app.ui.components.Tree3DPreviewCanvas
import com.x3dled.app.ui.components.TreePreviewColorMode
import com.x3dled.core.model.GrayscaleFrame
import java.util.Locale

@Composable
fun ScanScreen(
    viewModel: ScanViewModel,
    onTreeSaved: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val view = LocalView.current
    val keepScreenOn = uiState.diagnostics.isScanning || uiState.isReconstructing
    DisposableEffect(view, keepScreenOn) {
        view.keepScreenOn = keepScreenOn
        onDispose { view.keepScreenOn = false }
    }

    var showSaveDialog by remember { mutableStateOf(false) }
    var treeNameInput by remember { mutableStateOf("Living Room Tree") }

    val cameraPermLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted) {
                viewModel.startArCoreScan()
            }
        }

    Column(
        modifier =
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = "3D Tree Scan",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold
        )

        uiState.mergeTargetProfile?.let { target ->
            Card(
                colors =
                CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer
                ),
                modifier = Modifier.fillMaxWidth().testTag("scan_merge_banner")
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Rescanning: ${target.name}",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text =
                                    "Only missing LEDs + alignment anchors will flash, shifting " +
                                        "color dynamically as data locks and turning off once " +
                                        "done (${target.cloud.measuredCount}/" +
                                        "${target.cloud.ledCount}).",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            TextButton(onClick = viewModel::clearMergeTarget) {
                                Text("New Scan")
                            }
                        }

                        // Physical tree color legend during rescan
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RescanLegendItem(Color(0xFFFF0000), "Missing")
                            RescanLegendItem(Color(0xFFE600FF), "Move for 3D")
                            RescanLegendItem(Color(0xFF00C853), "Locked")
                            RescanLegendItem(Color(0xFFD0D0D0), "Anchor")
                        }

                        val lp = uiState.diagnostics.liveProgress
                        if (uiState.diagnostics.isScanning && lp.isRescanMode) {
                            val totalMissing = lp.expectedMissingCount.coerceAtLeast(1)
                            val frac = (lp.missingLockedCount.toFloat() / totalMissing)
                                .coerceIn(0f, 1f)
                            LinearProgressIndicator(
                                progress = { frac },
                                modifier = Modifier.fillMaxWidth()
                            )
                            val statusText =
                                if (!lp.liveSyncLocked) {
                                    "Calibrating sync…"
                                } else {
                                    "Missing locked: ${lp.missingLockedCount} / " +
                                        "${lp.expectedMissingCount} " +
                                        "(${lp.missingPartialCount} partial) • " +
                                        "Anchors: ${lp.anchorsLockedCount}/${lp.anchorsTotalCount}"
                                }
                            Text(
                                text = statusText,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                    }
                }
            }
        }

        // Live / Replay Camera Viewport + 360° Coverage Ring
        ScanPreviewCard(
            diagnostics = uiState.diagnostics,
            isMergeTargetSelected = uiState.mergeTargetProfile != null
        )

        // Reconstruction progress card (immediately visible below preview)
        if (uiState.isReconstructing) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = uiState.reconStage?.label ?: "Reconstructing…",
                        style = MaterialTheme.typography.titleMedium
                    )
                    LinearProgressIndicator(
                        progress = { uiState.reconProgress },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "${(uiState.reconProgress * 100).toInt()}%",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Error card
        uiState.errorMessage?.let { msg ->
            Card(
                colors =
                CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = msg,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(16.dp)
                )
            }
        }

        // Scan Controls
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Record Raw Session",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = "Save frames + poses to app storage for offline replay",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = uiState.recordRawSession,
                        onCheckedChange = viewModel::setRecordRawSession,
                        enabled = !uiState.diagnostics.isScanning && !uiState.isReconstructing,
                        modifier = Modifier.testTag("scan_record_switch")
                    )
                }

                ExperimentToggle(
                    title = "Calibrate LED Brightness (experiment)",
                    subtitle = "Before encoding, dim each flash color until LEDs stop saturating",
                    checked = uiState.experiments.brightnessCalibration,
                    onCheckedChange = viewModel::setBrightnessCalibration,
                    enabled = !uiState.diagnostics.isScanning && !uiState.isReconstructing,
                    testTag = "scan_brightness_calibration_switch"
                )
                ExperimentToggle(
                    title = "Short-Exposure Captures (experiment)",
                    subtitle = "Record extra -2/-4 EV frames every second alongside ARCore",
                    checked = uiState.experiments.shortExposureCapture,
                    onCheckedChange = viewModel::setShortExposureCapture,
                    enabled = !uiState.diagnostics.isScanning && !uiState.isReconstructing,
                    testTag = "scan_short_exposure_switch"
                )

                if (!uiState.diagnostics.isScanning && !uiState.isReconstructing) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                val hasCam =
                                    ContextCompat.checkSelfPermission(
                                        context,
                                        Manifest.permission.CAMERA
                                    ) == PackageManager.PERMISSION_GRANTED
                                if (hasCam) {
                                    viewModel.startArCoreScan()
                                } else {
                                    cameraPermLauncher.launch(Manifest.permission.CAMERA)
                                }
                            },
                            modifier =
                            Modifier
                                .weight(1f)
                                .testTag("scan_start_arcore_button")
                        ) {
                            Icon(Icons.Filled.CameraAlt, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("ARCore Scan")
                        }

                        FilledTonalButton(
                            onClick = viewModel::startDemoScan,
                            modifier =
                            Modifier
                                .weight(1f)
                                .testTag("scan_start_demo_button")
                        ) {
                            Icon(Icons.Filled.PlayCircleOutline, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Demo Scan")
                        }
                    }
                } else if (uiState.diagnostics.isScanning) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = viewModel::stopAndReconstruct,
                            modifier =
                            Modifier
                                .weight(1f)
                                .testTag("scan_stop_button")
                        ) {
                            Icon(Icons.Filled.Stop, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Stop & Reconstruct")
                        }
                        OutlinedButton(onClick = viewModel::cancelScan) {
                            Text("Cancel")
                        }
                    }
                }
            }
        }

        // Post-scan preview & save
        uiState.result?.let { recon ->
            val displayCloud = uiState.mergeResult?.mergedCloud ?: recon.cloud
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text =
                        if (uiState.mergeResult != null) {
                            "Rescan Merged"
                        } else {
                            "Reconstruction Complete"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )

                    Tree3DPreviewCanvas(
                        cloud = displayCloud,
                        colorMode = TreePreviewColorMode.CONFIDENCE_STATUS,
                        modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(260.dp)
                    )

                    LedStripStatusBar(cloud = displayCloud)

                    uiState.mergeResult?.let { mr ->
                        Text(
                            text =
                            "Merged +${mr.newlyMeasuredCount} newly measured LEDs " +
                                "(${mr.commonAnchorCount} shared anchors, " +
                                "align RMS ${String.format(
                                    Locale.US,
                                    "%.1f",
                                    mr.alignmentRmsCm
                                )} cm)",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }

                    uiState.mergeError?.let { mErr ->
                        Text(
                            text = "Could not merge with target profile: $mErr",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }

                    Text(
                        text =
                        "Measured: ${displayCloud.measuredCount}/${displayCloud.ledCount} LEDs " +
                            "• Interpolated: ${displayCloud.interpolatedCount} " +
                            "• Unseen: ${displayCloud.unseenCount} " +
                            "• Sync delay: ${
                                String.format(Locale.US, "%.0f", recon.stats.syncDelayMs)
                            } ms",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    val saved = uiState.savedProfile
                    if (saved != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                Icons.Filled.CheckCircle,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = "Saved and activated as \"${saved.name}\"",
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    } else {
                        val target = uiState.mergeTargetProfile
                        if (target != null && uiState.mergeResult != null) {
                            Button(
                                onClick = {
                                    viewModel.applyMergeToExistingProfile()
                                    onTreeSaved()
                                },
                                modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .testTag("scan_update_merged_profile_button")
                            ) {
                                Icon(Icons.Filled.Save, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text("Update \"${target.name}\" Profile")
                            }
                            OutlinedButton(
                                onClick = { showSaveDialog = true },
                                modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .testTag("scan_save_profile_button")
                            ) {
                                Text("Save as New Profile")
                            }
                        } else {
                            Button(
                                onClick = { showSaveDialog = true },
                                modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .testTag("scan_save_profile_button")
                            ) {
                                Icon(Icons.Filled.Save, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text("Save Tree Profile")
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSaveDialog) {
        AlertDialog(
            onDismissRequest = { showSaveDialog = false },
            title = { Text("Save Tree Profile") },
            text = {
                OutlinedTextField(
                    value = treeNameInput,
                    onValueChange = { treeNameInput = it },
                    label = { Text("Profile Name") },
                    singleLine = true,
                    modifier = Modifier.testTag("save_profile_name_input")
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.saveReconstructedProfile(treeNameInput)
                        showSaveDialog = false
                        onTreeSaved()
                    },
                    modifier = Modifier.testTag("confirm_save_profile_button")
                ) {
                    Text("Save & Activate")
                }
            },
            dismissButton = {
                TextButton(onClick = { showSaveDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun ScanPreviewCard(
    diagnostics: ScanLiveDiagnostics,
    isMergeTargetSelected: Boolean = false
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val boxModifier =
                if (diagnostics.isReplayMode) {
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(4f / 3f)
                } else {
                    Modifier
                        .fillMaxWidth()
                        .height(320.dp)
                }
            Box(
                modifier =
                boxModifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF0B1018))
            ) {
                val frame = diagnostics.latestFrame
                val rotateCw90 = !diagnostics.isReplayMode
                val imageBitmap =
                    remember(frame, rotateCw90) {
                        frame?.let { grayscaleToImageBitmap(it, rotateCw90 = rotateCw90) }
                    }

                Canvas(modifier = Modifier.fillMaxSize()) {
                    if (imageBitmap != null && frame != null) {
                        val dispW = imageBitmap.width.toFloat().coerceAtLeast(1f)
                        val dispH = imageBitmap.height.toFloat().coerceAtLeast(1f)
                        val scale = kotlin.math.min(size.width / dispW, size.height / dispH)
                        val drawW = (dispW * scale).toInt().coerceAtLeast(1)
                        val drawH = (dispH * scale).toInt().coerceAtLeast(1)
                        val offX = ((size.width - drawW) * 0.5f).toInt()
                        val offY = ((size.height - drawH) * 0.5f).toInt()

                        drawImage(
                            image = imageBitmap,
                            dstOffset = IntOffset(offX, offY),
                            dstSize = IntSize(drawW, drawH)
                        )
                        val sx = drawW / dispW
                        val sy = drawH / dispH
                        val fh = frame.height.toFloat()
                        for (blob in diagnostics.latestBlobs) {
                            val bu =
                                if (rotateCw90) {
                                    (fh - 1f - blob.v.toFloat())
                                } else {
                                    blob.u.toFloat()
                                }
                            val bv = if (rotateCw90) blob.u.toFloat() else blob.v.toFloat()
                            drawCircle(
                                color = Color(0xFF4ADE80),
                                radius = 6f,
                                center = Offset(offX + bu * sx, offY + bv * sy),
                                style = Stroke(width = 2f)
                            )
                        }
                    }

                    // 360° angular coverage ring overlay (top-right corner HUD)
                    val ringDiameter = size.minDimension * 0.24f
                    val ringTopLeft = Offset(size.width - ringDiameter - 16f, 16f)
                    val bins = diagnostics.coverageBins
                    val stepDeg = 360f / bins.size.coerceAtLeast(1)
                    for (i in bins.indices) {
                        drawArc(
                            color =
                            if (bins[i]) {
                                Color(0xFF4ADE80)
                            } else {
                                Color.White.copy(alpha = 0.24f)
                            },
                            startAngle = -90f + i * stepDeg,
                            sweepAngle = stepDeg * 0.78f,
                            useCenter = false,
                            topLeft = ringTopLeft,
                            size = Size(ringDiameter, ringDiameter),
                            style = Stroke(width = 6f)
                        )
                    }
                }

                if (imageBitmap == null) {
                    Text(
                        text =
                        if (diagnostics.isScanning) {
                            "Waiting for camera frames…"
                        } else {
                            "Start an ARCore or Demo scan to map your tree"
                        },
                        color = Color.White.copy(alpha = 0.75f),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.align(Alignment.Center)
                    )
                }

                if (diagnostics.isScanning && !diagnostics.isReplayMode) {
                    val lp = diagnostics.liveProgress
                    val accel = if (lp.usingGpuAcceleration) "GPU" else "CPU"
                    val pillText =
                        when {
                            lp.isRescanMode && !lp.liveSyncLocked -> "Calibrating sync… • $accel"
                            lp.isRescanMode ->
                                "Sync ✓ • ${lp.missingLockedCount}/${lp.expectedMissingCount} " +
                                    "missing • ${lp.activeGroupCount}g • $accel"
                            lp.decodedCycles > 0 ->
                                "Locked: ${lp.totalLockedLeds} • " +
                                    "Partial: ${lp.missingPartialCount} • " +
                                    "${lp.activeGroupCount}g • $accel"
                            else -> "$accel live ready"
                        }
                    Text(
                        text = pillText,
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall,
                        modifier =
                        Modifier
                            .align(Alignment.TopStart)
                            .padding(8.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color.Black.copy(alpha = 0.65f))
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }

                // HUD metrics bar at bottom
                Row(
                    modifier =
                    Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.55f))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    val healthColor =
                        if (diagnostics.trackingHealth == TrackingHealth.TRACKING) {
                            Color(0xFF4ADE80)
                        } else {
                            Color(0xFFFBBF24)
                        }
                    Text(
                        text = diagnostics.statusMessage,
                        color = healthColor,
                        style = MaterialTheme.typography.labelMedium
                    )
                    Text(
                        text =
                        "${diagnostics.frameCount}f • ${
                            String.format(Locale.US, "%.0f", diagnostics.fps)
                        } fps • ${diagnostics.blobCount} blobs",
                        color = Color.White,
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
            val lp = diagnostics.liveProgress
            if (!lp.isRescanMode && !isMergeTargetSelected) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RescanLegendItem(Color(0xFFFF0000), "Unseen")
                    RescanLegendItem(Color(0xFFE600FF), "Move for 3D")
                    RescanLegendItem(Color(0xFF00C853), "Locked")
                    RescanLegendItem(Color(0xFF475569), "Done (off)")
                }
                if (diagnostics.isScanning &&
                    !diagnostics.isReplayMode &&
                    lp.expectedMissingCount > 0
                ) {
                    val frac =
                        (lp.totalLockedLeds.toFloat() / lp.expectedMissingCount.coerceAtLeast(1))
                            .coerceIn(0f, 1f)
                    LinearProgressIndicator(
                        progress = { frac },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text =
                        if (!lp.liveSyncLocked) {
                            "Calibrating sync…"
                        } else {
                            "Locked: ${lp.totalLockedLeds}/${lp.expectedMissingCount} " +
                                "(${lp.missingPartialCount} partial) • ${lp.activeGroupCount}g"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Text(
                text = "Stand ~1.5-2 m back and walk slowly around accessible sides (partial " +
                    "wall scans work fine) until most LEDs are locked or done, usually " +
                    "60-90 s, then tap Stop & Reconstruct.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun grayscaleToImageBitmap(
    frame: GrayscaleFrame,
    rotateCw90: Boolean = false
): ImageBitmap {
    val srcW = frame.width
    val srcH = frame.height
    val dstW = if (rotateCw90) srcH else srcW
    val dstH = if (rotateCw90) srcW else srcH
    val argb = IntArray(dstW * dstH)
    if (!rotateCw90) {
        for (i in argb.indices) {
            val y = frame.luma[i].toInt() and 0xFF
            argb[i] = (0xFF shl 24) or (y shl 16) or (y shl 8) or y
        }
    } else {
        for (sy in 0 until srcH) {
            val rowOff = sy * srcW
            val dx = srcH - 1 - sy
            for (sx in 0 until srcW) {
                val y = frame.luma[rowOff + sx].toInt() and 0xFF
                argb[sx * dstW + dx] = (0xFF shl 24) or (y shl 16) or (y shl 8) or y
            }
        }
    }
    return android.graphics.Bitmap.createBitmap(
        argb,
        dstW,
        dstH,
        android.graphics.Bitmap.Config.ARGB_8888
    ).asImageBitmap()
}

@Composable
private fun ExperimentToggle(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean,
    testTag: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.titleSmall)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            modifier = Modifier.testTag(testTag)
        )
    }
}

@Composable
private fun RescanLegendItem(color: Color, label: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Box(
            modifier =
            Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color)
        )
        Text(text = label, style = MaterialTheme.typography.labelSmall)
    }
}
