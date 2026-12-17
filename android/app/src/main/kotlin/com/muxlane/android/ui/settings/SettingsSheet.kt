package com.muxlane.android.ui.settings

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.muxlane.android.AppThemeMode
import com.muxlane.android.MonoFamily
import com.muxlane.android.MuxTheme
import com.muxlane.android.R
import com.muxlane.android.Square
import com.muxlane.android.TabularNumberFeature
import com.muxlane.android.TerminalThemeMode
import com.muxlane.android.UiState
import com.muxlane.android.ui.components.ConnectionBadgesRow
import com.muxlane.android.ui.components.MuxSectionHeading
import com.muxlane.android.ui.components.MuxSegmentedSwitch
import com.muxlane.android.ui.components.MuxSheetFrame
import com.muxlane.android.ui.components.TextScaleRow
import kotlin.math.roundToInt

@Composable
internal fun DiagnosticsSettingsSheet(
    state: UiState,
    onReconnect: () -> Unit,
    onAddMachine: () -> Unit,
    onSwitchMachine: (String) -> Unit,
    onRemoveMachine: (String) -> Unit,
    onThemeMode: (AppThemeMode) -> Unit,
    onTerminalThemeMode: (TerminalThemeMode) -> Unit,
    onChatTextScale: (Float) -> Unit,
    onTerminalTextScale: (Float) -> Unit,
    onResetQuickCommands: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MuxTheme.colors
    val terminalPalette = MuxTheme.terminal
    val context = LocalContext.current
    val active = state.pairing

    var notifGranted by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < 33 ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED,
        )
    }
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        notifGranted = granted
    }

    MuxSheetFrame(
        onDismiss = onDismiss,
        title = stringResource(R.string.host_settings),
        subtitle = active?.machineName ?: active?.hostId,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 520.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (active != null) {
                Surface(shape = Square, color = colors.bg0, border = BorderStroke(1.dp, colors.line)) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(active.machineName ?: active.hostId, style = MaterialTheme.typography.titleMedium, color = colors.fg0)
                                Text(
                                    buildString {
                                        append(active.hostId)
                                        state.serverVersion?.let { append(" · v$it") }
                                        state.lastLatencyMs?.let { append(" · ${it}ms") }
                                    },
                                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = TabularNumberFeature),
                                    color = colors.fg2,
                                    fontFamily = MonoFamily,
                                )
                            }
                            ConnectionBadgesRow(
                                connected = state.connected,
                                connecting = state.connecting,
                                e2eeActive = state.e2eeActive,
                                usingLan = state.usingLan,
                            )
                        }
                        Text(
                            "中继: ${active.relayUrl}",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.fg2,
                            fontFamily = MonoFamily,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!active.lanUrl.isNullOrBlank()) {
                            Text(
                                "局域网: ${active.lanUrl}",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.fg2,
                                fontFamily = MonoFamily,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    onReconnect()
                                    onDismiss()
                                },
                                shape = Square,
                                border = BorderStroke(1.dp, colors.controlLine),
                                modifier = Modifier.weight(1f).heightIn(min = 42.dp),
                            ) {
                                Icon(Icons.Outlined.Refresh, null, tint = colors.fg0, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("重连当前主机", color = colors.fg0)
                            }
                            OutlinedButton(
                                onClick = {
                                    onRemoveMachine(active.hostId)
                                    onDismiss()
                                },
                                shape = Square,
                                border = BorderStroke(1.dp, colors.red.copy(alpha = 0.55f)),
                                modifier = Modifier.heightIn(min = 42.dp),
                            ) { Text("解绑", color = colors.red) }
                        }
                    }
                }
            }

            if (state.pairings.size > 1) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    MuxSectionHeading(title = "切换已配对主机", count = state.pairings.size)
                    state.pairings.forEach { pairing ->
                        val isCurrent = pairing.hostId == active?.hostId
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 52.dp)
                                .background(if (isCurrent) colors.accentBg else colors.bg0, Square)
                                .border(BorderStroke(1.dp, if (isCurrent) colors.cobalt else colors.line), Square)
                                .clickable {
                                    if (!isCurrent) onSwitchMachine(pairing.hostId)
                                    onDismiss()
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(Modifier.size(8.dp).background(if (isCurrent && state.connected) colors.green else colors.fg2, Square))
                            Column(Modifier.weight(1f)) {
                                Text(pairing.machineName ?: pairing.hostId, style = MaterialTheme.typography.titleMedium, color = colors.fg0)
                                Text(pairing.hostId, style = MaterialTheme.typography.labelSmall, color = colors.fg2, fontFamily = MonoFamily)
                            }
                            if (isCurrent) {
                                Text("当前", style = MaterialTheme.typography.labelSmall, color = colors.cobalt, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }

            // Appearance & Theme section
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MuxSectionHeading(title = "外观与主题")
                Text("应用主题", style = MaterialTheme.typography.labelSmall, color = colors.fg2)
                MuxSegmentedSwitch(
                    options = listOf(
                        AppThemeMode.SYSTEM to "跟随系统",
                        AppThemeMode.LIGHT to "浅色",
                        AppThemeMode.DARK to "深色",
                    ),
                    selected = state.themeMode,
                    onSelect = onThemeMode,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("终端配色", style = MaterialTheme.typography.labelSmall, color = colors.fg2)
                MuxSegmentedSwitch(
                    options = listOf(
                        TerminalThemeMode.MATCH_APP to "跟随应用",
                        TerminalThemeMode.LIGHT to "浅色终端",
                        TerminalThemeMode.DARK to "深色终端",
                    ),
                    selected = state.terminalThemeMode,
                    onSelect = onTerminalThemeMode,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // Notifications permission status (Android 13+)
            if (Build.VERSION.SDK_INT >= 33) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    MuxSectionHeading(title = "通知与提醒")
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(colors.bg0, Square)
                            .border(BorderStroke(1.dp, colors.line), Square)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            if (notifGranted) Icons.Outlined.NotificationsActive else Icons.Outlined.NotificationsOff,
                            contentDescription = null,
                            tint = if (notifGranted) colors.green else colors.yellow,
                            modifier = Modifier.size(20.dp),
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                if (notifGranted) "系统通知已开启" else "系统通知未开启",
                                style = MaterialTheme.typography.labelLarge,
                                color = colors.fg0,
                            )
                            Text(
                                "用于后台审批快捷操作与 Agent 任务完成提醒",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.fg2,
                            )
                        }
                        if (!notifGranted) {
                            OutlinedButton(
                                onClick = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                                shape = Square,
                                border = BorderStroke(1.dp, colors.cobalt),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.heightIn(min = 38.dp),
                            ) { Text("开启", color = colors.cobalt, fontSize = 12.sp) }
                        } else {
                            OutlinedButton(
                                onClick = {
                                    context.startActivity(
                                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                        },
                                    )
                                },
                                shape = Square,
                                border = BorderStroke(1.dp, colors.controlLine),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.heightIn(min = 38.dp),
                            ) { Text("管理", color = colors.fg1, fontSize = 12.sp) }
                        }
                    }
                }
            }

            // Typography section with live preview
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MuxSectionHeading(title = stringResource(R.string.text_size_settings))
                TextScaleRow(
                    label = "对话字体 (${(state.chatTextScale * 100).roundToInt()}%)",
                    value = state.chatTextScale,
                    range = 0.85f..1.4f,
                    onChange = onChatTextScale,
                )
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(colors.bg0, Square)
                        .border(BorderStroke(1.dp, colors.line), Square)
                        .padding(10.dp),
                ) {
                    Text(
                        "对话排版预览：支持中英混排与 `inline code` 清晰展示。",
                        fontSize = (14.5f * state.chatTextScale).sp,
                        lineHeight = (22f * state.chatTextScale).sp,
                        color = colors.fg0,
                    )
                }
                TextScaleRow(
                    label = "终端字体 (${(state.terminalTextScale * 100).roundToInt()}%)",
                    value = state.terminalTextScale,
                    range = 0.7f..1.65f,
                    onChange = onTerminalTextScale,
                )
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(terminalPalette.surface, Square)
                        .border(BorderStroke(1.dp, terminalPalette.border), Square)
                        .padding(10.dp),
                ) {
                    Text(
                        "$ git status -sb && cargo test",
                        fontFamily = MonoFamily,
                        fontSize = (13.5f * state.terminalTextScale).sp,
                        color = terminalPalette.foreground,
                    )
                }
            }

            // Quick commands reset
            if (state.quickCommands.any { it.id.startsWith("custom_") }) {
                OutlinedButton(
                    onClick = onResetQuickCommands,
                    shape = Square,
                    border = BorderStroke(1.dp, colors.controlLine),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                ) {
                    Icon(Icons.Outlined.RestartAlt, null, tint = colors.fg1, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("恢复默认快捷指令", color = colors.fg0)
                }
            }

            Button(
                onClick = {
                    onDismiss()
                    onAddMachine()
                },
                shape = Square,
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.accent,
                    contentColor = colors.onAccent,
                ),
                contentPadding = PaddingValues(vertical = 12.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Icon(Icons.Outlined.Add, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.add_machine), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}
