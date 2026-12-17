package com.muxlane.android.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.muxlane.android.MonoFamily
import com.muxlane.android.MuxMotion
import com.muxlane.android.MuxSpacing
import com.muxlane.android.MuxTheme
import com.muxlane.android.R
import com.muxlane.android.Square
import com.muxlane.android.TabularNumberFeature
import com.muxlane.android.ToastLevel
import com.muxlane.android.ToastMessage
import com.muxlane.android.statusColor
import com.muxlane.android.statusLabelRes
import kotlinx.coroutines.delay
import muxlane.protocol.AgentStatus

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MuxSheetFrame(
    onDismiss: () -> Unit,
    title: String,
    subtitle: String? = null,
    trailing: @Composable (RowScope.() -> Unit)? = null,
    footer: @Composable (ColumnScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MuxTheme.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = Square,
        dragHandle = null,
        containerColor = colors.bg1,
        contentColor = colors.fg0,
        scrimColor = colors.scrim,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .background(colors.bg1, Square)
                .border(BorderStroke(1.dp, colors.controlLine), Square)
                .imePadding()
                .navigationBarsPadding(),
        ) {
            MuxSheetHeader(
                title = title,
                subtitle = subtitle,
                trailing = trailing,
                onClose = onDismiss,
            )
            HorizontalDivider(color = colors.line)
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = MuxSpacing.lg, vertical = 14.dp),
                content = content,
            )
            if (footer != null) {
                HorizontalDivider(color = colors.line)
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(colors.bg0)
                        .padding(horizontal = MuxSpacing.lg, vertical = MuxSpacing.md),
                    content = footer,
                )
            }
        }
    }
}

