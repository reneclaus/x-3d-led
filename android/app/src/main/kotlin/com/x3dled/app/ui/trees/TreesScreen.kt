package com.x3dled.app.ui.trees

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddAPhoto
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.x3dled.app.data.TreeProfile
import com.x3dled.app.ui.components.LedLegend
import com.x3dled.app.ui.components.LedStatusColors
import com.x3dled.app.ui.components.LedStripStatusBar
import com.x3dled.app.ui.components.LegendItem
import com.x3dled.app.ui.components.Tree3DPreviewCanvas
import com.x3dled.app.ui.components.TreePreviewColorMode
import com.x3dled.app.ui.components.formatScanTime

@Composable
fun TreesScreen(
    viewModel: TreesViewModel,
    modifier: Modifier = Modifier,
    /** Opens the scan page (after [TreesViewModel.prepareScan] chose new tree or rescan). */
    onOpenScan: () -> Unit = {}
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    var renamingProfile by remember { mutableStateOf<TreeProfile?>(null) }
    var renameText by remember { mutableStateOf("") }
    var deletingProfile by remember { mutableStateOf<TreeProfile?>(null) }

    DisposableEffect(Unit) {
        onDispose { viewModel.stopShowingStatusOnTree() }
    }

    fun scan(rescanId: String?) {
        viewModel.prepareScan(rescanId)
        onOpenScan()
    }

    Column(
        modifier =
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = "Trees",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold
        )

        val inspected = uiState.inspectedProfile
        if (inspected == null) {
            EmptyTrees(onScan = { scan(null) })
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                uiState.profiles.forEach { profile ->
                    val isActive = profile.id == uiState.activeProfile?.id
                    FilterChip(
                        selected = profile.id == inspected.id,
                        onClick = { viewModel.inspectProfile(profile.id) },
                        label = { Text(profile.name) },
                        leadingIcon =
                        if (isActive) {
                            { Icon(Icons.Filled.CheckCircle, contentDescription = "Active") }
                        } else {
                            null
                        },
                        modifier = Modifier.testTag("tree_chip_${profile.id}")
                    )
                }
                AssistChip(
                    onClick = { scan(null) },
                    label = { Text("New scan") },
                    leadingIcon = { Icon(Icons.Filled.Add, contentDescription = null) },
                    modifier = Modifier.testTag("trees_new_scan")
                )
            }

            TreeDetail(
                profile = inspected,
                isActive = inspected.id == uiState.activeProfile?.id,
                uiState = uiState,
                onToggleStatus = viewModel::toggleShowStatusOnTree,
                onRescan = { scan(inspected.id) },
                onSetActive = { viewModel.setActive(inspected.id) },
                onRename = {
                    renamingProfile = inspected
                    renameText = inspected.name
                },
                onExport = { viewModel.exportProfile(inspected.id) },
                onDelete = { deletingProfile = inspected }
            )
        }
    }

    renamingProfile?.let { target ->
        AlertDialog(
            onDismissRequest = { renamingProfile = null },
            title = { Text("Rename tree") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    label = { Text("Name") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.rename(target.id, renameText)
                        renamingProfile = null
                    }
                ) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { renamingProfile = null }) { Text("Cancel") }
            }
        )
    }

    deletingProfile?.let { target ->
        AlertDialog(
            onDismissRequest = { deletingProfile = null },
            title = { Text("Delete tree?") },
            text = { Text("Delete \"${target.name}\"? This cannot be undone.") },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.delete(target.id)
                        deletingProfile = null
                    }
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingProfile = null }) { Text("Cancel") }
            }
        )
    }

    uiState.exportedJson?.let { jsonText ->
        AlertDialog(
            onDismissRequest = viewModel::dismissExport,
            title = { Text("Exported LedCloud JSON") },
            text = {
                Column(
                    modifier =
                    Modifier
                        .height(240.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    SelectionContainer {
                        Text(
                            text = jsonText.take(2_500),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = viewModel::dismissExport) {
                    Text("Close")
                }
            }
        )
    }
}

@Composable
private fun EmptyTrees(onScan: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().testTag("trees_empty")) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                "No tree scanned yet",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                "Scan your tree to map where each LED is. Play shows a demo tree until then.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Button(onClick = onScan, modifier = Modifier.testTag("trees_scan_first")) {
                Icon(Icons.Filled.AddAPhoto, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("Scan your tree")
            }
        }
    }
}

