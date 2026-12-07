package com.x3dled.app.ui.play

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.x3dled.app.ui.components.Tree3DPreviewCanvas
import com.x3dled.app.ui.components.TreePreviewColorMode
import com.x3dled.app.wled.ConnectionState
import com.x3dled.core.anim.Fireworks3DAnimation
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlayScreen(viewModel: PlayViewModel, modifier: Modifier = Modifier) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val playback = uiState.playback

    Column(
        modifier =
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = "3D Animations",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold
        )

        // Status + interactive 3D preview
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = uiState.activeProfile.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    val connBadge =
                        when (val c = uiState.connectionState) {
                            is ConnectionState.Connected ->
                                if (playback.isPlaying) {
                                    "Streaming • ${String.format(
                                        Locale.US,
                                        "%.0f",
                                        playback.measuredFps
                                    )} FPS"
                                } else {
                                    "Ready: ${c.info.name}"
                                }
                            else ->
                                if (playback.isPlaying) {
                                    "Local Preview • ${String.format(
                                        Locale.US,
                                        "%.0f",
                                        playback.measuredFps
                                    )} FPS"
                                } else {
                                    "Local Preview"
                                }
                        }
                    Text(
                        text = connBadge,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                Tree3DPreviewCanvas(
                    cloud = uiState.activeProfile.cloud,
                    colorMode = TreePreviewColorMode.LIVE_RGB,
                    liveRgbBytes = playback.latestRgb,
                    modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(260.dp)
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = viewModel::togglePlayPause,
                        modifier =
                        Modifier
                            .weight(1f)
                            .testTag("play_toggle_button")
                    ) {
                        Icon(
                            imageVector =
                            if (playback.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = null
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(if (playback.isPlaying) "Pause" else "Play")
                    }
                    OutlinedButton(
                        onClick = viewModel::stop,
                        modifier = Modifier.testTag("play_stop_button")
                    ) {
                        Icon(Icons.Filled.Stop, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("Stop")
                    }
                }
            }
        }

        // Tunable parameters
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Parameters",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                ParameterSlider(
                    label = "Brightness",
                    valueText = "${(playback.params.brightness * 100).toInt()}%",
                    value = playback.params.brightness,
                    valueRange = 0f..1f,
                    onValueChange = viewModel::setBrightness
                )
                ParameterSlider(
                    label = "Speed",
                    valueText = "${String.format(Locale.US, "%.1fx", playback.params.speed)}",
                    value = playback.params.speed,
                    valueRange = 0.2f..3.0f,
                    onValueChange = viewModel::setSpeed
                )
                ParameterSlider(
                    label = "Spatial Scale",
                    valueText = "${String.format(Locale.US, "%.1fx", playback.params.scale)}",
                    value = playback.params.scale,
                    valueRange = 0.3f..3.0f,
                    onValueChange = viewModel::setScale
                )
                ParameterSlider(
                    label = "Density",
                    valueText = "${(playback.params.density * 100).toInt()}%",
                    value = playback.params.density,
                    valueRange = 0.05f..1.0f,
                    onValueChange = viewModel::setDensity
                )
                if (playback.selectedAnimationId == Fireworks3DAnimation.id) {
                    ParameterSlider(
                        label = "Max Firework Size",
                        valueText =
                        String.format(Locale.US, "%.2f", playback.params.fireworkMaxSize),
                        value = playback.params.fireworkMaxSize,
                        valueRange = 0.15f..1.20f,
                        onValueChange = viewModel::setFireworkMaxSize
                    )
                    ParameterSlider(
                        label = "Firework Frequency",
                        valueText =
                        String.format(Locale.US, "%.1f /s", playback.params.fireworkFrequency),
                        value = playback.params.fireworkFrequency,
                        valueRange = 0.3f..5.0f,
                        onValueChange = viewModel::setFireworkFrequency
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Fade Brightness as It Grows",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Switch(
                            checked = playback.params.fireworkFadeWithSize,
                            onCheckedChange = viewModel::setFireworkFadeWithSize,
                            modifier = Modifier.testTag("firework_fade_switch")
                        )
                    }
                }

                Text(
                    text = "Color Palette",
                    style = MaterialTheme.typography.labelLarge
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    uiState.palettes.forEach { palette ->
                        FilterChip(
                            selected = playback.params.paletteId == palette.id,
                            onClick = { viewModel.selectPalette(palette.id) },
                            label = { Text(palette.displayName) },
                            modifier = Modifier.testTag("palette_chip_${palette.id}")
                        )
                    }
                }
            }
        }

        // All 8 spatial 3D effects
        Text(
            text = "Effects",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold
        )
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            uiState.animations.forEach { anim ->
                val selected = anim.id == playback.selectedAnimationId
                Card(
                    onClick = { viewModel.selectAnimation(anim.id) },
                    colors =
                    if (selected) {
                        CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer
                        )
                    } else {
                        CardDefaults.cardColors()
                    },
                    modifier =
                    Modifier
                        .fillMaxWidth()
                        .testTag("anim_card_${anim.id}")
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            text = anim.displayName,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = anim.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ParameterSlider(
    label: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(text = label, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = valueText,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange
        )
    }
}