@Composable
internal fun MuxSheetHeader(
    title: String,
    subtitle: String? = null,
    trailing: @Composable (RowScope.() -> Unit)? = null,
    onClose: () -> Unit,
) {
    val colors = MuxTheme.colors
    Column(Modifier.fillMaxWidth().background(colors.bg0)) {
        Box(
            Modifier
                .padding(top = 8.dp)
                .size(width = 36.dp, height = 3.dp)
                .background(colors.controlLine, Square)
                .align(Alignment.CenterHorizontally),
        )
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .padding(start = MuxSpacing.lg, end = 6.dp, top = 4.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MuxSpacing.sm),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.fg0,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.fg2,
                        fontFamily = MonoFamily,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (trailing != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    content = trailing,
                )
            }
            IconButton(onClick = onClose, modifier = Modifier.size(48.dp)) {
                Icon(
                    Icons.Outlined.Close,
                    contentDescription = stringResource(R.string.cancel),
                    tint = colors.fg1,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
internal fun <T> MuxSegmentedSwitch(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MuxTheme.colors
    Row(
        modifier
            .border(BorderStroke(1.dp, colors.controlLine), Square)
            .background(colors.bg0, Square),
    ) {
        options.forEachIndexed { index, (value, label) ->
            if (index > 0) {
                Box(Modifier.width(1.dp).height(42.dp).background(colors.controlLine))
            }
            val isSelected = value == selected
            Box(
                Modifier
                    .weight(1f)
                    .height(42.dp)
                    .background(if (isSelected) colors.accent else colors.bg0, Square)
                    .semantics { this.selected = isSelected }
                    .clickable(role = Role.Tab) { onSelect(value) }
                    .padding(horizontal = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                    color = if (isSelected) colors.onAccent else colors.fg1,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun MuxChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: ImageVector? = null,
    accentColor: Color? = null,
    mono: Boolean = false,
) {
    val colors = MuxTheme.colors
    val activeFill = accentColor ?: colors.accentBg
    val activeBorder = accentColor ?: colors.cobalt
    val activeFg = if (accentColor != null) colors.onAccent else colors.cobalt

    Row(
        modifier
            .heightIn(min = 38.dp)
            .background(if (selected) activeFill else colors.bg1, Square)
            .border(BorderStroke(1.dp, if (selected) activeBorder else colors.controlLine), Square)
            .semantics { this.selected = selected }
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (leadingIcon != null) {
            Icon(
                leadingIcon,
                contentDescription = null,
                tint = if (selected) activeFg else colors.fg2,
                modifier = Modifier.size(15.dp),
            )
        }
        Text(
            label,
            style = MaterialTheme.typography.labelMedium.copy(
                fontFamily = if (mono) MonoFamily else null,
                fontFeatureSettings = TabularNumberFeature,
            ),
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (selected) activeFg else colors.fg1,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun MuxSectionHeading(
    title: String,
    count: Int? = null,
    collapsed: Boolean? = null,
    onToggleCollapse: (() -> Unit)? = null,
    aside: String? = null,
    onAsideClick: (() -> Unit)? = null,
) {
    val colors = MuxTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .then(
                if (onToggleCollapse != null) {
                    Modifier.heightIn(min = 44.dp).clickable(onClick = onToggleCollapse)
                } else {
                    Modifier.padding(vertical = 4.dp)
                },
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (collapsed != null) {
            Icon(
                if (collapsed) Icons.AutoMirrored.Outlined.KeyboardArrowRight else Icons.Outlined.KeyboardArrowDown,
                contentDescription = null,
                tint = colors.fg2,
                modifier = Modifier.size(18.dp),
            )
        }
        Text(
            title,
            style = MaterialTheme.typography.labelLarge,
            color = colors.fg1,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (count != null) {
            Box(
                Modifier
                    .background(colors.bg2, Square)
                    .border(BorderStroke(1.dp, colors.line), Square)
                    .padding(horizontal = 6.dp, vertical = 1.dp),
            ) {
                Text(
                    count.toString(),
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = TabularNumberFeature),
                    fontFamily = MonoFamily,
                    color = colors.fg2,
                )
            }
        }
        Spacer(Modifier.weight(1f))
        if (!aside.isNullOrBlank() && onAsideClick != null) {
            Box(
                Modifier
                    .heightIn(min = 36.dp)
                    .clickable(onClick = onAsideClick)
                    .padding(horizontal = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    aside,
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.cobalt,
                )
            }
        }
    }
}

@Composable
internal fun ConnectionBadgesRow(
    connected: Boolean,
    connecting: Boolean,
    e2eeActive: Boolean,
    usingLan: Boolean,
) {
    val colors = MuxTheme.colors
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val (dotColor, statusText) = when {
            connected -> colors.green to if (usingLan) stringResource(R.string.connection_lan) else stringResource(R.string.connection_relay)
            connecting -> colors.yellow to "连接中"
            else -> colors.red to "离线"
        }
        Row(
            Modifier
                .background(colors.bg0, Square)
                .border(BorderStroke(1.dp, colors.line), Square)
                .padding(horizontal = 7.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(Modifier.size(6.dp).background(dotColor, Square))
            if (connected && usingLan) {
                Icon(Icons.Outlined.Wifi, null, tint = colors.green, modifier = Modifier.size(12.dp))
            }
            Text(
                statusText,
                style = MaterialTheme.typography.labelSmall,
                color = colors.fg1,
                fontFamily = MonoFamily,
            )
        }
        if (connected && e2eeActive) {
            Row(
                Modifier
                    .background(colors.accentBg, Square)
                    .border(BorderStroke(1.dp, colors.accentBorder), Square)
                    .padding(horizontal = 6.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Icon(Icons.Outlined.Lock, null, tint = colors.cobalt, modifier = Modifier.size(11.dp))
                Text(
                    stringResource(R.string.connection_e2ee),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.cobalt,
                    fontFamily = MonoFamily,
                )
            }
        }
    }
}

@Composable
internal fun AgentStatusSquareBadge(status: AgentStatus) {
    val colors = MuxTheme.colors
    val fg = statusColor(status, colors)
    Row(
        Modifier
            .border(BorderStroke(1.dp, fg.copy(alpha = 0.45f)), Square)
            .background(fg.copy(alpha = 0.10f), Square)
            .padding(horizontal = 7.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(Modifier.size(6.dp).background(fg, Square))
        Text(
            stringResource(statusLabelRes(status)),
            style = MaterialTheme.typography.labelSmall,
            color = fg,
        )
    }
}

@Composable
internal fun SquareStepIndicator(
    modifier: Modifier = Modifier,
    color: Color = MuxTheme.colors.accent,
    blockSize: Dp = 7.dp,
    gap: Dp = 4.dp,
    blockCount: Int = 3,
) {
    val reducedMotion = MuxTheme.reducedMotion
    var active by remember { mutableIntStateOf(0) }
    LaunchedEffect(reducedMotion, blockCount) {
        if (reducedMotion) return@LaunchedEffect
        while (true) {
            delay(180)
            active = (active + 1) % blockCount.coerceAtLeast(1)
        }
    }
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(gap)) {
        repeat(blockCount) { idx ->
            val alpha = when {
                reducedMotion -> if (idx == 0) 1f else 0.45f
                idx == active -> 1f
                else -> 0.25f
            }
            Box(Modifier.size(blockSize).background(color.copy(alpha = alpha), Square))
        }
    }
}

private val WorkingSpinnerLeftCol = intArrayOf(0, 7, 6, 5)
private val WorkingSpinnerRightCol = intArrayOf(1, 2, 3, 4)

@Composable
internal fun WorkingDotSpinner(
    modifier: Modifier = Modifier,
    color: Color = MuxTheme.colors.cobalt,
) {
    val reducedMotion = MuxTheme.reducedMotion
    var frame by remember { mutableIntStateOf(0) }
    LaunchedEffect(reducedMotion) {
        if (reducedMotion) return@LaunchedEffect
        while (true) {
            delay(125)
            frame = (frame + 1) % 8
        }
    }
    Row(
        modifier = modifier.size(14.dp),
        horizontalArrangement = Arrangement.spacedBy(2.5.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(1.5.dp)) {
            WorkingSpinnerLeftCol.forEach { idx ->
                val alpha = if (!reducedMotion && idx == frame) 0.15f else 1f
                Box(Modifier.size(2.5.dp).background(color.copy(alpha = alpha), Square))
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(1.5.dp)) {
            WorkingSpinnerRightCol.forEach { idx ->
                val alpha = if (!reducedMotion && idx == frame) 0.15f else 1f
                Box(Modifier.size(2.5.dp).background(color.copy(alpha = alpha), Square))
            }
        }
    }
}

@Composable
internal fun ErrorPanel(
    error: String?,
    modifier: Modifier = Modifier,
    onDismiss: (() -> Unit)? = null,
    onRetry: (() -> Unit)? = null,
) {
    if (error.isNullOrBlank()) return
    val colors = MuxTheme.colors
    StatusNoticeBanner(
        text = error,
        bg = colors.errorBg,
        border = colors.errorLine,
        fg = colors.errorFg,
        icon = Icons.Outlined.ErrorOutline,
        onAction = onRetry,
        actionLabel = if (onRetry != null) stringResource(R.string.retry) else null,
        onDismiss = onDismiss,
        modifier = modifier,
    )
}

@Composable
internal fun StatusNoticeBanner(
    text: String,
    modifier: Modifier = Modifier,
    bg: Color = MuxTheme.colors.warningBg,
    border: Color = MuxTheme.colors.warningLine,
    fg: Color = MuxTheme.colors.warningFg,
    icon: ImageVector? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
) {
    Row(
        modifier
            .fillMaxWidth()
            .background(bg, Square)
            .border(BorderStroke(1.dp, border), Square)
            .padding(start = 12.dp, end = if (onDismiss != null) 4.dp else 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(16.dp))
        } else {
            Box(Modifier.size(6.dp).background(fg, Square))
        }
        Text(
            text = text,
            color = fg,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f).padding(vertical = 2.dp),
        )
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            Box(
                Modifier
                    .heightIn(min = 36.dp)
                    .border(BorderStroke(1.dp, fg.copy(alpha = 0.5f)), Square)
                    .clickable(onClick = onAction)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(actionLabel, style = MaterialTheme.typography.labelSmall, color = fg, fontWeight = FontWeight.SemiBold)
            }
        }
        if (onDismiss != null) {
            IconButton(onClick = onDismiss, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Outlined.Close, contentDescription = "关闭提示", tint = fg, modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
internal fun EmptyStateBox(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val colors = MuxTheme.colors
    Box(modifier.fillMaxWidth().padding(28.dp), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier
                    .size(52.dp)
                    .background(colors.bg2, Square)
                    .border(BorderStroke(1.dp, colors.line), Square),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, null, tint = colors.fg2, modifier = Modifier.size(26.dp))
            }
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                color = colors.fg0,
                textAlign = TextAlign.Center,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.fg2,
                    textAlign = TextAlign.Center,
                )
            }
            if (!actionLabel.isNullOrBlank() && onAction != null) {
                Spacer(Modifier.height(4.dp))
                Button(
                    onClick = onAction,
                    shape = Square,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.accent,
                        contentColor = colors.onAccent,
                    ),
                    modifier = Modifier.heightIn(min = 44.dp),
                ) {
                    Text(actionLabel)
                }
            }
        }
    }
}

@Composable
internal fun SkeletonWorkspaceList(
    modifier: Modifier = Modifier,
    rowCount: Int = 5,
) {
    val colors = MuxTheme.colors
    val reducedMotion = MuxTheme.reducedMotion
    val pulseAlpha = if (reducedMotion) {
        0.55f
    } else {
        val transition = rememberInfiniteTransition(label = "skeleton_pulse")
        transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 0.85f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 850),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "skeleton_alpha",
        ).value
    }

    Column(
        modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        repeat(rowCount) { idx ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(colors.bg1, Square)
                    .border(BorderStroke(1.dp, colors.line), Square)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(if (idx % 2 == 0) 0.52f else 0.38f)
                        .height(14.dp)
                        .background(colors.bg3.copy(alpha = pulseAlpha), Square),
                )
                Box(
                    Modifier
                        .fillMaxWidth(0.76f)
                        .height(11.dp)
                        .background(colors.bg2.copy(alpha = pulseAlpha), Square),
                )
            }
        }
    }
}

@Composable
internal fun MuxToastHost(
    toast: ToastMessage?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MuxTheme.colors
    val reducedMotion = MuxTheme.reducedMotion
    LaunchedEffect(toast?.id) {
        if (toast != null) {
            delay(2_800)
            onDismiss()
        }
    }

    AnimatedVisibility(
        visible = toast != null,
        enter = if (reducedMotion) fadeIn(tween(1)) else fadeIn(tween(MuxMotion.fastMs)) + slideInVertically(tween(MuxMotion.fastMs)) { it / 2 },
        exit = if (reducedMotion) fadeOut(tween(1)) else fadeOut(tween(MuxMotion.exitMs)) + slideOutVertically(tween(MuxMotion.exitMs)) { it / 2 },
        modifier = modifier,
    ) {
        toast?.let { msg ->
            val (bg, border, fg, icon) = when (msg.level) {
                ToastLevel.SUCCESS -> Quad(colors.greenBg, colors.greenLine, colors.green, Icons.Outlined.CheckCircle)
                ToastLevel.ERROR -> Quad(colors.errorBg, colors.errorLine, colors.errorFg, Icons.Outlined.ErrorOutline)
                ToastLevel.INFO -> Quad(colors.bg1, colors.controlLine, colors.fg0, Icons.Outlined.Info)
            }
            Surface(
                shape = Square,
                color = bg,
                border = BorderStroke(1.dp, border),
                shadowElevation = 4.dp,
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = 10.dp)
                    .clickable(onClick = onDismiss),
            ) {
                Row(
                    Modifier
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                        .semantics { contentDescription = msg.text },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(17.dp))
                    Text(
                        msg.text,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = fg,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

@Composable
internal fun TextScaleRow(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
) {
    val colors = MuxTheme.colors
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                label,
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = TabularNumberFeature),
                color = colors.fg1,
                fontFamily = MonoFamily,
            )
            Box(
                Modifier
                    .heightIn(min = 36.dp)
                    .clickable { onChange(1.0f) }
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "重置 100%",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.cobalt,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        Slider(
            value = value,
            onValueChange = onChange,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = colors.accent,
                activeTrackColor = colors.accent,
                inactiveTrackColor = colors.bg2,
            ),
        )
    }
}
