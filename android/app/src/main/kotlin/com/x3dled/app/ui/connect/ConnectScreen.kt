package com.x3dled.app.ui.connect

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.x3dled.app.data.DeviceEntry
import com.x3dled.app.ui.components.ConnectedGreen
import com.x3dled.app.wled.ConnectionState

@Composable
fun ConnectScreen(
    viewModel: ConnectViewModel,
    onContinueToTrees: () -> Unit,
    modifier: Modifier = Modifier,
    /** Shown as an X beside the title when the screen sits in a panel that can be closed. */
    onClose: (() -> Unit)? = null
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    // Look for controllers each time the screen opens; stop when it closes.
    DisposableEffect(viewModel) {
        viewModel.startDiscovery()
        onDispose { viewModel.stopDiscovery() }
    }

    Column(
        modifier =
        modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "WLED Controller",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f)
            )
            if (onClose != null) {
                IconButton(onClick = onClose, modifier = Modifier.testTag("connect_close")) {
                    Icon(Icons.Filled.Close, contentDescription = "Close")
                }
            }
        }

        ConnectionStatusCard(
            connectionState = uiState.connectionState,
            statusBanner = uiState.statusBanner,
            onTestFlash = viewModel::testFlash,
            onDisconnect = viewModel::disconnect,
            onContinueToTrees = onContinueToTrees
        )

        DevicesCard(uiState = uiState, viewModel = viewModel)
    }
}

@Composable
private fun DevicesCard(uiState: ConnectUiState, viewModel: ConnectViewModel) {
    var adding by rememberSaveable { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<DeviceEntry?>(null) }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Devices",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = {
                        if (uiState.isScanningNetwork) viewModel.stopDiscovery() else viewModel.startDiscovery()
                    },
                    modifier = Modifier.testTag("discover_button")
                ) {
                    if (uiState.isScanningNetwork) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp).semantics { contentDescription = "Searching. Stop" },
                            strokeWidth = 2.dp
                        )
                    } else {
                        Icon(Icons.Filled.Refresh, contentDescription = "Search for devices")
                    }
                }
            }

            Column(modifier = Modifier.padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (uiState.devices.isEmpty()) {
                    Text(
                        text = if (uiState.isScanningNetwork) "Searching the Wi-Fi network..." else "No controllers found.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                uiState.devices.forEach { entry ->
                    DeviceRow(
                        entry = entry,
                        connectionState = uiState.connectionState,
                        onConnect = { viewModel.connect(entry) },
                        onRename = { renaming = entry },
                        onHide = { viewModel.setHidden(entry, !entry.hidden) },
                        onDelete = { viewModel.delete(entry) }
                    )
                }
            }

            Row(modifier = Modifier.padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { adding = true }) {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Add controller")
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = viewModel::connectDemoMode) { Text("Demo Mode") }
            }
            if (uiState.hiddenCount > 0) {
                TextButton(onClick = viewModel::toggleShowHidden) {
                    Text(if (uiState.showHidden) "Hide hidden" else "Show hidden (${uiState.hiddenCount})")
                }
            }
        }
    }

    if (adding) {
        AddControllerDialog(
            onAdd = { host, http, ddp -> if (viewModel.addManual(host, http, ddp)) adding = false },
            onDismiss = { adding = false }
        )
    }
    renaming?.let { entry ->
        RenameDialog(
            entry = entry,
            onRename = { name ->
                viewModel.rename(entry, name)
                renaming = null
            },
            onDismiss = { renaming = null }
        )
    }
}

