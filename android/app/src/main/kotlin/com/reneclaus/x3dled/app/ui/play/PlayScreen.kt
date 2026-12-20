package com.reneclaus.x3dled.app.ui.play

import android.Manifest
import android.content.pm.PackageManager
import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.reneclaus.x3dled.app.BuildConfig
import com.reneclaus.x3dled.app.ui.components.Tree3DPreviewCanvas
import com.reneclaus.x3dled.app.wled.ConnectionState
import com.reneclaus.x3dled.core.anim.AnimationParams
import com.reneclaus.x3dled.core.anim.LedAnimation
import com.reneclaus.x3dled.core.anim.ParamKind
import com.reneclaus.x3dled.core.anim.ParamSpec
import com.reneclaus.x3dled.core.anim.ProjectionAnimation
import com.reneclaus.x3dled.core.anim.TouchAnimation
import com.reneclaus.x3dled.core.anim.TrackingParams
import com.reneclaus.x3dled.core.model.LedCloud
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The 3D animations page, the app's home: the selected animation's name at the top left (a
 * dropdown of every animation) with [topBarActions] beside it, over a swipeable strip of panels
 * (each a short description over a read-only render of the tree) that slides as one and wraps
 * around; dots under it jump to an animation; swipe up for the selected animation's own
 * parameters. The tree view always animates; the one Play / Stop button sends the animation to
 * the WLED tree.
 */
