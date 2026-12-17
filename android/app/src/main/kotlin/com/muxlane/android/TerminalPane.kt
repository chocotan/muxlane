package com.muxlane.android

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitVerticalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.KeyboardReturn
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.KeyboardHide
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import muxlane.term.VirtualTerminal
import kotlin.math.floor

@Composable
internal fun TerminalPane(
    model: MuxlaneViewModel,
    agentId: String,
    state: UiState,
    modifier: Modifier = Modifier,
) {
    val revision by model.terminalRevision.collectAsState()
    val localView = LocalView.current
    var keyboardView by remember(agentId) { mutableStateOf<TerminalInputView?>(null) }

    DisposableEffect(localView) {
        val listener = android.view.ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (focused) model.claimTerminalSize()
        }
        localView.viewTreeObserver.addOnWindowFocusChangeListener(listener)
        onDispose { localView.viewTreeObserver.removeOnWindowFocusChangeListener(listener) }
    }
    LaunchedEffect(agentId, keyboardView) {
        keyboardView?.requestFocus()
        model.claimTerminalSize()
    }

    var ctrl by remember(agentId) { mutableStateOf(false) }
    var alt by remember(agentId) { mutableStateOf(false) }
    var showMoreKeys by remember(agentId) { mutableStateOf(false) }
    var dockVisible by remember(agentId) { mutableStateOf(true) }

    fun focusSystemKeyboard() {
        keyboardView?.showKeyboard()
    }

    Column(modifier.fillMaxSize().background(TerminalSurface).imePadding()) {
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = ::focusSystemKeyboard,
                ),
        ) {
            StableTerminalViewport(
                model = model,
                revision = revision,
                textScale = state.terminalTextScale,
                onPinchScale = { zoom -> model.setTerminalTextScale(state.terminalTextScale * zoom) },
                modifier = Modifier.fillMaxSize(),
            )
            // A focusable native keyboard endpoint, with no editable command-line mirror.
            androidx.compose.runtime.key(agentId) {
                AndroidView(
                    factory = { context -> TerminalInputView(context).also { keyboardView = it } },
                    update = { view ->
                        if (view.isEnabled != state.connected) {
                            view.isEnabled = state.connected
                            view.resetInput()
                        }
                        view.onFocused = model::claimTerminalSize
                        view.onText = { text ->
                            model.sendInput(applyTerminalModifiers(text, ctrl, alt))
                            ctrl = false
                            alt = false
                        }
                        view.onKey = { sequence -> model.sendInput(sequence) }
                    },
                    onRelease = { view ->
                        view.isEnabled = false
                        view.resetInput()
                        view.onText = {}
                        view.onKey = {}
                    },
                    modifier = Modifier.size(1.dp),
                )
            }
            if (!state.connected) {
                StatusNoticeBanner(
                    text = stringResource(R.string.terminal_disconnected),
                    bg = MuxErrorBg,
                    border = MuxErrorLine,
                    fg = MuxErrorFg,
                    modifier = Modifier.align(Alignment.TopCenter).padding(10.dp),
                )
            }
        }

        if (dockVisible) {
            TerminalCommandDock(
                enabled = state.connected,
                ctrl = ctrl,
                alt = alt,
                showMoreKeys = showMoreKeys,
                onToggleCtrl = { ctrl = !ctrl },
                onToggleAlt = { alt = !alt },
                onToggleMoreKeys = { showMoreKeys = !showMoreKeys },
                onSendRaw = { sequence -> keyboardView?.sendTerminalKey(sequence) },
                onShowKeyboard = ::focusSystemKeyboard,
                onHideDock = {
                    dockVisible = false
                    keyboardView?.hideKeyboard()
                },
            )
        } else {
            Surface(color = TerminalSurface, contentColor = TerminalForeground) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .border(BorderStroke(1.dp, TerminalDivider), Square)
                        .clickable {
                            dockVisible = true
                            focusSystemKeyboard()
                        }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("点击终端直接输入 · 点击展开快捷键", style = MaterialTheme.typography.labelMedium, color = TerminalForeground)
                    Icon(Icons.Outlined.Keyboard, stringResource(R.string.terminal_show_keyboard), tint = TerminalAccent, modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

@Composable
private fun StableTerminalViewport(
    model: MuxlaneViewModel,
    revision: Long,
    textScale: Float,
    onPinchScale: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val imeVisible = WindowInsets.ime.getBottom(density) > 0
    var visibleHeight by remember { mutableIntStateOf(0) }
    var normalHeight by remember { mutableIntStateOf(0) }
    var scrollRows by remember { mutableIntStateOf(0) }
    val fontPx = (14f * textScale.coerceIn(0.7f, 1.65f)) * density.density
    val cellHeight = fontPx * 1.35f
    LaunchedEffect(revision) { scrollRows = scrollRows.coerceAtMost(model.terminal.maxScrollRows) }
    Box(
        modifier.clipToBounds().onSizeChanged { size ->
            visibleHeight = size.height
            if (!imeVisible && size.height > 0) normalHeight = size.height
        },
        contentAlignment = Alignment.TopStart,
    ) {
        val visibleRows = floor(visibleHeight / cellHeight).toInt().coerceAtLeast(1)
        val terminalHeight = maxOf(visibleHeight, normalHeight)
        val offsetRows = if (imeVisible && scrollRows == 0) {
            (model.terminal.cursor.row - visibleRows + 1).coerceAtLeast(0)
        } else {
            0
        }
        val canvasModifier = if (terminalHeight > 0) {
            Modifier
                .fillMaxWidth()
                .wrapContentHeight(align = Alignment.Top, unbounded = true)
                .height(with(density) { terminalHeight.toDp() })
                .graphicsLayer { translationY = -offsetRows * cellHeight }
        } else {
            Modifier.fillMaxSize()
        }
        TerminalCanvas(
            terminal = model.terminal,
            revision = revision,
            fontPx = fontPx,
            scrollRows = scrollRows,
            startRow = 0,
            suppressResize = imeVisible,
            onScroll = model::scrollTerminal,
            onPinchScale = onPinchScale,
            onResize = model::resize,
            modifier = canvasModifier,
        )
        if (scrollRows > 0) {
            TextButton(
                onClick = { scrollRows = 0 },
                shape = Square,
                modifier = Modifier.align(Alignment.TopStart).heightIn(min = 42.dp),
            ) {
                Text(
                    stringResource(R.string.terminal_history, scrollRows),
                    color = TerminalForeground,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

@Composable
private fun TerminalCanvas(
    terminal: VirtualTerminal,
    revision: Long,
    fontPx: Float,
    scrollRows: Int,
    startRow: Int,
    suppressResize: Boolean,
    onScroll: (Int, Int, Int) -> Unit,
    onPinchScale: (Float) -> Unit,
    onResize: (Int, Int) -> Unit,
    modifier: Modifier,
) {
    val density = LocalDensity.current
    val monoTypeface = remember { android.graphics.Typeface.create("monospace", android.graphics.Typeface.NORMAL) }
    val symbolTypeface = remember { android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL) }
    val paint = remember(fontPx, monoTypeface) {
        android.graphics.Paint().apply {
            textSize = fontPx
            typeface = monoTypeface
            isAntiAlias = true
            isSubpixelText = true
        }
    }
    val cellW = remember(paint, fontPx) {
        paint.measureText("M").coerceAtLeast(fontPx * 0.55f)
    }
    val cellH = fontPx * 1.35f
    val textBaseline = remember(paint, cellH) {
        val fm = paint.fontMetrics
        ((cellH - (fm.descent - fm.ascent)) / 2f - fm.ascent).coerceIn(cellH * 0.65f, cellH * 0.90f)
    }
    var canvasWidth by remember { mutableIntStateOf(0) }
    var canvasHeight by remember { mutableIntStateOf(0) }
    val currentOnResize by rememberUpdatedState(onResize)
    LaunchedEffect(canvasWidth, canvasHeight, cellW, cellH, suppressResize) {
        if (!suppressResize && canvasWidth > 0 && canvasHeight > 0) {
            currentOnResize(
                floor(canvasWidth / cellW).toInt().coerceIn(20, 200),
                floor(canvasHeight / cellH).toInt().coerceIn(8, 120),
            )
        }
    }
    val currentOnScroll by rememberUpdatedState(onScroll)
    val currentOnPinchScale by rememberUpdatedState(onPinchScale)
    val infiniteTransition = rememberInfiniteTransition(label = "cursor_blink")
    val cursorBlinkVisible by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = 1000
                1f at 0
                1f at 500
                0f at 501
                0f at 1000
            },
            repeatMode = RepeatMode.Restart,
        ),
        label = "cursor_visible",
    )
    Canvas(
        modifier
            .background(TerminalSurface)
            .pointerInput(Unit) {
                detectTransformGestures { _, _, zoom, _ ->
                    if (kotlin.math.abs(zoom - 1f) > 0.02f) {
                        currentOnPinchScale(zoom)
                    }
                }
            }
            .pointerInput(cellW, cellH) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    // Keep the gesture in its original CLI pane even when the finger crosses a footer.
                    val (col, row) = terminalCellAt(down.position, cellW, cellH, terminal.cols, terminal.rows)
                    var remainder = 0f
                    fun scroll(amount: Float) {
                        remainder += amount
                        val rows = (remainder / cellH).toInt()
                        if (rows != 0) {
                            currentOnScroll(rows, col, row)
                            remainder -= rows * cellH
                        }
                    }
                    val drag = awaitVerticalTouchSlopOrCancellation(down.id) { change, overSlop ->
                        change.consume()
                        scroll(overSlop)
                    }
                    if (drag != null) {
                        verticalDrag(drag.id) { change ->
                            scroll(change.positionChange().y)
                            change.consume()
                        }
                    }
                }
            }
            .onSizeChanged { size ->
                canvasWidth = size.width
                canvasHeight = size.height
            },
    ) {
        revision
        val screen = terminal.viewport(scrollRows)
        val drawnRows = floor(size.height / cellH).toInt().coerceAtMost((screen.size - startRow).coerceAtLeast(0))
        for (drawRow in 0 until drawnRows) {
            val line = screen[drawRow + startRow]
            for (column in 0 until terminal.cols.coerceAtMost(line.size)) {
                val cell = line[column]
                val fg = Color(if (cell.inverse) cell.bg else cell.fg)
                val bg = Color(if (cell.inverse) cell.fg else cell.bg)
                if (bg != TerminalSurface) drawRect(bg, Offset(column * cellW, drawRow * cellH), Size(cellW + 0.5f, cellH + 0.5f))
                if (!cell.isContinuation && cell.ch.isNotEmpty() && cell.ch != " ") drawIntoCanvas { canvas ->
                    paint.color = fg.toArgb()
                    val codePoint = cell.ch.codePointAt(0)
                    paint.typeface = if (codePoint in 0x2600..0x27BF || codePoint >= 0x1F000) {
                        symbolTypeface
                    } else {
                        monoTypeface
                    }
                    paint.isFakeBoldText = cell.bold
                    paint.isUnderlineText = cell.underline
                    canvas.nativeCanvas.drawText(cell.ch, column * cellW, drawRow * cellH + textBaseline, paint)
                }
            }
        }
        if (scrollRows == 0 && terminal.cursorVisible && cursorBlinkVisible > 0.5f) {
            val cursor = terminal.cursor
            val cursorRow = cursor.row - startRow
            if (cursorRow in 0 until drawnRows) {
                val line = screen[cursorRow + startRow]
                val cursorCol = cursor.col.coerceIn(0, (terminal.cols - 1).coerceAtLeast(0))
                val cursorSpan = if (cursorCol + 1 < line.size && line[cursorCol + 1].isContinuation) 2 else 1
                drawRect(
                    TerminalAccent.copy(alpha = 0.28f),
                    Offset(cursorCol * cellW, cursorRow * cellH),
                    Size(cellW * cursorSpan, cellH),
                )
                drawRect(
                    TerminalAccent,
                    Offset(cursorCol * cellW, cursorRow * cellH),
                    Size(2.5f * density.density, cellH),
                )
            }
        }
    }
}

@Composable
private fun TerminalCommandDock(
    enabled: Boolean,
    ctrl: Boolean,
    alt: Boolean,
    showMoreKeys: Boolean,
    onToggleCtrl: () -> Unit,
    onToggleAlt: () -> Unit,
    onToggleMoreKeys: () -> Unit,
    onSendRaw: (String) -> Unit,
    onShowKeyboard: () -> Unit,
    onHideDock: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current

    Surface(color = MuxBg2, contentColor = TerminalForeground) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
        ) {
            HorizontalDivider(color = TerminalDivider)
            if (showMoreKeys) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 6.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val extras = listOf(
                        "BS" to "\u007f",
                        "Home" to "\u001b[H",
                        "End" to "\u001b[F",
                        "PgUp" to "\u001b[5~",
                        "PgDn" to "\u001b[6~",
                        "Del" to "\u001b[3~",
                        "/" to "/",
                        "-" to "-",
                        "|" to "|",
                        "~" to "~",
                        "&" to "&",
                    )
                    extras.forEach { (label, seq) ->
                        CompactKeycap(
                            label = label,
                            enabled = enabled,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onSendRaw(seq)
                            },
                        )
                    }
                }
                HorizontalDivider(color = TerminalDivider)
            }

            Row(
                Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                TacticalKeycap("^C", 1.1f, enabled = enabled, isDanger = true) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSendRaw("\u0003")
                }
                TacticalKeycap("Esc", 1f, enabled = enabled) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSendRaw("\u001b")
                }
                TacticalKeycap("Tab", 1f, enabled = enabled) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSendRaw("\t")
                }
                TacticalKeycap("Ctrl", 1.05f, active = ctrl, enabled = enabled, onClick = onToggleCtrl)
                TacticalKeycap("Alt", 0.95f, active = alt, enabled = enabled, onClick = onToggleAlt)
                TacticalIconKey(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, "左", 1f, enabled) {
                    onSendRaw("\u001b[D")
                }
                TacticalIconKey(Icons.Outlined.KeyboardArrowDown, "下", 1f, enabled) {
                    onSendRaw("\u001b[B")
                }
                TacticalIconKey(Icons.Outlined.KeyboardArrowUp, "上", 1f, enabled) {
                    onSendRaw("\u001b[A")
                }
                TacticalIconKey(Icons.AutoMirrored.Outlined.KeyboardArrowRight, "右", 1f, enabled) {
                    onSendRaw("\u001b[C")
                }
                Box(
                    Modifier
                        .weight(0.95f)
                        .height(38.dp)
                        .background(if (showMoreKeys) TerminalAccent else TerminalKeycap, Square)
                        .border(BorderStroke(1.dp, if (showMoreKeys) TerminalAccent else TerminalBorder), Square)
                        .clickable(onClick = onToggleMoreKeys),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Outlined.MoreHoriz,
                        stringResource(R.string.terminal_more_keys),
                        tint = if (showMoreKeys) MuxOnAccent else TerminalForeground,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 6.dp, end = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                CompactKeycap("键盘", enabled, onShowKeyboard)
                Text(
                    stringResource(R.string.terminal_live_input_hint),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelMedium,
                    color = TerminalMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(
                    Modifier
                        .size(width = 44.dp, height = 38.dp)
                        .background(TerminalAccent, Square)
                        .border(BorderStroke(1.dp, TerminalAccent), Square)
                        .clickable(enabled = enabled) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSendRaw("\r")
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.AutoMirrored.Outlined.KeyboardReturn, "回车", tint = MuxOnAccent, modifier = Modifier.size(18.dp))
                }
                Box(
                    Modifier
                        .size(width = 38.dp, height = 38.dp)
                        .background(TerminalKeycap, Square)
                        .border(BorderStroke(1.dp, TerminalBorder), Square)
                        .clickable {
                            onHideDock()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Outlined.KeyboardHide, stringResource(R.string.terminal_hide_keyboard), tint = TerminalForeground, modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

@Composable
private fun CompactKeycap(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.height(34.dp).clickable(enabled = enabled, onClick = onClick),
        shape = Square,
        color = TerminalKeycap,
        border = BorderStroke(1.dp, TerminalBorder),
    ) {
        Box(Modifier.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
            Text(
                label,
                color = if (enabled) TerminalForeground else TerminalMuted,
                fontFamily = MonoFamily,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

@Composable
private fun RowScope.TacticalKeycap(
    label: String,
    weight: Float,
    active: Boolean = false,
    enabled: Boolean,
    isDanger: Boolean = false,
    onClick: () -> Unit,
) {
    val bg = when {
        active -> TerminalAccent
        isDanger -> MuxErrorBg
        else -> TerminalKeycap
    }
    val border = when {
        active -> TerminalAccent
        isDanger -> MuxErrorLine
        else -> TerminalBorder
    }
    val fg = when {
        active -> MuxOnAccent
        isDanger -> MuxErrorFg
        !enabled -> TerminalMuted
        else -> TerminalForeground
    }

    Surface(
        modifier = Modifier
            .weight(weight)
            .height(38.dp)
            .clickable(enabled = enabled, onClick = onClick),
        shape = Square,
        color = bg,
        border = BorderStroke(1.dp, border),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                label,
                color = fg,
                fontFamily = MonoFamily,
                fontWeight = if (active || isDanger) FontWeight.Bold else FontWeight.Medium,
                fontSize = if (label.length > 3) 10.sp else 11.sp,
                letterSpacing = 0.02.em,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun RowScope.TacticalIconKey(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    weight: Float,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .weight(weight)
            .height(38.dp)
            .clickable(enabled = enabled, onClick = onClick),
        shape = Square,
        color = TerminalKeycap,
        border = BorderStroke(1.dp, TerminalBorder),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                icon,
                description,
                tint = if (enabled) TerminalForeground else TerminalMuted,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

internal fun terminalCellAt(position: Offset, cellWidth: Float, cellHeight: Float, cols: Int, rows: Int): Pair<Int, Int> =
    floor(position.x / cellWidth).toInt().coerceIn(0, (cols - 1).coerceAtLeast(0)) to
        floor(position.y / cellHeight).toInt().coerceIn(0, (rows - 1).coerceAtLeast(0))

internal fun applyTerminalModifiers(value: String, ctrl: Boolean, alt: Boolean): String {
    val controlled = if (!ctrl) value else buildString {
        value.forEach { ch ->
            append(when {
                ch == ' ' -> '\u0000'
                ch == '?' -> '\u007f'
                ch.code in 64..127 -> (ch.code and 31).toChar()
                else -> ch
            })
        }
    }
    return if (alt && controlled.isNotEmpty()) "\u001b$controlled" else controlled
}
