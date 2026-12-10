package com.x3dled.app.ui.play

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.x3dled.app.ui.components.Tree3DPreviewCanvas
import com.x3dled.app.ui.components.TreePreviewColorMode
import com.x3dled.app.wled.ConnectionState
import com.x3dled.core.anim.FlashlightAnimation
import com.x3dled.core.anim.LedAnimation
import com.x3dled.core.anim.ParamKind
import com.x3dled.core.anim.ParamSpec
import java.util.Locale

/**
 * The 3D animations page: a big, read-only render of the tree; a swipeable strip that cycles the
 * animations; swipe up for the selected animation's parameters; one Play / Stop button.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayScreen(viewModel: PlayViewModel, modifier: Modifier = Modifier) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val playback = uiState.playback
    val animations = uiState.animations
    val selectedIndex =
        animations.indexOfFirst { it.id == playback.selectedAnimationId }.coerceAtLeast(0)
    val pagerState = rememberPagerState(initialPage = selectedIndex) { animations.size }
    var showParams by remember { mutableStateOf(false) }

    // Swiping settles on a page -> that animation plays; selecting elsewhere moves the pager.
    LaunchedEffect(pagerState.settledPage) {
        viewModel.selectAnimation(animations[pagerState.settledPage].id)
    }
    LaunchedEffect(selectedIndex) {
        if (pagerState.settledPage != selectedIndex && !pagerState.isScrollInProgress) {
            pagerState.scrollToPage(selectedIndex)
        }
    }

    Column(
        modifier = modifier.fillMaxSize().padding(horizontal = 12.dp).padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        StatusRow(uiState)

        Box(
            modifier =
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .pointerInput(Unit) {
                    var total = 0f
                    detectVerticalDragGestures(
                        onDragStart = { total = 0f },
                        onDragEnd = { if (total < -SWIPE_UP_PX) showParams = true },
                        onDragCancel = { total = 0f },
                        onVerticalDrag = { _, dy -> total += dy }
                    )
                }
        ) {
            Tree3DPreviewCanvas(
                cloud = uiState.activeProfile.cloud,
                colorMode = TreePreviewColorMode.LIVE_RGB,
                liveRgbBytes = playback.latestRgb,
                showControls = false,
                interactive = false,
                modifier = Modifier.fillMaxSize().testTag("tree_canvas")
            )
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize().testTag("anim_pager")
            ) { page ->
                AnimationTitle(animations[page])
            }
            PageDots(
                pagerState = pagerState,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 40.dp)
            )
            SwipeUpHint(
                onClick = { showParams = true },
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        }

        PlayStopButton(isPlaying = playback.isPlaying, onClick = viewModel::togglePlayStop)
        Spacer(Modifier.height(2.dp))
    }

    if (showParams) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showParams = false },
            sheetState = sheetState,
            modifier = Modifier.testTag("params_sheet")
        ) {
            ParametersPanel(viewModel, uiState)
        }
    }
}

private const val SWIPE_UP_PX = 80f

@Composable
private fun StatusRow(uiState: PlayUiState) {
    val playback = uiState.playback
    val fps = String.format(Locale.US, "%.0f", playback.measuredFps)
    val badge =
        when (val c = uiState.connectionState) {
            is ConnectionState.Connected ->
                if (playback.isPlaying) "Streaming • $fps FPS" else "Ready: ${c.info.name}"
            else -> if (playback.isPlaying) "Local Preview • $fps FPS" else "Local Preview"
        }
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
        Text(
            text = badge,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary
        )
    }
}

@Composable
private fun AnimationTitle(animation: LedAnimation) {
    Column(
        modifier = Modifier.fillMaxSize().padding(top = 14.dp, start = 16.dp, end = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = animation.displayName,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = Color.White,
            textAlign = TextAlign.Center
        )
        Text(
            text = animation.description,
            style = MaterialTheme.typography.bodyMedium,
            color = Color.White.copy(alpha = 0.7f),
            textAlign = TextAlign.Center
        )
        if (animation.id == FlashlightAnimation.id) CameraAccessNote()
    }
}

/** The flashlight finds the tree with the camera; offer the permission if it is missing. */
@Composable
private fun CameraAccessNote() {
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            granted = it
        }
    if (!granted) {
        TextButton(onClick = { launcher.launch(Manifest.permission.CAMERA) }) {
            Text("Allow camera so the tree can be located")
        }
    }
}

@Composable
private fun PageDots(pagerState: PagerState, modifier: Modifier = Modifier) {
    Row(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        repeat(pagerState.pageCount) { i ->
            val active = i == pagerState.currentPage
            Box(
                Modifier
                    .size(if (active) 8.dp else 6.dp)
                    .background(
                        Color.White.copy(alpha = if (active) 0.95f else 0.35f),
                        CircleShape
                    )
            )
        }
    }
}

@Composable
private fun SwipeUpHint(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.clickable(onClick = onClick).padding(horizontal = 24.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            Icons.Filled.KeyboardArrowUp,
            contentDescription = "Show parameters",
            tint = Color.White.copy(alpha = 0.7f)
        )
    }
}

@Composable
private fun PlayStopButton(isPlaying: Boolean, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        colors =
        if (isPlaying) {
            ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
        } else {
            ButtonDefaults.buttonColors()
        },
        modifier = Modifier.fillMaxWidth().height(68.dp).testTag("play_toggle_button")
    ) {
        Icon(
            imageVector = if (isPlaying) Icons.Filled.Stop else Icons.Filled.PlayArrow,
            contentDescription = null,
            modifier = Modifier.size(32.dp)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = if (isPlaying) "Stop" else "Play",
            style = MaterialTheme.typography.titleLarge
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ParametersPanel(viewModel: PlayViewModel, uiState: PlayUiState) {
    val playback = uiState.playback
    val animation = uiState.animations.first { it.id == playback.selectedAnimationId }
    Column(
        modifier =
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(bottom = 16.dp)
            .navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = "${animation.displayName} parameters",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold
        )
        animation.parameters.forEach { spec ->
            when (spec.kind) {
                ParamKind.SLIDER -> {
                    val value = playback.params.get(spec.key)
                    ParameterRow(spec, spec.formatValue(value)) {
                        Slider(
                            value = value.coerceIn(spec.min, spec.max),
                            onValueChange = { viewModel.setParam(spec, it) },
                            valueRange = spec.min..spec.max,
                            modifier = Modifier.testTag("param_${spec.key}")
                        )
                    }
                }
                ParamKind.TOGGLE -> {
                    val on = playback.params.get(spec.key) >= 0.5f
                    ParameterRow(spec, null) {
                        Switch(
                            checked = on,
                            onCheckedChange = { viewModel.setParam(spec, if (it) 1f else 0f) },
                            modifier = Modifier.testTag("param_${spec.key}")
                        )
                    }
                }
                ParamKind.PALETTE ->
                    ParameterRow(spec, null) {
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
        }
    }
}

/** A parameter: its label (and value), a one-line explanation, then the control. */
@Composable
private fun ParameterRow(spec: ParamSpec, valueText: String?, control: @Composable () -> Unit) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = spec.label,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            if (valueText != null) {
                Text(
                    text = valueText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
        Text(
            text = spec.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        control()
    }
}
