package com.muxlane.android.ui.terminal

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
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
import androidx.compose.material.icons.outlined.ContentPaste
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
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
import com.muxlane.android.LightTerminalPalette
import com.muxlane.android.MonoFamily
import com.muxlane.android.MuxMotion
import com.muxlane.android.MuxTheme
import com.muxlane.android.MuxlaneViewModel
import com.muxlane.android.R
import com.muxlane.android.Square
import com.muxlane.android.TabularNumberFeature
import com.muxlane.android.TerminalInputView
import com.muxlane.android.TerminalPalette
import com.muxlane.android.ToastLevel
import com.muxlane.android.UiState
import com.muxlane.android.ui.components.StatusNoticeBanner
import kotlinx.coroutines.delay
import muxlane.term.DEFAULT_BG
import muxlane.term.DEFAULT_FG
import muxlane.term.VirtualTerminal
import kotlin.math.floor
import kotlin.math.roundToInt

internal enum class ModifierKeyState {
    OFF,
    ONE_SHOT,
    LOCKED,
}

internal fun cycleModifierState(current: ModifierKeyState): ModifierKeyState = when (current) {
    ModifierKeyState.OFF -> ModifierKeyState.ONE_SHOT
    ModifierKeyState.ONE_SHOT -> ModifierKeyState.LOCKED
    ModifierKeyState.LOCKED -> ModifierKeyState.OFF
}

internal fun consumeOneShotModifier(current: ModifierKeyState): ModifierKeyState =
    if (current == ModifierKeyState.ONE_SHOT) ModifierKeyState.OFF else current