@Composable
fun PlayScreen(
    viewModel: PlayViewModel,
    modifier: Modifier = Modifier,
    /** Opens the Trees page, where a tree is scanned. */
    /** Buttons at the right of the top bar, after the animation picker (connection, Trees). */
    topBarActions: @Composable () -> Unit = {}
) {
    val uiState by viewModel.screenState.collectAsStateWithLifecycle()
    val playback = uiState.playback
    val animations = uiState.animations
    val n = animations.size
    val selectedIndex =
        animations.indexOfFirst { it.id == playback.selectedAnimationId }.coerceAtLeast(0)
    // The strip wraps around: many copies of the animations, starting in the middle.
    val pagerState = rememberPagerState(initialPage = n * (LOOP_COPIES / 2) + selectedIndex) { n * LOOP_COPIES }
    var showParams by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    // While a dot jump swings in, the neighboring page shows the target animation.
    var jumpSlot by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    fun indexAt(page: Int): Int = jumpSlot?.takeIf { it.first == page }?.second ?: page.mod(n)

    // The 3D view animates only while this page is on screen.
    LifecycleStartEffect(viewModel) {
        viewModel.setPreviewVisible(true)
        onStopOrDispose { viewModel.setPreviewVisible(false) }
    }

    // The animation changes as soon as a swipe passes halfway, not when it finishes settling.
    LaunchedEffect(pagerState.currentPage) {
        if (jumpSlot == null) viewModel.selectAnimation(animations[indexAt(pagerState.currentPage)].id)
    }
    LaunchedEffect(selectedIndex) {
        val current = pagerState.currentPage
        if (jumpSlot == null && indexAt(current) != selectedIndex && !pagerState.isScrollInProgress) {
            pagerState.scrollToPage(current - current.mod(n) + selectedIndex)
        }
    }

    /** Swings straight to animation [target]: one page over, from the side its dot is on. */
    fun jumpTo(target: Int) {
        val current = pagerState.currentPage
        val delta = target - indexAt(current)
        if (delta == 0 || jumpSlot != null) return
        val neighbor = current + if (delta > 0) 1 else -1
        scope.launch {
            jumpSlot = neighbor to target
            viewModel.selectAnimation(animations[target].id)
            try {
                pagerState.animateScrollToPage(neighbor)
                // Same picture on the target's own page, so the swap is invisible.
                pagerState.scrollToPage(current + delta)
            } finally {
                jumpSlot = null
            }
        }
    }

    // Stills of the animations beside the live one, with their own settings.
    val stills = remember(uiState.activeProfile.cloud) { HashMap<Pair<String, AnimationParams>, ByteArray>() }

    Box(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp).padding(top = 4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                AnimationPicker(
                    animations = animations,
                    selected = indexAt(pagerState.currentPage),
                    onSelect = ::jumpTo,
                    modifier = Modifier.weight(1f)
                )
                topBarActions()
            }

            Box(
                modifier =
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .pointerInput(Unit) {
                        var total = 0f
                        detectVerticalDragGestures(
                            onDragStart = { total = 0f },
                            onDragCancel = { total = 0f },
                            onDragEnd = { total = 0f },
                            onVerticalDrag = { _, dy ->
                                total += dy
                                // Open as soon as the finger has traveled far enough up.
                                if (total < -SWIPE_UP_PX) {
                                    total = 0f
                                    showParams = true
                                }
                            }
                        )
                    }
            ) {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize().testTag("anim_pager")
                ) { page ->
                    val animation = animations[indexAt(page)]
                    val cloud = uiState.activeProfile.cloud
                    val live = animation.id == playback.selectedAnimationId
                    val still =
                        if (live || showsButton(animation, playback.isPlaying)) {
                            null
                        } else {
                            val params = playback.paramsFor(animation.id)
                            stills.getOrPut(animation.id to params) { viewModel.previewStill(animation, cloud, params) }
                        }
                    AnimationPanel(
                        animation = animation,
                        viewModel = viewModel,
                        cloud = cloud,
                        live = live,
                        still = still,
                        isPlaying = playback.isPlaying
                    )
                }
                // Animations that follow the phone say so, and whether the tracker has the tree.
                androidx.compose.animation.AnimatedVisibility(
                    visible = followsPhone(animations[indexAt(pagerState.currentPage)]),
                    enter = fadeIn(),
                    exit = fadeOut(),
                    // The badge carries its glow's margin: its pill sits 72 dp up.
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 72.dp - GLOW_MARGIN)
                ) {
                    TreeLocatorBadge(
                        state =
                        when {
                            uiState.connectionState !is ConnectionState.Connected -> LocatorState.WAITING
                            !playback.isPlaying -> LocatorState.READY
                            playback.aimStatus?.located == true -> LocatorState.LOCATED
                            else -> LocatorState.SEARCHING
                        },
                        // Debug builds: long-press the light to record what the tracker sees.
                        recording = playback.flashlightRecording,
                        captured = playback.aimStatus?.recording == true,
                        onRecordToggle =
                        if (BuildConfig.DEBUG) {
                            { viewModel.setFlashlightRecording(!playback.flashlightRecording) }
                        } else {
                            null
                        }
                    )
                }
                PageDots(
                    animations = animations,
                    selected = indexAt(pagerState.currentPage),
                    onSelect = ::jumpTo,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 34.dp)
                )
                SwipeUpHint(
                    onClick = { showParams = true },
                    modifier = Modifier.align(Alignment.BottomCenter)
                )
            }

            PlayStopButton(
                isPlaying = playback.isPlaying,
                linkNote = if (playback.isPlaying) playback.linkNote else null,
                enabled = uiState.canPlay,
                onClick = viewModel::togglePlayStop
            )
            Spacer(Modifier.height(2.dp))
        }

        val paramScroll = rememberScrollState()
        ParametersOverlay(
            visible = showParams,
            scrollState = paramScroll,
            onDismiss = { showParams = false },
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            ParametersPanel(viewModel, uiState, paramScroll)
        }
    }
}

/**
 * One page of the strip: the animation's description over the tree. The selected animation's page
 * ([live]) shows the live frames; the others show a [still] so they look right while sliding in.
 * While the tree plays, an animation played with a button ([TouchAnimation]) shows the button
 * instead of the tree, so pressing it never competes with the page's swipes; stopped, it shows
 * the preview like the rest.
 */