@Composable
private fun DeviceRow(
    entry: DeviceEntry,
    connectionState: ConnectionState,
    onConnect: () -> Unit,
    onRename: () -> Unit,
    onHide: () -> Unit,
    onDelete: () -> Unit
) {
    val connected =
        connectionState is ConnectionState.Connected &&
            !connectionState.device.isDemo &&
            connectionState.device.host == entry.host &&
            connectionState.device.httpPort == entry.httpPort
    val connecting = connectionState is ConnectionState.Connecting && connectionState.host == entry.host
    var menuOpen by remember { mutableStateOf(false) }

    Card(
        colors =
        CardDefaults.cardColors(
            containerColor =
            if (connected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant
        ),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onConnect).testTag("device_${entry.id}")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(modifier = Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                when {
                    connecting -> CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    connected -> Icon(Icons.Filled.CheckCircle, contentDescription = "Connected", tint = ConnectedGreen)
                    else ->
                        Icon(
                            Icons.Filled.Wifi,
                            contentDescription = null,
                            tint =
                            if (entry.online) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                            }
                        )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f).alpha(if (entry.hidden) 0.6f else 1f)) {
                Text(text = entry.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                val detail = buildString {
                    append("${entry.host}:${entry.httpPort}")
                    if (entry.hidden) append(" • hidden")
                }
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(Icons.Filled.MoreVert, contentDescription = "More options for ${entry.name}")
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text("Rename") },
                        onClick = {
                            menuOpen = false
                            onRename()
                        }
                    )
                    if (entry.manual) {
                        DropdownMenuItem(
                            text = { Text("Delete") },
                            onClick = {
                                menuOpen = false
                                onDelete()
                            }
                        )
                    } else {
                        DropdownMenuItem(
                            text = { Text(if (entry.hidden) "Unhide" else "Hide") },
                            onClick = {
                                menuOpen = false
                                onHide()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AddControllerDialog(onAdd: (host: String, httpPort: String, ddpPort: String) -> Unit, onDismiss: () -> Unit) {
    var host by rememberSaveable { mutableStateOf("") }
    var httpPort by rememberSaveable { mutableStateOf("80") }
    var ddpPort by rememberSaveable { mutableStateOf("4048") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add controller") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it },
                    label = { Text("WLED Host or IP") },
                    placeholder = { Text("192.168.1.100") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = httpPort,
                        onValueChange = { v -> httpPort = v.filter { it.isDigit() } },
                        label = { Text("HTTP Port") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = ddpPort,
                        onValueChange = { v -> ddpPort = v.filter { it.isDigit() } },
                        label = { Text("DDP Port") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onAdd(host, httpPort, ddpPort) }, enabled = host.isNotBlank()) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun RenameDialog(entry: DeviceEntry, onRename: (String) -> Unit, onDismiss: () -> Unit) {
    var name by rememberSaveable(entry.id) { mutableStateOf(entry.name) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Name") },
                placeholder = { Text(entry.defaultName) },
                supportingText = { Text("Leave empty for \"${entry.defaultName}\"") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = { TextButton(onClick = { onRename(name) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun ConnectionStatusCard(
    connectionState: ConnectionState,
    statusBanner: String?,
    onTestFlash: () -> Unit,
    onDisconnect: () -> Unit,
    onContinueToTrees: () -> Unit
) {
    val containerColor =
        when (connectionState) {
            is ConnectionState.Connected -> MaterialTheme.colorScheme.primaryContainer
            is ConnectionState.Error -> MaterialTheme.colorScheme.errorContainer
            else -> MaterialTheme.colorScheme.surfaceVariant
        }

    Card(
        colors = CardDefaults.cardColors(containerColor = containerColor),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            when (connectionState) {
                is ConnectionState.Disconnected -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Wifi, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Not connected", style = MaterialTheme.typography.titleMedium)
                    }
                }

                is ConnectionState.Connecting -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            "Connecting to ${connectionState.host}...",
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                }

                is ConnectionState.Connected -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.CheckCircle, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Connected: ${connectionState.info.name}",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    val summary =
                        "${connectionState.info.ledCount} LEDs • " +
                            "v${connectionState.info.version} • " +
                            "${connectionState.device.host} " +
                            "(DDP:${connectionState.device.ddpPort})"
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Spacer(Modifier.height(4.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onContinueToTrees) {
                            Text("Go to Trees")
                        }
                        FilledTonalButton(onClick = onTestFlash) {
                            Icon(
                                Icons.Filled.FlashOn,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("Flash")
                        }
                        OutlinedButton(onClick = onDisconnect) {
                            Text("Disconnect")
                        }
                    }
                }

                is ConnectionState.Error -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.ErrorOutline, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "Connection failed (${connectionState.host})",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Text(
                        text = connectionState.message,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }

            if (statusBanner != null) {
                Text(
                    text = statusBanner,
                    style = MaterialTheme.typography.labelMedium
                )
            }
        }
    }
}
