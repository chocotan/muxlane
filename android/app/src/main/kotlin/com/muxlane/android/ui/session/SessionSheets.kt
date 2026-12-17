package com.muxlane.android.ui.session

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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.DriveFileRenameOutline
import androidx.compose.material.icons.outlined.FormatSize
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.muxlane.android.MonoFamily
import com.muxlane.android.MuxTheme
import com.muxlane.android.QuickCommandItem
import com.muxlane.android.R
import com.muxlane.android.SessionPaneMode
import com.muxlane.android.SessionTabSummary
import com.muxlane.android.Square
import com.muxlane.android.TabPriorityGroup
import com.muxlane.android.UiState
import com.muxlane.android.driverBadgeLabel
import com.muxlane.android.statusColor
import com.muxlane.android.ui.components.AgentStatusSquareBadge
import com.muxlane.android.ui.components.MuxSectionHeading
import com.muxlane.android.ui.components.MuxSheetFrame
import com.muxlane.android.ui.components.TextScaleRow
import com.muxlane.android.ui.components.WorkingDotSpinner
import muxlane.chat.BackgroundJob
import muxlane.chat.SessionSubagent
import muxlane.protocol.AgentInstance
import muxlane.protocol.AgentStatus
import kotlin.math.roundToInt

@Composable
internal fun OpenTabsSheet(
    tabs: List<SessionTabSummary>,
    activeAgentId: String,
    onSelect: (SessionTabSummary) -> Unit,
    onCloseTab: (SessionTabSummary) -> Unit,
    onNewTab: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MuxTheme.colors
    val grouped = remember(tabs) {
        listOf(
            TabPriorityGroup.NEEDS_YOU to "需要你确认",
            TabPriorityGroup.WORKING to "进行中",
            TabPriorityGroup.OTHER to "其他标签",
        ).mapNotNull { (grp, title) ->
            val items = tabs.filter { it.group == grp }
            if (items.isEmpty()) null else Triple(grp, title, items)
        }
    }
    MuxSheetFrame(
        onDismiss = onDismiss,
        title = stringResource(R.string.open_tabs_count, tabs.size),
        subtitle = "点按切换会话",
        trailing = {
            Button(
                onClick = onNewTab,
                shape = Square,
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.accent,
                    contentColor = colors.onAccent,
                ),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.height(36.dp),
            ) {
                Icon(Icons.Outlined.Add, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.new_tab_title), fontSize = 12.sp)
            }
        },
    ) {
        Column(
            Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            grouped.forEach { (grp, header, list) ->
                MuxSectionHeading(title = header, count = list.size)
                list.forEach { tab ->
                    val current = tab.agentId == activeAgentId
                    Surface(
                        shape = Square,
                        color = if (current) colors.accentBg else colors.bg0,
                        border = BorderStroke(
                            1.dp,
                            when {
                                current -> colors.cobalt
                                grp == TabPriorityGroup.NEEDS_YOU -> colors.yellow
                                else -> colors.line
                            },
                        ),
                        modifier = Modifier.fillMaxWidth().clickable { onSelect(tab) },
                    ) {
                        Row(
                            Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (tab.status == AgentStatus.WORKING) {
                                WorkingDotSpinner(color = colors.cobalt)
                            } else {
                                Box(Modifier.size(14.dp), contentAlignment = Alignment.Center) {
                                    Box(Modifier.size(8.dp).background(statusColor(tab.status, colors), Square))
                                }
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    tab.title,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = colors.fg0,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    buildString {
                                        append(tab.projectName)
                                        tab.worktree?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
                                        append(" · ${driverBadgeLabel(tab.agentType, tab.driverMode)}")
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.fg2,
                                    fontFamily = MonoFamily,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (current) {
                                Text("当前", style = MaterialTheme.typography.labelSmall, color = colors.cobalt, fontWeight = FontWeight.SemiBold)
                            } else if (tab.pendingApprovalsCount > 0) {
                                Text("${tab.pendingApprovalsCount} 待批", style = MaterialTheme.typography.labelSmall, color = colors.warningFg)
                            }
                            IconButton(onClick = { onCloseTab(tab) }, modifier = Modifier.size(40.dp)) {
                                Icon(Icons.Outlined.Close, stringResource(R.string.close_tab), tint = colors.fg2, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SessionActivitySheet(
    subagents: List<SessionSubagent>,
    bgJobs: List<BackgroundJob>,
    onRunCommand: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MuxTheme.colors
    MuxSheetFrame(
        onDismiss = onDismiss,
        title = "子代理与后台任务",
        subtitle = buildString {
            if (subagents.isNotEmpty()) append("子代理 ${subagents.size}")
            if (subagents.isNotEmpty() && bgJobs.isNotEmpty()) append(" · ")
            if (bgJobs.isNotEmpty()) append("后台任务 ${bgJobs.size}")
        },
    ) {
        Column(
            Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (subagents.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Outlined.SmartToy, null, tint = colors.fg1, modifier = Modifier.size(16.dp))
                        Text("子代理 (${subagents.size})", style = MaterialTheme.typography.labelLarge, color = colors.fg0)
                    }
                    Box(
                        Modifier
                            .background(colors.accentBg, Square)
                            .border(BorderStroke(1.dp, colors.accentBorder), Square)
                            .clickable { onRunCommand("/agents") }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text("/agents", style = MaterialTheme.typography.labelSmall, color = colors.cobalt, fontFamily = MonoFamily)
                    }
                }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .border(BorderStroke(1.dp, colors.controlLine), Square)
                        .background(colors.bg1, Square),
                ) {
                    subagents.forEachIndexed { idx, sub ->
                        if (idx > 0) HorizontalDivider(color = colors.line)
                        val isRunning = sub.status == "running" || sub.status == "queued"
                        val dotColor = when {
                            isRunning -> colors.cobalt
                            sub.status == "completed" -> colors.green
                            sub.status == "error" || sub.status == "interrupted" -> colors.red
                            else -> colors.fg2
                        }
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (isRunning) {
                                WorkingDotSpinner(color = colors.cobalt, modifier = Modifier.padding(top = 2.dp))
                            } else {
                                Box(Modifier.padding(top = 6.dp).size(7.dp).background(dotColor, Square))
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    sub.description.ifBlank { sub.agent },
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.fg0,
                                )
                                Text(
                                    buildString {
                                        append(sub.agent)
                                        append(" · ")
                                        append(if (sub.turns > 0) "${sub.turns} 轮" else sub.status)
                                        sub.activeTool?.takeIf { isRunning && it.isNotBlank() }?.let { append(" · $it") }
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.fg2,
                                    fontFamily = MonoFamily,
                                )
                            }
                        }
                    }
                }
            }

            if (bgJobs.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Outlined.Layers, null, tint = colors.fg1, modifier = Modifier.size(16.dp))
                        Text("后台任务 (${bgJobs.size})", style = MaterialTheme.typography.labelLarge, color = colors.fg0)
                    }
                    Box(
                        Modifier
                            .background(colors.accentBg, Square)
                            .border(BorderStroke(1.dp, colors.accentBorder), Square)
                            .clickable { onRunCommand("/jobs") }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text("/jobs", style = MaterialTheme.typography.labelSmall, color = colors.cobalt, fontFamily = MonoFamily)
                    }
                }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .border(BorderStroke(1.dp, colors.controlLine), Square)
                        .background(colors.bg1, Square),
                ) {
                    bgJobs.forEachIndexed { idx, job ->
                        if (idx > 0) HorizontalDivider(color = colors.line)
                        val isRunning = job.status == "running"
                        val dotColor = when {
                            isRunning -> colors.cobalt
                            job.status == "completed" -> colors.green
                            job.status == "failed" || job.status == "killed" -> colors.red
                            else -> colors.fg2
                        }
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (isRunning) {
                                WorkingDotSpinner(color = colors.cobalt, modifier = Modifier.padding(top = 2.dp))
                            } else {
                                Box(Modifier.padding(top = 6.dp).size(7.dp).background(dotColor, Square))
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    job.description.ifBlank { job.command.orEmpty().ifBlank { job.name } },
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.fg0,
                                )
                                Text(
                                    buildString {
                                        append(job.name)
                                        append(" · ")
                                        append(if (isRunning) "运行中" else job.status)
                                        job.exitCode?.let { append(" · exit $it") }
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.fg2,
                                    fontFamily = MonoFamily,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun QuickCommandsSheet(
    mode: SessionPaneMode,
    allCommands: List<QuickCommandItem>,
    onRun: (QuickCommandItem) -> Unit,
    onAdd: (label: String, command: String) -> Unit,
    onDelete: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MuxTheme.colors
    var adding by remember { mutableStateOf(false) }
    var newLabel by remember { mutableStateOf("") }
    var newCmd by remember { mutableStateOf("") }
    val commands = remember(mode, allCommands) {
        allCommands.filter { if (mode == SessionPaneMode.CHAT) it.forChat else it.forTerminal }
    }

    MuxSheetFrame(
        onDismiss = onDismiss,
        title = stringResource(R.string.quick_commands),
        subtitle = if (mode == SessionPaneMode.CHAT) "发送到当前对话" else "输入到当前终端",
        trailing = {
            OutlinedButton(
                onClick = { adding = !adding },
                shape = Square,
                border = BorderStroke(1.dp, colors.controlLine),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.height(36.dp),
            ) {
                Icon(if (adding) Icons.Outlined.Close else Icons.Outlined.Add, null, tint = colors.fg0, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(if (adding) "收起" else "新增", color = colors.fg0, fontSize = 12.sp)
            }
        },
    ) {
        Column(
            Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (adding) {
                Surface(shape = Square, color = colors.bg0, border = BorderStroke(1.dp, colors.cobalt)) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = newLabel,
                            onValueChange = { newLabel = it },
                            label = { Text("名称") },
                            placeholder = { Text(if (mode == SessionPaneMode.CHAT) "如：总结改动" else "如：运行测试") },
                            singleLine = true,
                            shape = Square,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = newCmd,
                            onValueChange = { newCmd = it },
                            label = { Text(if (mode == SessionPaneMode.CHAT) "指令内容" else "终端命令") },
                            placeholder = { Text(if (mode == SessionPaneMode.CHAT) "请总结本轮所有修改" else "npm test") },
                            singleLine = mode == SessionPaneMode.TERMINAL,
                            maxLines = 3,
                            shape = Square,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(
                            onClick = {
                                if (newLabel.isNotBlank() && newCmd.isNotBlank()) {
                                    onAdd(newLabel, newCmd)
                                    newLabel = ""
                                    newCmd = ""
                                    adding = false
                                }
                            },
                            enabled = newLabel.isNotBlank() && newCmd.isNotBlank(),
                            shape = Square,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.accent,
                                contentColor = colors.onAccent,
                            ),
                            modifier = Modifier.fillMaxWidth().height(42.dp),
                        ) { Text("保存快捷指令") }
                    }
                }
            }
            commands.forEach { cmd ->
                Surface(
                    shape = Square,
                    color = colors.bg0,
                    border = BorderStroke(1.dp, colors.controlLine),
                    modifier = Modifier.fillMaxWidth().clickable { onRun(cmd) },
                ) {
                    Row(
                        Modifier.padding(start = 12.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(cmd.label, style = MaterialTheme.typography.titleMedium, color = colors.fg0)
                            Text(
                                cmd.command.trim(),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.fg2,
                                fontFamily = MonoFamily,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (cmd.id.startsWith("custom_")) {
                            IconButton(onClick = { onDelete(cmd.id) }, modifier = Modifier.size(40.dp)) {
                                Icon(Icons.Outlined.DeleteOutline, "删除快捷指令", tint = colors.fg2, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SessionTextSizeSheet(
    mode: SessionPaneMode,
    chatScale: Float,
    terminalScale: Float,
    onChatScaleChange: (Float) -> Unit,
    onTerminalScaleChange: (Float) -> Unit,
    onDismiss: () -> Unit,
) {
    MuxSheetFrame(
        onDismiss = onDismiss,
        title = stringResource(R.string.text_size_settings),
        subtitle = if (mode == SessionPaneMode.CHAT) "对话视图字号（自动保存）" else "终端网格字号（支持双指捏合）",
    ) {
        if (mode == SessionPaneMode.CHAT) {
            TextScaleRow(
                label = "当前比例 ${(chatScale * 100).roundToInt()}%",
                value = chatScale,
                range = 0.85f..1.4f,
                onChange = onChatScaleChange,
            )
        } else {
            TextScaleRow(
                label = "当前比例 ${(terminalScale * 100).roundToInt()}%",
                value = terminalScale,
                range = 0.7f..1.65f,
                onChange = onTerminalScaleChange,
            )
        }
    }
}

@Composable
internal fun SessionDetailsSheet(
    state: UiState,
    agent: AgentInstance?,
    agentTitle: String,
    projectName: String,
    projectPath: String,
    worktree: String?,
    workdir: String?,
    driverLabel: String,
    modelName: String?,
    thinkingLevel: String?,
    terminalDims: String?,
    onCopyText: (label: String, value: String) -> Unit,
    onRename: () -> Unit,
    onOpenTextSize: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MuxTheme.colors
    MuxSheetFrame(
        onDismiss = onDismiss,
        title = agentTitle,
        subtitle = projectName,
        trailing = {
            agent?.let { AgentStatusSquareBadge(it.status) }
        },
    ) {
        Column(
            Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DetailMetaRow("驱动引擎", driverLabel)
            worktree?.takeIf { it.isNotBlank() }?.let { wt ->
                DetailMetaRow("Worktree", wt, onCopy = { onCopyText("Worktree 名称", wt) })
            }
            workdir?.takeIf { it.isNotBlank() }?.let { dir ->
                DetailMetaRow("工作目录", dir, onCopy = { onCopyText("工作目录路径", dir) })
            }
            if (projectPath.isNotBlank()) {
                val label = if (!workdir.isNullOrBlank()) "项目目录" else "工作目录"
                DetailMetaRow(label, projectPath, onCopy = { onCopyText(label, projectPath) })
            }
            modelName?.let { DetailMetaRow("当前模型", it) }
            thinkingLevel?.let { DetailMetaRow("思考强度", it) }
            terminalDims?.let { DetailMetaRow("终端网格", it) }
            DetailMetaRow(
                "连接通道",
                buildString {
                    append(if (state.usingLan) "LAN 局域网" else "中继服务器")
                    if (state.e2eeActive) append(" · E2EE 端到端加密")
                    state.lastLatencyMs?.let { append(" · ${it}ms") }
                },
            )
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = onRename,
                    shape = Square,
                    border = BorderStroke(1.dp, colors.controlLine),
                    modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                ) {
                    Icon(Icons.Outlined.DriveFileRenameOutline, null, tint = colors.fg0, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.rename), color = colors.fg0)
                }
                OutlinedButton(
                    onClick = onOpenTextSize,
                    shape = Square,
                    border = BorderStroke(1.dp, colors.controlLine),
                    modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                ) {
                    Icon(Icons.Outlined.FormatSize, null, tint = colors.fg0, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.text_size_settings), color = colors.fg0)
                }
            }
        }
    }
}

@Composable
private fun DetailMetaRow(
    label: String,
    value: String,
    onCopy: (() -> Unit)? = null,
) {
    val colors = MuxTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .background(colors.bg0, Square)
            .border(BorderStroke(1.dp, colors.line), Square)
            .then(if (onCopy != null) Modifier.clickable(onClick = onCopy) else Modifier)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = colors.fg2)
        Spacer(Modifier.width(12.dp))
        Row(
            Modifier.weight(1f),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                value,
                style = MaterialTheme.typography.bodySmall,
                color = colors.fg0,
                fontFamily = MonoFamily,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (onCopy != null) {
                Spacer(Modifier.width(6.dp))
                Icon(Icons.Outlined.ContentCopy, contentDescription = "复制$label", tint = colors.fg2, modifier = Modifier.size(14.dp))
            }
        }
    }
}

@Composable
internal fun RenameSessionDialog(
    initialTitle: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MuxTheme.colors
    var title by remember(initialTitle) { mutableStateOf(initialTitle) }
    val valid = title.trim().isNotEmpty() && title.trim() != initialTitle

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = Square,
        containerColor = colors.bg1,
        titleContentColor = colors.fg0,
        textContentColor = colors.fg1,
        title = { Text("重命名会话") },
        text = {
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                label = { Text("会话标题") },
                singleLine = true,
                shape = Square,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = colors.cobalt,
                    unfocusedBorderColor = colors.controlLine,
                    focusedTextColor = colors.fg0,
                    unfocusedTextColor = colors.fg0,
                ),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (valid) onConfirm(title.trim()) }),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(title.trim()) },
                enabled = valid,
                shape = Square,
            ) {
                Text(stringResource(R.string.save), color = if (valid) colors.cobalt else colors.fg2)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, shape = Square) {
                Text(stringResource(R.string.cancel), color = colors.fg1)
            }
        },
    )
}