@Composable
private fun AnimationPanel(
    animation: LedAnimation,
    viewModel: PlayViewModel,
    cloud: LedCloud,
    live: Boolean,
    still: ByteArray?,
    isPlaying: Boolean
) {
    Box(modifier = Modifier.fillMaxSize()) {
        if (animation is TouchAnimation && showsButton(animation, isPlaying)) {
            // The live page's label follows the game (the render loop reads it every frame).
            val label =
                if (live) {
                    val state by viewModel.screenState.collectAsStateWithLifecycle()
                    state.playback.buttonLabel ?: animation.buttonLabel
                } else {
                    animation.buttonLabel
                }
            PressButton(
                label = label,
                // A page sliding in shows the button without taking touches.
                interactive = live,
                onPress = viewModel::setTouch,
                // Clear of the description above and the locator light and dots below.
                modifier = Modifier.fillMaxSize().padding(top = 110.dp, bottom = 104.dp)
            )
        } else if (live) {
            val rgb by viewModel.liveRgb.collectAsStateWithLifecycle()
            TreeView(cloud, rgb)
        } else {
            TreeView(cloud, still)
        }
        AnimationCaption(animation) {
            if (live && animation.id == ProjectionAnimation.id) ProjectionControls(viewModel)
            if (live && followsPhone(animation)) TrackerControls(viewModel)
        }
    }
}

/** Whether [animation]'s page shows its button rather than the tree: one played with a button, while the tree plays. */
private fun showsButton(animation: LedAnimation, isPlaying: Boolean): Boolean = isPlaying && animation is TouchAnimation

/** Every animation that uses the phone tracker: they need the camera. */
private fun followsPhone(animation: LedAnimation): Boolean = animation.usesPhonePose

/**
 * The big round button of an animation played with one ([TouchAnimation]): [onPress] gets true
 * the moment a finger goes down on it (with a tick of the vibrator) and false when it lifts. It
 * keeps the whole touch, so a finger that slides while holding neither swipes the page nor lets
 * go. Not [interactive]: it looks the same but takes no touches.
 */
@Composable
private fun PressButton(label: String, interactive: Boolean, onPress: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    var pressed by remember { mutableStateOf(false) }
    val currentOnPress by rememberUpdatedState(onPress)
    val view = LocalView.current
    val scale by animateFloatAsState(if (pressed) 0.95f else 1f, tween(if (pressed) 40 else 140), label = "press")
    val accent = MaterialTheme.colorScheme.primary
    val input =
        if (interactive) {
            Modifier.pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    pressed = true
                    currentOnPress(true)
                    view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    try {
                        do {
                            val event = awaitPointerEvent()
                            // Keep the drag from the pager and the swipe up.
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        } while (event.changes.any { it.id == down.id && it.pressed })
                    } finally {
                        pressed = false
                        currentOnPress(false)
                    }
                }
            }
        } else {
            Modifier
        }
    BoxWithConstraints(modifier = modifier, contentAlignment = Alignment.Center) {
        val diameter = minOf(maxWidth * 0.72f, maxHeight, 280.dp)
        Box(
            contentAlignment = Alignment.Center,
            modifier =
            Modifier
                .size(diameter)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }
                .then(input)
                .drawBehind {
                    val r = size.minDimension / 2
                    val body = r * 0.82f
                    // A halo, brighter while held.
                    drawCircle(
                        Brush.radialGradient(
                            0.7f to accent.copy(alpha = if (pressed) 0.5f else 0.18f),
                            1f to Color.Transparent,
                            center = center,
                            radius = r
                        ),
                        radius = r
                    )
                    drawCircle(
                        Brush.radialGradient(
                            0f to accent.copy(alpha = if (pressed) 0.75f else 0.28f),
                            1f to accent.copy(alpha = if (pressed) 0.5f else 0.12f),
                            center = center,
                            radius = body
                        ),
                        radius = body
                    )
                    drawCircle(accent.copy(alpha = 0.9f), radius = body, style = Stroke(3.dp.toPx()))
                }
                .semantics {
                    role = Role.Button
                    contentDescription = label
                    if (!interactive) disabled()
                }
                .testTag("press_button")
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                color = Color.White.copy(alpha = 0.95f),
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun TreeView(cloud: LedCloud, rgb: ByteArray?) {
    Tree3DPreviewCanvas(
        cloud = cloud,
        liveRgbBytes = rgb,
        interactive = false,
        diorama = true,
        modifier = Modifier.fillMaxSize().testTag("tree_canvas")
    )
}

/** The parameters panel: slides up over the page, closes by tapping outside or swiping down. */
@Composable
private fun ParametersOverlay(
    visible: Boolean,
    scrollState: ScrollState,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    BackHandler(enabled = visible, onBack = onDismiss)
    Box(modifier = modifier.fillMaxSize()) {
        AnimatedVisibility(visible = visible, enter = fadeIn(), exit = fadeOut()) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.45f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismiss
                    )
            )
        }
        AnimatedVisibility(
            visible = visible,
            enter = slideInVertically(tween(180)) { it },
            exit = slideOutVertically(tween(160)) { it },
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Surface(
                shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                tonalElevation = 6.dp,
                modifier =
                Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.7f)
                    .pullDownToDismiss(scrollState, onDismiss)
                    .testTag("params_sheet")
            ) {
                Column {
                    Box(
                        modifier =
                        Modifier
                            .fillMaxWidth()
                            .pointerInput(Unit) {
                                var total = 0f
                                detectVerticalDragGestures(
                                    onDragStart = { total = 0f },
                                    onVerticalDrag = { _, dy ->
                                        total += dy
                                        if (total > SWIPE_UP_PX) {
                                            total = 0f
                                            onDismiss()
                                        }
                                    }
                                )
                            }
                            .clickable(onClick = onDismiss)
                            .padding(vertical = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            Modifier
                                .size(width = 40.dp, height = 4.dp)
                                .background(
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                                    CircleShape
                                )
                        )
                    }
                    content()
                }
            }
        }
    }
}

