package com.x3dled.app.ui.components

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Park
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag

/** Green while a WLED controller (or Demo Mode) is connected. */
val ConnectedGreen = Color(0xFF4CD964)

/** Gray while nothing is connected. */
val DisconnectedGray = Color(0xFF8A8F98)

/** The connection button in the top-right corner: green when connected, gray when not. */
@Composable
fun ConnectButton(connected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    IconButton(onClick = onClick, modifier = modifier.testTag("connect_button")) {
        Icon(
            Icons.Filled.Wifi,
            contentDescription = if (connected) "Connected. Connection settings" else "Not connected. Connect",
            tint = if (connected) ConnectedGreen else DisconnectedGray
        )
    }
}

/** Opens the Trees page. */
@Composable
fun TreesButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    IconButton(onClick = onClick, modifier = modifier.testTag("trees_button")) {
        Icon(Icons.Filled.Park, contentDescription = "Trees", tint = MaterialTheme.colorScheme.onSurface)
    }
}
