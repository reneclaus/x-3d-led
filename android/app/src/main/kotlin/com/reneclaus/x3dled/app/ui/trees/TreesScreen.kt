package com.reneclaus.x3dled.app.ui.trees

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AddAPhoto
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.reneclaus.x3dled.app.data.TreeProfile
import com.reneclaus.x3dled.app.ui.components.LedLegend
import com.reneclaus.x3dled.app.ui.components.LedStatusColors
import com.reneclaus.x3dled.app.ui.components.LedStripStatusBar
import com.reneclaus.x3dled.app.ui.components.LegendItem
import com.reneclaus.x3dled.app.ui.components.TreeMapView
import com.reneclaus.x3dled.app.ui.components.formatScanTime
import kotlinx.coroutines.launch

@Composable
fun TreesScreen(
    viewModel: TreesViewModel,
    modifier: Modifier = Modifier,
    /** Opens the scan page (after [TreesViewModel.prepareScan] chose new tree or rescan). */
    onOpenScan: () -> Unit = {},
    /** The back arrow: returns to Play. */
    onBack: () -> Unit = {},
    /** Buttons at the right of the top bar, after Scan and Import (the connection button). */
    topBarActions: @Composable () -> Unit = {}
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    var renamingProfile by remember { mutableStateOf<TreeProfile?>(null) }
    var renameText by remember { mutableStateOf("") }
    var deletingProfile by remember { mutableStateOf<TreeProfile?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Saveable: the system file picker can outlive this activity.
    var exportingId by rememberSaveable { mutableStateOf<String?>(null) }
    val exportLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/json")
        ) { uri ->
            val id = exportingId
            exportingId = null
            if (uri != null && id != null) {
                val appContext = context.applicationContext
                scope.launch {
                    val saved = viewModel.saveExport(id) {
                        appContext.contentResolver.openOutputStream(uri, "wt")
                    }
                    Toast.makeText(
                        appContext,
                        if (saved) "Scan saved" else "Could not save the scan",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

    val importLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                val appContext = context.applicationContext
                scope.launch {
                    val imported =
                        viewModel.importScan(displayName(appContext, uri)) {
                            appContext.contentResolver.openInputStream(uri)
                        }
                    val message =
                        imported?.let { "Imported \"${it.name}\"" } ?: "Not a saved scan file"
                    Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
                }
            }
        }

    DisposableEffect(Unit) {
        onDispose { viewModel.stopShowingStatusOnTree() }
    }

    fun scan(rescanId: String?) {
        viewModel.prepareScan(rescanId)
        onOpenScan()
    }

    // No page scroll: the tree's card takes the rest of the height, and its 3D view all the spare.
    Column(modifier = modifier.fillMaxSize().padding(top = 4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack, modifier = Modifier.testTag("trees_back")) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to Play")
            }
            Text(
                text = "Saved Scans",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = { scan(null) }, modifier = Modifier.testTag("trees_new_scan")) {
                Icon(Icons.Filled.AddAPhoto, contentDescription = "Scan a new tree")
            }
            IconButton(
                // Some file providers label JSON as plain text or as untyped bytes.
                onClick = { importLauncher.launch(IMPORT_MIME_TYPES) },
                modifier = Modifier.testTag("trees_import")
            ) {
                Icon(Icons.Filled.FileOpen, contentDescription = "Import a saved scan")
            }
            topBarActions()
        }

        Column(
            modifier =
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp, top = 6.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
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
                    onExport = {
                        exportingId = inspected.id
                        exportLauncher.launch(exportFileName(inspected.name))
                    },
                    onDelete = { deletingProfile = inspected },
                    modifier = Modifier.weight(1f)
                )
            }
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
    onDelete: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cloud = profile.cloud
    val missing = cloud.ledCount - cloud.measuredCount
    var menuOpen by remember { mutableStateOf(false) }
    Card(modifier = modifier.fillMaxWidth().testTag("tree_profile_card_${profile.id}")) {
        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp),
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

            LedStripStatusBar(cloud = cloud)
            LedLegend(
                listOf(
                    LegendItem(LedStatusColors.Measured, "Found", cloud.measuredCount),
                    LegendItem(LedStatusColors.Estimated, "Estimated", cloud.interpolatedCount),
                    LegendItem(LedStatusColors.NotFound, "Not found", cloud.unseenCount)
                )
            )

            TreeMapView(
                cloud = cloud,
                modifier = Modifier.fillMaxWidth().weight(1f).testTag("trees_3d")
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
                            else -> "Connect"
                        },
                        maxLines = 1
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
        }
    }
}

@Composable
private fun RescanLabel() {
    Icon(Icons.Filled.AddAPhoto, contentDescription = null)
    Spacer(Modifier.width(6.dp))
    Text("Rescan")
}

/** A file name for the exported scan: the tree's name, with characters file systems dislike replaced. */
internal fun exportFileName(treeName: String): String {
    val base = treeName.trim().replace(Regex("[^A-Za-z0-9 ._-]"), "_").ifBlank { "tree" }
    return "$base.json"
}

private val IMPORT_MIME_TYPES =
    arrayOf("application/json", "text/plain", "application/octet-stream")

/** The picked file's name as its provider shows it, or null. */
private fun displayName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(
        uri,
        arrayOf(OpenableColumns.DISPLAY_NAME),
        null,
        null,
        null
    )?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    }
}.getOrNull()

private fun scansSuffix(scans: Int): String =
    when {
        scans <= 0 -> ""
        scans == 1 -> " · 1 scan"
        else -> " · $scans scans"
    }