private const val SWIPE_UP_PX = 80f

/** Copies of the animation list in the wrap-around strip; far more than anyone will swipe. */
private const val LOOP_COPIES = 2000

/**
 * Closes the panel when a mostly-vertical drag moves down by [SWIPE_UP_PX] anywhere on it, as long
 * as the panel's content was scrolled to the top when the touch began. It only watches (it never
 * consumes), so sliders and scrolling work as usual.
 */
private fun Modifier.pullDownToDismiss(scrollState: ScrollState, onDismiss: () -> Unit): Modifier =
    pointerInput(scrollState) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val atTop = scrollState.value == 0
            var dx = 0f
            var dy = 0f
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull() ?: break
                dx += change.positionChange().x
                dy += change.positionChange().y
                if (atTop && dy > SWIPE_UP_PX && dy > 2f * kotlin.math.abs(dx)) {
                    onDismiss()
                    break
                }
            } while (event.changes.any { it.pressed })
        }
    }

/**
 * The selected animation's name at the top left; tapping it opens a list of every animation by
 * name, and picking one swings the strip to it.
 */
@Composable
private fun AnimationPicker(
    animations: List<LedAnimation>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    var open by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier =
            Modifier
                .clip(RoundedCornerShape(10.dp))
                .clickable { open = true }
                .padding(start = 4.dp, end = 2.dp, top = 6.dp, bottom = 6.dp)
                .semantics { contentDescription = "Choose animation" }
                .testTag("anim_picker")
        ) {
            Text(
                text = animations[selected].displayName,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            Icon(
                Icons.Filled.ArrowDropDown,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            modifier = Modifier.heightIn(max = 480.dp).testTag("anim_menu")
        ) {
            animations.forEachIndexed { i, animation ->
                val current = i == selected
                DropdownMenuItem(
                    text = {
                        Text(
                            animation.displayName,
                            fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (current) MaterialTheme.colorScheme.primary else Color.Unspecified
                        )
                    },
                    onClick = {
                        open = false
                        onSelect(i)
                    },
                    modifier = Modifier.testTag("anim_option_$i")
                )
            }
        }
    }
}

