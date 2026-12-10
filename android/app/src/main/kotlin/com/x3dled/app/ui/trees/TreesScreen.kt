package com.x3dled.app.ui.trees

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.filled.AddAPhoto
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.x3dled.app.data.TreeProfile
import com.x3dled.app.ui.components.LedStripStatusBar
import com.x3dled.app.ui.components.Tree3DPreviewCanvas
import com.x3dled.app.ui.components.TreePreviewColorMode

@Composable
fun TreesScreen(
    viewModel: TreesViewModel,
    modifier: Modifier = Modifier,
    onRescan: () -> Unit = {}
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    var renamingProfile by remember { mutableStateOf<TreeProfile?>(null) }
    var renameText by remember { mutableStateOf("") }
    var deletingProfile by remember { mutableStateOf<TreeProfile?>(null) }

    DisposableEffect(Unit) {
        onDispose { viewModel.stopShowingStatusOnTree() }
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
            text = "Tree Profiles",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold
        )

        // Interactive 3D & 1D strip inspector for selected tree
        uiState.inspectedProfile?.let { inspected ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Inspecting: ${inspected.name}",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "${inspected.cloud.ledCount} LEDs",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Tree3DPreviewCanvas(
                        cloud = inspected.cloud,
                        colorMode = TreePreviewColorMode.CONFIDENCE_STATUS,
                        modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(230.dp)
                    )

                    Text(
                        text =
                        "Green: Measured (${inspected.cloud.measuredCount}) • " +
                            "Magenta: Interpolated (${inspected.cloud.interpolatedCount}) • " +
                            "Red: Unseen (${inspected.cloud.unseenCount})",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    LedStripStatusBar(cloud = inspected.cloud)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilledTonalButton(
                            onClick = viewModel::toggleShowStatusOnTree,
                            enabled = uiState.isWledConnected,
                            modifier =
                            Modifier
                                .weight(1f)
                                .testTag("trees_show_status_button")
                        ) {
                            Icon(Icons.Filled.Lightbulb, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                when {
                                    uiState.isShowingStatusOnTree -> "Stop Status Preview"
                                    uiState.isWledConnected -> "Show Status on Tree"
                                    else -> "Connect WLED to Show"
                                }
                            )
                        }
                        if (!inspected.isDemo) {
                            OutlinedButton(
                                onClick = {
                                    viewModel.requestRescan(inspected.id)
                                    onRescan()
                                },
                                enabled = uiState.canRescanInspected,
                                modifier = Modifier.testTag("trees_rescan_button")
                            ) {
                                Icon(Icons.Filled.AddAPhoto, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Rescan")
                            }
                        }
                    }
                    if (!inspected.isDemo) {
                        Text(
                            text =
                            if (uiState.canRescanInspected) {
                                "Rescan adds views to this tree: the new scan is solved together " +
                                    "with the earlier " +
                                    when (inspected.scanCount) {
                                        0 -> "scans."
                                        1 -> "one."
                                        else -> "${inspected.scanCount}."
                                    }
                            } else {
                                "Rescan needs a tree saved by the current scan; this one was " +
                                    "saved before scans kept their views."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // Saved profiles list
        uiState.profiles.forEach { profile ->
            val isActive = profile.id == uiState.activeProfile?.id
            Card(
                colors =
                if (isActive) {
                    CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer.copy(
                            alpha = 0.45f
                        )
                    )
                } else {
                    CardDefaults.cardColors()
                },
                modifier =
                Modifier
                    .fillMaxWidth()
                    .testTag("tree_profile_card_${profile.id}")
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = profile.name,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            val measPct =
                                if (profile.cloud.ledCount > 0) {
                                    (profile.cloud.measuredCount * 100) / profile.cloud.ledCount
                                } else {
                                    0
                                }
                            Text(
                                text = "${profile.cloud.ledCount} LEDs • $measPct% measured",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (profile.isDemo) {
                                AssistChip(onClick = {}, label = { Text("Demo") })
                            }
                            if (isActive) {
                                AssistChip(
                                    onClick = {},
                                    label = { Text("Active") },
                                    leadingIcon = {
                                        Icon(
                                            Icons.Filled.CheckCircle,
                                            contentDescription = null
                                        )
                                    }
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (!isActive) {
                            Button(
                                onClick = { viewModel.setActive(profile.id) },
                                modifier = Modifier.testTag("tree_activate_${profile.id}")
                            ) {
                                Text("Set Active")
                            }
                        }
                        OutlinedButton(onClick = { viewModel.inspectProfile(profile.id) }) {
                            Text("Inspect")
                        }
                        Spacer(Modifier.weight(1f))
                        if (!profile.isDemo) {
                            IconButton(
                                onClick = {
                                    renamingProfile = profile
                                    renameText = profile.name
                                }
                            ) {
                                Icon(
                                    Icons.Filled.Edit,
                                    contentDescription = "Rename ${profile.name}"
                                )
                            }
                            IconButton(onClick = { deletingProfile = profile }) {
                                Icon(
                                    Icons.Filled.Delete,
                                    contentDescription = "Delete ${profile.name}"
                                )
                            }
                        }
                        IconButton(onClick = { viewModel.exportProfile(profile.id) }) {
                            Icon(Icons.Filled.Share, contentDescription = "Export ${profile.name}")
                        }
                    }
                }
            }
        }
    }

    renamingProfile?.let { target ->
        AlertDialog(
            onDismissRequest = { renamingProfile = null },
            title = { Text("Rename Tree Profile") },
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
            title = { Text("Delete Tree Profile?") },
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