@Composable
private fun TreeDetail(
    profile: TreeProfile,
    isActive: Boolean,
    uiState: TreesUiState,
    onToggleStatus: () -> Unit,
    onRescan: () -> Unit,
    onSetActive: () -> Unit,
    onRename: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit
) {
    val cloud = profile.cloud
    val missing = cloud.ledCount - cloud.measuredCount
    var menuOpen by remember { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth().testTag("tree_profile_card_${profile.id}")) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = profile.name,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text =
                        (
                            if (profile.scannedAtEpochMs > 0L) {
                                "Scanned ${formatScanTime(profile.scannedAtEpochMs)}"
                            } else {
                                formatScanTime(0L)
                            }
                            ) + scansSuffix(profile.scanCount),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("tree_scanned_at")
                    )
                    if (isActive) {
                        Text(
                            "Active tree",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                Box {
                    IconButton(
                        onClick = { menuOpen = true },
                        modifier = Modifier.testTag("tree_menu")
                    ) {
                        Icon(Icons.Filled.MoreVert, contentDescription = "More for ${profile.name}")
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        if (!isActive) {
                            DropdownMenuItem(
                                text = { Text("Set active") },
                                leadingIcon = { Icon(Icons.Filled.CheckCircle, null) },
                                onClick = {
                                    menuOpen = false
                                    onSetActive()
                                },
                                modifier = Modifier.testTag("tree_activate_${profile.id}")
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Rename") },
                            leadingIcon = { Icon(Icons.Filled.Edit, null) },
                            onClick = {
                                menuOpen = false
                                onRename()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Export") },
                            leadingIcon = { Icon(Icons.Filled.Share, null) },
                            onClick = {
                                menuOpen = false
                                onExport()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Delete") },
                            leadingIcon = { Icon(Icons.Filled.Delete, null) },
                            onClick = {
                                menuOpen = false
                                onDelete()
                            }
                        )
                    }
                }
            }

            MissingHeadline(missing = missing, total = cloud.ledCount)

            Tree3DPreviewCanvas(
                cloud = cloud,
                colorMode = TreePreviewColorMode.CONFIDENCE_STATUS,
                modifier = Modifier.fillMaxWidth().height(260.dp)
            )
            LedStripStatusBar(cloud = cloud)
            LedLegend(
                listOf(
                    LegendItem(LedStatusColors.Measured, "Found", cloud.measuredCount),
                    LegendItem(LedStatusColors.Estimated, "Estimated", cloud.interpolatedCount),
                    LegendItem(LedStatusColors.NotFound, "Not found", cloud.unseenCount)
                )
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = onToggleStatus,
                    enabled = uiState.isWledConnected,
                    modifier = Modifier.weight(1f).testTag("trees_show_status_button")
                ) {
                    Icon(Icons.Filled.Lightbulb, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        when {
                            uiState.isShowingStatusOnTree -> "Stop preview"
                            uiState.isWledConnected -> "Show on tree"
                            else -> "Connect to show"
                        }
                    )
                }
                val rescanButtonModifier = Modifier.weight(1f).testTag("trees_rescan_button")
                if (missing > 0 && uiState.canRescanInspected) {
                    Button(
                        onClick = onRescan,
                        modifier = rescanButtonModifier
                    ) { RescanLabel() }
                } else {
                    OutlinedButton(
                        onClick = onRescan,
                        enabled = uiState.canRescanInspected,
                        modifier = rescanButtonModifier
                    ) { RescanLabel() }
                }
            }
            Text(
                text =
                if (uiState.canRescanInspected) {
                    "Rescan adds views to this tree and solves them together with the earlier " +
                        (if (profile.scanCount == 1) "scan." else "scans.")
                } else {
                    "Rescan needs a tree saved by the current scan; this one was saved before " +
                        "scans kept their views. Use New scan instead."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun RescanLabel() {
    Icon(Icons.Filled.AddAPhoto, contentDescription = null)
    Spacer(Modifier.width(6.dp))
    Text("Rescan")
}

private fun scansSuffix(scans: Int): String =
    when {
        scans <= 0 -> ""
        scans == 1 -> " · 1 scan"
        else -> " · $scans scans"
    }

/** The number that matters: how many LEDs have no measured position. */
@Composable
private fun MissingHeadline(missing: Int, total: Int) {
    val fraction = if (total > 0) missing.toFloat() / total else 0f
    val color =
        when {
            missing == 0 -> LedStatusColors.Measured
            fraction < 0.05f -> Color(0xFFFBBF24)
            else -> LedStatusColors.NotFound
        }
    Row(
        verticalAlignment = Alignment.Bottom,
        modifier = Modifier.semantics(mergeDescendants = true) {}.testTag("trees_missing")
    ) {
        Text(
            text = if (missing == 0) "All" else "$missing",
            style = MaterialTheme.typography.displaySmall,
            fontWeight = FontWeight.Bold,
            color = color
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = if (missing == 0) "$total LEDs found" else "missing of $total LEDs",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(bottom = 4.dp)
        )
    }
}