@Composable
private fun AnimationCaption(animation: LedAnimation, extras: @Composable () -> Unit = {}) {
    Column(
        modifier = Modifier.fillMaxSize().padding(top = 4.dp, start = 16.dp, end = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = animation.description,
            style = MaterialTheme.typography.bodyMedium,
            color = Color.White.copy(alpha = 0.7f),
            textAlign = TextAlign.Center
        )
        if (followsPhone(animation)) CameraAccessNote()
        extras()
    }
}

/**
 * The projection's Lock button: while the phone tracker has the phone (held up from where you will
 * watch), it fixes the picture for that spot; pressed again, the picture follows the phone.
 */
@Composable
private fun ProjectionControls(viewModel: PlayViewModel) {
    val state by viewModel.screenState.collectAsStateWithLifecycle()
    Button(
        onClick = viewModel::toggleViewLock,
        modifier = Modifier.testTag("lock_button")
    ) {
        Text(if (state.playback.viewLocked) "Unlock view" else "Lock view")
    }
    val note = state.playback.lockMessage
    if (note != null) {
        Text(
            text = note,
            style = MaterialTheme.typography.bodySmall,
            color = Color.White.copy(alpha = 0.8f),
            textAlign = TextAlign.Center
        )
    }
}

/**
 * The phone tracker finds the phone by itself while the
 * animation plays: the camera watches the lit tree. This shows what the tracker is doing; debug
 * builds also show its time per frame and scorer (recording is a long press on the tree locator
 * light).
 */
@Composable
private fun TrackerControls(viewModel: PlayViewModel) {
    val state by viewModel.screenState.collectAsStateWithLifecycle()
    val pb = state.playback
    val status = pb.aimStatus
    val text = if (pb.isPlaying) status?.message else null
    if (text != null) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = Color.White.copy(alpha = 0.8f),
            textAlign = TextAlign.Center,
            modifier = Modifier.testTag("flashlight_status")
        )
    }
    if (BuildConfig.DEBUG && status != null && status.cameraOn) {
        Text(
            text = "%.0f ms · %s".format(status.lastMs, status.scorer),
            style = MaterialTheme.typography.labelSmall,
            color = Color.White.copy(alpha = 0.5f)
        )
    }
}

/** The phone tracker finds the tree with the camera; offer the permission if it is missing. */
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

