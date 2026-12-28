package dev.sever.client

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

internal const val SIDEBAR_IDLE_MS = 3_000L
// The only clock seam is cancellation-aware: production uses coroutine delay;
// scene tests advance the same three-second wait deterministically.
internal val LocalSidebarIdleWait = staticCompositionLocalOf<suspend (Long) -> Unit> { { delay(it) } }

/** A stable edge rail owns hover and reveal, independent of the animated panel's width. */
@Composable
internal fun AutoHideSidebar(right: Boolean, panelWidth: Dp, panel: @Composable (Boolean) -> Unit) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    var pointerPressed by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    // Clicking a navigation item can leave Compose focus on it after the mouse
    // leaves. Only keyboard interaction should hold an otherwise idle panel open.
    var pointerOwnsFocus by remember { mutableStateOf(false) }
    var opened by remember { mutableStateOf(true) }
    // The button is always interactive, including while the width animates. Its
    // clicks must not be interpreted as hover reveals. Reserve separate hover targets
    // on either side of it and suppress them until the pointer leaves after a close.
    val edgeSource = remember { MutableInteractionSource() }
    val edgeHovered by edgeSource.collectIsHoveredAsState()
    val panelSource = remember { MutableInteractionSource() }
    val panelHovered by panelSource.collectIsHoveredAsState()
    var suppressHoverReveal by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    val keyboardFocus = focused && !pointerOwnsFocus
    val active = hovered || pointerPressed || keyboardFocus
    val revealByHover = (edgeHovered || panelHovered) && !suppressHoverReveal
    val expanded = opened || revealByHover
    val waitForIdle = LocalSidebarIdleWait.current
    LaunchedEffect(hovered, pointerPressed) {
        if (!hovered && !pointerPressed) suppressHoverReveal = false
    }
    LaunchedEffect(revealByHover) {
        if (revealByHover) opened = true
    }
    LaunchedEffect(active, expanded, waitForIdle) {
        if (expanded && !active) {
            waitForIdle(SIDEBAR_IDLE_MS)
            if (focused && pointerOwnsFocus) focusManager.clearFocus()
            opened = false
        }
    }
    val animate = LocalScreenTransitions.current &&
        (rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f) > 0f
    // Keyboard disclosure is immediate so the next Tab never lands on a clipped
    // target. Mouse clicks and movement have a short spatial transition.
    val width by animateDpAsState(
        if (expanded) panelWidth else 0.dp,
        animationSpec = if (!animate || keyboardFocus) snap() else tween(
            if (expanded) 260 else 220, easing = CubicBezierEasing(.16f, 1f, .3f, 1f)),
        label = "desktop-sidebar-width",
    )
    val interactive = expanded && width >= panelWidth
    Row(Modifier.fillMaxHeight().testTag("auto-hide-sidebar")
        .hoverable(source)
        .pointerInput(Unit) {
            try {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.any { it.changedToDownIgnoreConsumed() }) pointerOwnsFocus = true
                        pointerPressed = event.changes.any { it.pressed }
                        if (!pointerPressed && !focused) pointerOwnsFocus = false
                    }
                }
            } finally { pointerPressed = false }
        }
        .onFocusChanged {
            focused = it.hasFocus
            if (!focused) pointerOwnsFocus = false
        }
        .onPreviewKeyEvent { pointerOwnsFocus = false; false }
        .focusGroup()) {
        val rail: @Composable () -> Unit = {
            SidebarToggleRail(right, expanded, edgeSource) {
                if (expanded) {
                    suppressHoverReveal = hovered || pointerPressed
                    opened = false
                } else {
                    suppressHoverReveal = false
                    opened = true
                }
            }
        }
        if (!right) rail()
        // Measure the incumbent panel at its full fixed width, then move it out
        // through a clipped viewport. Text and art do not crunch during motion.
        Layout(
            modifier = Modifier.width(width).fillMaxHeight().clipToBounds().hoverable(panelSource).testTag("sidebar-viewport")
                .then(if (interactive) Modifier else Modifier.clearAndSetSemantics { }),
            content = { if (width > 0.dp) panel(interactive) },
        ) { children, constraints ->
            val full = panelWidth.roundToPx()
            val child = children.firstOrNull()?.measure(constraints.copy(minWidth = full, maxWidth = full))
            val visible = constraints.maxWidth
            layout(visible, constraints.maxHeight) {
                child?.place(if (right) 0 else visible - full, 0)
            }
        }
        if (right) rail()
    }
}

@Composable
private fun SidebarToggleRail(right: Boolean, expanded: Boolean, edgeSource: MutableInteractionSource, toggle: () -> Unit) {
    val look = LocalChrome.current
    Column(Modifier.width(32.dp).fillMaxHeight().testTag("sidebar-edge"), horizontalAlignment = Alignment.CenterHorizontally) {
        // The surrounding, stationary edge reveals on hover. Over the button
        // itself a click always performs the operation it advertised on arrival.
        Spacer(Modifier.weight(1f).fillMaxWidth().hoverable(edgeSource))
        ChromeSurface(Modifier.fillMaxWidth().padding(horizontal = 2.dp).height(52.dp), radius = 11.dp,
            color = look.popup, border = look.line) {
            Box(Modifier.fillMaxSize().testTag("sidebar-reveal")
                .semantics {
                    contentDescription = if (expanded) "Свернуть боковую панель" else "Открыть боковую панель"
                    stateDescription = if (expanded) "Открыта" else "Скрыта"
                }.chromeClick(role = Role.Button, onClick = toggle), contentAlignment = Alignment.Center) {
                Box(Modifier.graphicsLayer { rotationZ = if (right != expanded) 180f else 0f }) {
                    LineIcon(Glyph.Arrow, 16.dp, look.accentInk)
                }
            }
        }
        Spacer(Modifier.weight(1f).fillMaxWidth().hoverable(edgeSource))
    }
}
