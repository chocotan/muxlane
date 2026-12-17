package com.muxlane.android.ui.workspace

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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.muxlane.android.MonoFamily
import com.muxlane.android.MuxColors
import com.muxlane.android.MuxTheme
import com.muxlane.android.R
import com.muxlane.android.Square
import com.muxlane.android.UiState
import com.muxlane.android.formatRelativeAge
import com.muxlane.android.ui.components.EmptyStateBox
import com.muxlane.android.ui.components.MuxSheetFrame
import muxlane.protocol.BotDefinitionSummary
import muxlane.protocol.BotRunRecord
import muxlane.protocol.BotRunStatus

@Composable
internal fun BotsSheet(
    state: UiState,
    onTrigger: (String) -> Unit,
    onOpenDetail: (BotDefinitionSummary) -> Unit,
    onDismiss: () -> Unit,
) {
    MuxSheetFrame(
        onDismiss = onDismiss,
        title = stringResource(R.string.bots_section),
        subtitle = "${state.bots.size} 个自动化任务",
    ) {
        if (state.bots.isEmpty()) {
            EmptyStateBox(
                icon = Icons.Outlined.SmartToy,
                title = "暂无定时任务 Bot",
                subtitle = "可在桌面端创建自动化 Bot，完成后这里会自动同步运行记录。",
                modifier = Modifier.height(220.dp),
            )
        } else {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                state.bots.forEach { bot ->
                    val latestRun = state.botRuns.firstOrNull { it.botId == bot.id }
                    BotHubCard(
                        bot = bot,
                        latestRun = latestRun,
                        connected = state.connected,
                        onTrigger = { onTrigger(bot.id) },
                        onOpenDetail = { onOpenDetail(bot) },
                    )
                }
            }
        }
    }
}

@Composable
private fun BotHubCard(
    bot: BotDefinitionSummary,
    latestRun: BotRunRecord?,
    connected: Boolean,
    onTrigger: () -> Unit,
    onOpenDetail: () -> Unit,
) {
    val colors = MuxTheme.colors
    Surface(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenDetail),
        shape = Square,
        color = colors.bg0,
        border = BorderStroke(1.dp, colors.line),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier
                    .size(38.dp)
                    .background(colors.bg2, Square)
                    .border(BorderStroke(1.dp, colors.line), Square),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Outlined.SmartToy,
                    contentDescription = null,
                    tint = if (bot.enabled) colors.cobalt else colors.fg2,
                    modifier = Modifier.size(19.dp),
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    bot.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.fg0,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    buildString {
                        append(bot.agentType.name.lowercase())
                        append(" · ${bot.permission}")
                        latestRun?.let { append(" · ${botRunStatusLabel(it.status)}") }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.fg2,
                    fontFamily = MonoFamily,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            OutlinedButton(
                onClick = onTrigger,
                enabled = connected,
                shape = Square,
                border = BorderStroke(1.dp, colors.controlLine),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.heightIn(min = 40.dp),
            ) {
                Icon(Icons.Outlined.PlayArrow, null, tint = colors.fg0, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(3.dp))
                Text("运行", color = colors.fg0, fontSize = 13.sp)
            }
        }
    }
}

@Composable
internal fun BotDetailSheet(
    bot: BotDefinitionSummary,
    runs: List<BotRunRecord>,
    liveAgentIds: Set<String>,
    onTrigger: () -> Unit,
    onOpenLiveAgent: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MuxTheme.colors
    MuxSheetFrame(
        onDismiss = onDismiss,
        title = bot.name,
        subtitle = "${bot.agentType.name} · ${bot.permission}",
        footer = {
            Button(
                onClick = onTrigger,
                shape = Square,
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.accent,
                    contentColor = colors.onAccent,
                ),
                modifier = Modifier.fillMaxWidth().height(46.dp),
            ) {
                Icon(Icons.Outlined.PlayArrow, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.bot_run_now))
            }
        },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 460.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                buildString {
                    append("代理: ${bot.agentType.name.lowercase()}")
                    if (bot.isolatedWorktree) append(" · git worktree")
                    append(" · ${if (bot.enabled) "已启用" else "已暂停"}")
                },
                style = MaterialTheme.typography.labelMedium,
                color = colors.fg2,
                fontFamily = MonoFamily,
            )
            if (runs.isEmpty()) {
                EmptyStateBox(
                    icon = Icons.Outlined.SmartToy,
                    title = "尚无执行记录",
                    subtitle = "点击下方「立即运行」触发一次执行。",
                )
            } else {
                Text("最近执行 (${runs.size})", style = MaterialTheme.typography.labelLarge, color = colors.fg0)
                val nowMs = System.currentTimeMillis()
                runs.take(10).forEach { run ->
                    Surface(shape = Square, color = colors.bg0, border = BorderStroke(1.dp, colors.line)) {
                        Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(
                                    botRunStatusLabel(run.status),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = botRunStatusColor(run.status, colors),
                                    fontFamily = MonoFamily,
                                )
                                Text(
                                    buildString {
                                        append(run.triggerSource)
                                        val age = formatRelativeAge(run.startedAt, nowMs)
                                        if (age.isNotEmpty()) append(" · $age")
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.fg2,
                                    fontFamily = MonoFamily,
                                )
                            }
                            (run.summary ?: run.error)?.takeIf { it.isNotBlank() }?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall, color = colors.fg1, maxLines = 3, overflow = TextOverflow.Ellipsis)
                            }
                            run.agentId?.takeIf { it in liveAgentIds }?.let { liveId ->
                                TextButton(
                                    onClick = { onOpenLiveAgent(liveId) },
                                    shape = Square,
                                    contentPadding = PaddingValues(0.dp),
                                    modifier = Modifier.heightIn(min = 36.dp),
                                ) { Text("打开运行会话 →", color = colors.cobalt) }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun botRunStatusLabel(status: BotRunStatus): String = when (status) {
    BotRunStatus.QUEUED -> "排队中"
    BotRunStatus.RUNNING -> "运行中"
    BotRunStatus.NEEDS_APPROVAL -> "等待审批"
    BotRunStatus.SUCCEEDED -> "成功"
    BotRunStatus.FAILED -> "失败"
    BotRunStatus.TIMED_OUT -> "超时"
    BotRunStatus.CANCELLED -> "已取消"
}

private fun botRunStatusColor(status: BotRunStatus, colors: MuxColors): Color = when (status) {
    BotRunStatus.RUNNING -> colors.cobalt
    BotRunStatus.NEEDS_APPROVAL -> colors.yellow
    BotRunStatus.SUCCEEDED -> colors.green
    BotRunStatus.FAILED, BotRunStatus.TIMED_OUT -> colors.red
    else -> colors.fg2
}