/** One dot per animation; tapping one swings straight to it. */
@Composable
private fun PageDots(
    animations: List<LedAnimation>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(modifier = modifier) {
        animations.forEachIndexed { i, animation ->
            val active = i == selected
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                Modifier
                    .size(width = 22.dp, height = 28.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { onSelect(i) }
                    )
                    .semantics { contentDescription = "Show ${animation.displayName}" }
                    .testTag("page_dot_$i")
            ) {
                Box(
                    Modifier
                        .size(if (active) 11.dp else 8.dp)
                        .background(
                            Color.White.copy(alpha = if (active) 0.95f else 0.4f),
                            CircleShape
                        )
                )
            }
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
private fun PlayStopButton(
    isPlaying: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    /** What the Wi-Fi to the tree is doing to the stream, under the label; null for nothing. */
    linkNote: String? = null
) {
    Button(
        onClick = onClick,
        enabled = enabled,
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
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = if (isPlaying) "Stop" else "Play",
                style = MaterialTheme.typography.titleLarge
            )
            if (linkNote != null) {
                Text(
                    text = linkNote,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("link_note")
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ParametersPanel(
    viewModel: PlayViewModel,
    uiState: PlayUiState,
    scrollState: ScrollState
) {
    val playback = uiState.playback
    val animation = uiState.animations.first { it.id == playback.selectedAnimationId }
    Column(
        modifier =
        Modifier
            .fillMaxWidth()
            .verticalScroll(scrollState)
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
        val params = playback.params
        val cloud = uiState.activeProfile.cloud
        val treeHeight = remember(cloud) { TrackingParams.treeHeight(cloud) }
        var section: String? = null
        animation.parameters.forEach { spec ->
            if (spec.section != null && spec.section != section) {
                SectionHeader(spec.section!!, first = section == null)
            }
            section = spec.section
            if (!spec.shown(params)) return@forEach
            when (spec.kind) {
                ParamKind.SLIDER -> {
                    val value = params.get(spec.key)
                    ParameterRow(spec, spec.formatValue(value, treeHeight)) {
                        Slider(
                            value = value.coerceIn(spec.min, spec.max),
                            onValueChange = { viewModel.setParam(spec, it) },
                            valueRange = spec.min..spec.max,
                            modifier = Modifier.testTag("param_${spec.key}")
                        )
                    }
                }
                ParamKind.TOGGLE -> {
                    val on = params.get(spec.key) >= 0.5f
                    ParameterRow(spec, null) {
                        Switch(
                            checked = on,
                            onCheckedChange = { viewModel.setParam(spec, if (it) 1f else 0f) },
                            modifier = Modifier.testTag("param_${spec.key}")
                        )
                    }
                }
                ParamKind.COLOR -> {
                    val hue = params.get(spec.hueKey)
                    val sat = params.get(spec.saturationKey)
                    ParameterRow(spec, null, trailing = { ColorSwatch(Color.hsv(hue.coerceIn(0f, 360f), sat.coerceIn(0f, 1f), 1f)) }) {
                        ColorPicker(
                            hue = hue,
                            saturation = sat,
                            onHue = { viewModel.setColorPart(spec.hueKey, it) },
                            onSaturation = { viewModel.setColorPart(spec.saturationKey, it) },
                            tag = "param_${spec.key}"
                        )
                    }
                }
                ParamKind.GIF -> ParameterRow(spec, null) { GifPicker(viewModel) }
                ParamKind.PALETTE ->
                    ParameterRow(spec, null) {
                        val chosen = params.palette(spec.key)
                        // The main palette keeps its old tags; any other is tagged by its key.
                        val tagPrefix = if (spec.key == "palette") "palette_chip" else "${spec.key}_chip"
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            uiState.palettes.forEach { palette ->
                                FilterChip(
                                    selected = chosen == palette.id,
                                    onClick = { viewModel.selectPalette(spec.key, palette.id) },
                                    label = { Text(palette.displayName) },
                                    modifier = Modifier.testTag("${tagPrefix}_${palette.id}")
                                )
                            }
                        }
                    }
            }
        }
    }
}

/** A group of parameters: its name, under a line (except the first). */
@Composable
private fun SectionHeader(title: String, first: Boolean) {
    Column(modifier = Modifier.padding(top = if (first) 0.dp else 6.dp)) {
        if (!first) HorizontalDivider(modifier = Modifier.padding(bottom = 10.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary
        )
    }
}

/** A small circle of [color]. */
@Composable
private fun ColorSwatch(color: Color) {
    Box(
        Modifier
            .size(22.dp)
            .background(color, CircleShape)
            .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape)
    )
}

/**
 * A color as a hue and a saturation, each on its own slider whose track shows the colors it
 * runs through: the hue's at full saturation, the saturation's from white to the chosen hue.
 */
@Composable
private fun ColorPicker(
    hue: Float,
    saturation: Float,
    onHue: (Float) -> Unit,
    onSaturation: (Float) -> Unit,
    tag: String
) {
    val h = hue.coerceIn(0f, 360f)
    val sat = saturation.coerceIn(0f, 1f)
    Column {
        GradientSlider(
            label = "Hue",
            value = h,
            range = 0f..360f,
            brush = Brush.horizontalGradient((0..6).map { Color.hsv(it * 60f % 360f, 1f, 1f) }),
            thumb = Color.hsv(h, 1f, 1f),
            onChange = onHue,
            tag = "${tag}_hue"
        )
        GradientSlider(
            label = "Saturation",
            value = sat,
            range = 0f..1f,
            brush = Brush.horizontalGradient(listOf(Color.White, Color.hsv(h, 1f, 1f))),
            thumb = Color.hsv(h, sat, 1f),
            onChange = onSaturation,
            tag = "${tag}_saturation"
        )
    }
}

@Composable
private fun GradientSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    brush: Brush,
    thumb: Color,
    onChange: (Float) -> Unit,
    tag: String
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(72.dp)
        )
        Box(contentAlignment = Alignment.Center, modifier = Modifier.weight(1f)) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp)
                    .height(10.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(brush)
            )
            Slider(
                value = value,
                onValueChange = onChange,
                valueRange = range,
                colors =
                SliderDefaults.colors(
                    thumbColor = thumb,
                    activeTrackColor = Color.Transparent,
                    inactiveTrackColor = Color.Transparent
                ),
                modifier = Modifier.testTag(tag)
            )
        }
    }
}