@Composable
internal fun TerminalPane(
    model: MuxlaneViewModel,
    agentId: String,
    state: UiState,
    modifier: Modifier = Modifier,
) {
    val palette = MuxTheme.terminal
    val context = LocalContext.current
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

    var ctrlState by remember(agentId) { mutableStateOf(ModifierKeyState.OFF) }
    var altState by remember(agentId) { mutableStateOf(ModifierKeyState.OFF) }
    var showMoreKeys by remember(agentId) { mutableStateOf(false) }
    var dockVisible by remember(agentId) { mutableStateOf(true) }
    var showHud by remember(agentId) { mutableStateOf(false) }
    var hudText by remember(agentId) { mutableStateOf("") }

    LaunchedEffect(showHud, hudText) {
        if (showHud) {
            delay(1_200)
            showHud = false
        }
    }

    fun focusSystemKeyboard() {
        keyboardView?.showKeyboard()
    }

    fun pasteFromClipboard() {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        if (clip.isEmpty()) {
            model.showToast("剪贴板为空", ToastLevel.INFO)
            return
        }
        val normalized = clip.replace("\r\n", "\n").replace('\n', '\r')
        model.sendInput(normalized)
        model.showToast("已粘贴 ${clip.length} 字符", ToastLevel.SUCCESS)
    }

    Column(modifier.fillMaxSize().background(palette.surface).imePadding()) {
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
                palette = palette,
                revision = revision,
                textScale = state.terminalTextScale,
                onPinchScale = { zoom ->
                    val next = (state.terminalTextScale * zoom).coerceIn(0.7f, 1.65f)
                    model.setTerminalTextScale(next)
                    hudText = "${model.terminal.cols}×${model.terminal.rows} · ${(next * 100).roundToInt()}%"
                    showHud = true
                },
                onGridChanged = { cols, rows ->
                    hudText = "${cols}×${rows} · ${(state.terminalTextScale * 100).roundToInt()}%"
                },
                modifier = Modifier.fillMaxSize(),
            )
            // Native focusable IME endpoint without mirroring the remote command line.
            androidx.compose.runtime.key(agentId) {
                AndroidView(
                    factory = { ctx -> TerminalInputView(ctx).also { keyboardView = it } },
                    update = { view ->
                        if (view.isEnabled != state.connected) {
                            view.isEnabled = state.connected
                            view.resetInput()
                        }
                        view.onFocused = model::claimTerminalSize
                        view.onText = { text ->
                            val modified = applyTerminalModifiers(
                                text,
                                ctrl = ctrlState != ModifierKeyState.OFF,
                                alt = altState != ModifierKeyState.OFF,
                            )
                            model.sendInput(modified)
                            ctrlState = consumeOneShotModifier(ctrlState)
                            altState = consumeOneShotModifier(altState)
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

            androidx.compose.animation.AnimatedVisibility(
                visible = showHud && hudText.isNotEmpty(),
                enter = fadeIn(tween(MuxMotion.fastMs)),
                exit = fadeOut(tween(MuxMotion.fastMs)),
                modifier = Modifier.align(Alignment.TopEnd).padding(10.dp),
            ) {
                Box(
                    Modifier
                        .background(palette.dockBg.copy(alpha = 0.92f), Square)
                        .border(BorderStroke(1.dp, palette.border), Square)
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                ) {
                    Text(
                        hudText,
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = TabularNumberFeature),
                        color = palette.foreground,
                        fontFamily = MonoFamily,
                    )
                }
            }

            if (!state.connected) {
                StatusNoticeBanner(
                    text = stringResource(R.string.terminal_disconnected),
                    bg = palette.dangerBg,
                    border = palette.dangerBorder,
                    fg = palette.dangerFg,
                    actionLabel = stringResource(R.string.retry),
                    onAction = model::reconnect,
                    modifier = Modifier.align(Alignment.TopCenter).padding(10.dp),
                )
            }
        }

        if (dockVisible) {
            TerminalCommandDock(
                palette = palette,
                enabled = state.connected,
                ctrlState = ctrlState,
                altState = altState,
                showMoreKeys = showMoreKeys,
                onCycleCtrl = { ctrlState = cycleModifierState(ctrlState) },
                onCycleAlt = { altState = cycleModifierState(altState) },
                onToggleMoreKeys = { showMoreKeys = !showMoreKeys },
                onSendRaw = { sequence -> keyboardView?.sendTerminalKey(sequence) },
                onPaste = ::pasteFromClipboard,
                onShowKeyboard = ::focusSystemKeyboard,
                onHideDock = {
                    dockVisible = false
                    keyboardView?.hideKeyboard()
                },
            )
        } else {
            Surface(color = palette.dockBg, contentColor = palette.foreground) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .border(BorderStroke(1.dp, palette.divider), Square)
                        .clickable {
                            dockVisible = true
                            focusSystemKeyboard()
                        }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        "点击终端直接输入 · 点此展开快捷键盘",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.foreground,
                    )
                    Icon(
                        Icons.Outlined.Keyboard,
                        stringResource(R.string.terminal_show_keyboard),
                        tint = palette.accent,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun StableTerminalViewport(
    model: MuxlaneViewModel,
    palette: TerminalPalette,
    revision: Long,
    textScale: Float,
    onPinchScale: (Float) -> Unit,
    onGridChanged: (Int, Int) -> Unit,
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
            palette = palette,
            revision = revision,
            fontPx = fontPx,
            scrollRows = scrollRows,
            startRow = 0,
            suppressResize = imeVisible,
            onScroll = model::scrollTerminal,
            onPinchScale = onPinchScale,
            onResize = { cols, rows ->
                model.resize(cols, rows)
                onGridChanged(cols, rows)
            },
            modifier = canvasModifier,
        )
        if (scrollRows > 0) {
            TextButton(
                onClick = { scrollRows = 0 },
                shape = Square,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .background(palette.dockBg, Square)
                    .border(BorderStroke(1.dp, palette.border), Square)
                    .heightIn(min = 38.dp),
            ) {
                Text(
                    stringResource(R.string.terminal_history, scrollRows),
                    color = palette.foreground,
                    fontSize = 12.sp,
                    fontFamily = MonoFamily,
                )
            }
        }
    }
}

private fun mapTerminalArgb(argb: Int, palette: TerminalPalette, isForeground: Boolean): Color {
    if (!palette.isDark) return Color(argb)
    if (argb == DEFAULT_BG) return palette.surface
    if (argb == DEFAULT_FG) return palette.foreground
    val lightAnsi = LightTerminalPalette.ansi16
    for (i in lightAnsi.indices) {
        if (lightAnsi[i] == argb) return Color(palette.ansi16[i])
    }
    // Preserve custom 24-bit/256-color cells verbatim; guard pure-black fg on dark bg
    if (isForeground && argb == 0xFF000000.toInt()) return palette.foreground
    return Color(argb)
}

@Composable
private fun TerminalCanvas(
    terminal: VirtualTerminal,
    palette: TerminalPalette,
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
    val reducedMotion = MuxTheme.reducedMotion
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
    val cellW = remember(paint, fontPx) { paint.measureText("M").coerceAtLeast(fontPx * 0.55f) }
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
    val cursorBlinkVisible = if (reducedMotion) {
        1f
    } else {
        val infiniteTransition = rememberInfiniteTransition(label = "cursor_blink")
        infiniteTransition.animateFloat(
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
        ).value
    }

    Canvas(
        modifier
            .background(palette.surface)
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
                val rawFg = if (cell.inverse) cell.bg else cell.fg
                val rawBg = if (cell.inverse) cell.fg else cell.bg
                val fg = mapTerminalArgb(rawFg, palette, isForeground = true)
                val bg = mapTerminalArgb(rawBg, palette, isForeground = false)
                if (bg != palette.surface) {
                    drawRect(bg, Offset(column * cellW, drawRow * cellH), Size(cellW + 0.5f, cellH + 0.5f))
                }
                if (!cell.isContinuation && cell.ch.isNotEmpty() && cell.ch != " ") {
                    drawIntoCanvas { canvas ->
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
        }
        if (scrollRows == 0 && terminal.cursorVisible && cursorBlinkVisible > 0.5f) {
            val cursor = terminal.cursor
            val cursorRow = cursor.row - startRow
            if (cursorRow in 0 until drawnRows) {
                val line = screen[cursorRow + startRow]
                val cursorCol = cursor.col.coerceIn(0, (terminal.cols - 1).coerceAtLeast(0))
                val cursorSpan = if (cursorCol + 1 < line.size && line[cursorCol + 1].isContinuation) 2 else 1
                drawRect(
                    palette.accent.copy(alpha = 0.28f),
                    Offset(cursorCol * cellW, cursorRow * cellH),
                    Size(cellW * cursorSpan, cellH),
                )
                drawRect(
                    palette.accent,
                    Offset(cursorCol * cellW, cursorRow * cellH),
                    Size(2.5f * density.density, cellH),
                )
            }
        }
    }
}

@Composable
private fun TerminalCommandDock(
    palette: TerminalPalette,
    enabled: Boolean,
    ctrlState: ModifierKeyState,
    altState: ModifierKeyState,
    showMoreKeys: Boolean,
    onCycleCtrl: () -> Unit,
    onCycleAlt: () -> Unit,
    onToggleMoreKeys: () -> Unit,
    onSendRaw: (String) -> Unit,
    onPaste: () -> Unit,
    onShowKeyboard: () -> Unit,
    onHideDock: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current

    Surface(color = palette.dockBg, contentColor = palette.foreground) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
            HorizontalDivider(color = palette.divider)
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
                        "_" to "_",
                        "$" to "$",
                    )
                    extras.forEach { (label, seq) ->
                        CompactKeycap(
                            palette = palette,
                            label = label,
                            enabled = enabled,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onSendRaw(seq)
                            },
                        )
                    }
                }
                HorizontalDivider(color = palette.divider)
            }

            Row(
                Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                TacticalKeycap(palette, "^C", 1.05f, enabled = enabled, isDanger = true) {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onSendRaw("\u0003")
                }
                TacticalKeycap(palette, "Esc", 1f, enabled = enabled) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSendRaw("\u001b")
                }
                TacticalKeycap(palette, "Tab", 1f, enabled = enabled) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSendRaw("\t")
                }
                TacticalKeycap(
                    palette = palette,
                    label = if (ctrlState == ModifierKeyState.LOCKED) "Ctrl*" else "Ctrl",
                    weight = 1.1f,
                    active = ctrlState != ModifierKeyState.OFF,
                    locked = ctrlState == ModifierKeyState.LOCKED,
                    enabled = enabled,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onCycleCtrl()
                    },
                )
                TacticalKeycap(
                    palette = palette,
                    label = if (altState == ModifierKeyState.LOCKED) "Alt*" else "Alt",
                    weight = 1f,
                    active = altState != ModifierKeyState.OFF,
                    locked = altState == ModifierKeyState.LOCKED,
                    enabled = enabled,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onCycleAlt()
                    },
                )
                TacticalIconKey(palette, Icons.AutoMirrored.Outlined.KeyboardArrowLeft, "左", 0.95f, enabled) {
                    onSendRaw("\u001b[D")
                }
                TacticalIconKey(palette, Icons.Outlined.KeyboardArrowDown, "下", 0.95f, enabled) {
                    onSendRaw("\u001b[B")
                }
                TacticalIconKey(palette, Icons.Outlined.KeyboardArrowUp, "上", 0.95f, enabled) {
                    onSendRaw("\u001b[A")
                }
                TacticalIconKey(palette, Icons.AutoMirrored.Outlined.KeyboardArrowRight, "右", 0.95f, enabled) {
                    onSendRaw("\u001b[C")
                }
                Box(
                    Modifier
                        .weight(0.95f)
                        .height(40.dp)
                        .background(if (showMoreKeys) palette.accent else palette.keycap, Square)
                        .border(BorderStroke(1.dp, if (showMoreKeys) palette.accent else palette.border), Square)
                        .clickable(onClick = onToggleMoreKeys),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Outlined.MoreHoriz,
                        stringResource(R.string.terminal_more_keys),
                        tint = if (showMoreKeys) palette.onAccent else palette.foreground,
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
                CompactKeycap(palette, "键盘", enabled, onShowKeyboard)
                Surface(
                    modifier = Modifier.height(38.dp).clickable(enabled = enabled) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onPaste()
                    },
                    shape = Square,
                    color = palette.keycap,
                    border = BorderStroke(1.dp, palette.border),
                ) {
                    Row(
                        Modifier.padding(horizontal = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            Icons.Outlined.ContentPaste,
                            contentDescription = stringResource(R.string.terminal_paste),
                            tint = if (enabled) palette.foreground else palette.muted,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            stringResource(R.string.terminal_paste),
                            color = if (enabled) palette.foreground else palette.muted,
                            fontFamily = MonoFamily,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
                Text(
                    when {
                        ctrlState == ModifierKeyState.LOCKED || altState == ModifierKeyState.LOCKED -> "修饰键已锁定 · 再点解除"
                        ctrlState == ModifierKeyState.ONE_SHOT || altState == ModifierKeyState.ONE_SHOT -> "修饰键生效中（再点锁定）"
                        else -> stringResource(R.string.terminal_live_input_hint)
                    },
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(
                    Modifier
                        .size(width = 48.dp, height = 38.dp)
                        .background(palette.accent, Square)
                        .border(BorderStroke(1.dp, palette.accent), Square)
                        .clickable(enabled = enabled) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSendRaw("\r")
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.AutoMirrored.Outlined.KeyboardReturn,
                        "回车",
                        tint = palette.onAccent,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Box(
                    Modifier
                        .size(width = 40.dp, height = 38.dp)
                        .background(palette.keycap, Square)
                        .border(BorderStroke(1.dp, palette.border), Square)
                        .clickable(onClick = onHideDock),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Outlined.KeyboardHide,
                        stringResource(R.string.terminal_hide_keyboard),
                        tint = palette.foreground,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactKeycap(
    palette: TerminalPalette,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.height(38.dp).clickable(enabled = enabled, onClick = onClick),
        shape = Square,
        color = palette.keycap,
        border = BorderStroke(1.dp, palette.border),
    ) {
        Box(Modifier.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
            Text(
                label,
                color = if (enabled) palette.foreground else palette.muted,
                fontFamily = MonoFamily,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

@Composable
private fun RowScope.TacticalKeycap(
    palette: TerminalPalette,
    label: String,
    weight: Float,
    active: Boolean = false,
    locked: Boolean = false,
    enabled: Boolean,
    isDanger: Boolean = false,
    onClick: () -> Unit,
) {
    val bg = when {
        locked -> palette.accent
        active -> palette.accent.copy(alpha = 0.16f)
        isDanger -> palette.dangerBg
        else -> palette.keycap
    }
    val border = when {
        active -> palette.accent
        isDanger -> palette.dangerBorder
        else -> palette.border
    }
    val fg = when {
        locked -> palette.onAccent
        active -> palette.accent
        isDanger -> palette.dangerFg
        !enabled -> palette.muted
        else -> palette.foreground
    }

    Surface(
        modifier = Modifier
            .weight(weight)
            .height(40.dp)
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
    palette: TerminalPalette,
    icon: ImageVector,
    description: String,
    weight: Float,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .weight(weight)
            .height(40.dp)
            .clickable(enabled = enabled, onClick = onClick),
        shape = Square,
        color = palette.keycap,
        border = BorderStroke(1.dp, palette.border),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                icon,
                description,
                tint = if (enabled) palette.foreground else palette.muted,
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
            append(
                when {
                    ch == ' ' -> '\u0000'
                    ch == '?' -> '\u007f'
                    ch.code in 64..127 -> (ch.code and 31).toChar()
                    else -> ch
                },
            )
        }
    }
    return if (alt && controlled.isNotEmpty()) "\u001b$controlled" else controlled
}
