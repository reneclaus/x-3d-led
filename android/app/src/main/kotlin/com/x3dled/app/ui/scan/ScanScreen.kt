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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.x3dled.app.scan.ScanLiveDiagnostics
import com.x3dled.app.scan.TrackingHealth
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

        // Live / Replay Camera Viewport + 360° Coverage Ring
        ScanPreviewCard(diagnostics = uiState.diagnostics)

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

        // Reconstruction progress card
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

        // Post-scan preview & save
        uiState.result?.let { recon ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "Reconstruction Complete",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )

                    Tree3DPreviewCanvas(
                        cloud = recon.cloud,
                        colorMode = TreePreviewColorMode.CONFIDENCE_STATUS,
                        modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(260.dp)
                    )

                    Text(
                        text =
                        "Measured: ${recon.stats.measuredCount}/${recon.cloud.ledCount} LEDs " +
                            "• Interpolated: ${recon.stats.interpolatedCount} " +
                            "• Reproj error: ${
                                String.format(
                                    Locale.US,
                                    "%.2f",
                                    recon.stats.meanReprojectionErrorPx
                                )
                            } px " +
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
private fun ScanPreviewCard(diagnostics: ScanLiveDiagnostics) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier =
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(4f / 3f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF0B1018))
            ) {
                val frame = diagnostics.latestFrame
                val imageBitmap =
                    remember(frame) {
                        frame?.let { grayscaleToImageBitmap(it) }
                    }

                Canvas(modifier = Modifier.fillMaxSize()) {
                    if (imageBitmap != null) {
                        drawImage(
                            image = imageBitmap,
                            dstOffset = IntOffset.Zero,
                            dstSize = IntSize(size.width.toInt(), size.height.toInt())
                        )
                        val fw = frame!!.width.toFloat().coerceAtLeast(1f)
                        val fh = frame.height.toFloat().coerceAtLeast(1f)
                        val sx = size.width / fw
                        val sy = size.height / fh
                        for (blob in diagnostics.latestBlobs) {
                            drawCircle(
                                color = Color(0xFF4ADE80),
                                radius = 6f,
                                center = Offset(blob.u.toFloat() * sx, blob.v.toFloat() * sy),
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
        }
    }
}

private fun grayscaleToImageBitmap(frame: GrayscaleFrame): ImageBitmap {
    val argb = IntArray(frame.width * frame.height)
    for (i in argb.indices) {
        val y = frame.luma[i].toInt() and 0xFF
        argb[i] = (0xFF shl 24) or (y shl 16) or (y shl 8) or y
    }
    return android.graphics.Bitmap.createBitmap(
        argb,
        frame.width,
        frame.height,
        android.graphics.Bitmap.Config.ARGB_8888
    ).asImageBitmap()
}