/**
 * The projection's picture: the built-in GIF, then the recently picked ones (newest first), then
 * + to pick another from the phone. Tapping one shows it.
 */
@Composable
private fun GifPicker(viewModel: PlayViewModel) {
    val recent by viewModel.recentGifs.collectAsStateWithLifecycle()
    val selected by viewModel.selectedGif.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var note by remember { mutableStateOf<String?>(null) }
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) {
                scope.launch {
                    val bytes =
                        withContext(Dispatchers.IO) {
                            runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
                        }
                    val ok = bytes != null && viewModel.addGif(bytes)
                    note = if (ok) null else "That file isn't a GIF this app can read."
                }
            }
        }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()).padding(top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            GifTile(viewModel, null, selected == null, "Dancing Santa") { viewModel.selectGif(null) }
            recent.forEachIndexed { i, id ->
                GifTile(viewModel, id, selected == id, "Recent GIF ${i + 1}") { viewModel.selectGif(id) }
            }
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                Modifier
                    .size(GIF_TILE)
                    .clip(RoundedCornerShape(10.dp))
                    .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(10.dp))
                    .clickable { picker.launch("image/gif") }
                    .testTag("gif_add")
            ) {
                Icon(Icons.Filled.Add, contentDescription = "Add a GIF")
            }
        }
        note?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }
}

/** One GIF's first frame, outlined when it is the one shown. */
@Composable
private fun GifTile(
    viewModel: PlayViewModel,
    id: String?,
    selected: Boolean,
    label: String,
    onClick: () -> Unit
) {
    var thumb by remember(id) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(id) {
        thumb =
            withContext(Dispatchers.IO) {
                viewModel.gifThumbnail(id)?.let { f ->
                    android.graphics.Bitmap
                        .createBitmap(f.argb.first(), f.width, f.height, android.graphics.Bitmap.Config.ARGB_8888)
                        .asImageBitmap()
                }
            }
    }
    val shape = RoundedCornerShape(10.dp)
    Box(
        contentAlignment = Alignment.Center,
        modifier =
        Modifier
            .size(GIF_TILE)
            .clip(shape)
            .background(Color(0xFF0D121C))
            .border(
                if (selected) 3.dp else 1.dp,
                if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                shape
            )
            .clickable(onClick = onClick)
            .semantics {
                contentDescription = label
                this.selected = selected
            }
            .testTag(if (id == null) "gif_tile_builtin" else "gif_tile_$id")
    ) {
        thumb?.let {
            Image(
                bitmap = it,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                filterQuality = FilterQuality.Low,
                modifier = Modifier.fillMaxSize().padding(4.dp)
            )
        }
    }
}

private val GIF_TILE = 64.dp

/** A parameter: its label (and value, or [trailing]), a one-line explanation, then the control. */
@Composable
private fun ParameterRow(
    spec: ParamSpec,
    valueText: String?,
    trailing: (@Composable () -> Unit)? = null,
    control: @Composable () -> Unit
) {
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
            trailing?.invoke()
        }
        Text(
            text = spec.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        control()
    }
}
