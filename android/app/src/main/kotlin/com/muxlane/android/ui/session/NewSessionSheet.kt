package com.muxlane.android.ui.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.muxlane.android.MonoFamily
import com.muxlane.android.MuxTheme
import com.muxlane.android.MuxlaneViewModel
import com.muxlane.android.NewTabSurface
import com.muxlane.android.R
import com.muxlane.android.Square
import com.muxlane.android.UiState
import com.muxlane.android.WorktreeHintTone
import com.muxlane.android.describeWorktreePreview
import com.muxlane.android.displayName
import com.muxlane.android.orderAgentPresetsPiFirst
import com.muxlane.android.presetChatDriver
import com.muxlane.android.ui.components.ErrorPanel
import com.muxlane.android.ui.components.MuxChip
import com.muxlane.android.ui.components.MuxSectionHeading
import com.muxlane.android.ui.components.MuxSegmentedSwitch
import com.muxlane.android.ui.components.MuxSheetFrame
import com.muxlane.android.ui.components.SquareStepIndicator
import muxlane.protocol.AgentPreset
import muxlane.protocol.AgentType

@Composable
internal fun NewTabSheet(
    model: MuxlaneViewModel,
    state: UiState,
) {
    val colors = MuxTheme.colors
    val projectId = state.spawnProject ?: return
    val projects = state.snapshot?.projects.orEmpty()
    val currentProject = projects.find { it.id == projectId }
    val (allAgentPresets, shellPreset) = remember(state.presets) { orderAgentPresetsPiFirst(state.presets) }
    val chatAgentPresets = remember(allAgentPresets) {
        allAgentPresets.filter { presetChatDriver(it.agentType) != null }
    }
    var surface by remember(projectId) { mutableStateOf(NewTabSurface.CHAT) }
    var worktree by remember(projectId) { mutableStateOf("") }
    var initialPrompt by remember(projectId) { mutableStateOf("") }

    val visiblePresets = remember(surface, chatAgentPresets, allAgentPresets, shellPreset) {
        if (surface == NewTabSurface.CHAT) {
            chatAgentPresets
        } else {
            allAgentPresets + listOfNotNull(shellPreset)
        }
    }

    var selectedPresetId by remember(projectId, surface) { mutableStateOf<String?>(null) }
    LaunchedEffect(visiblePresets) {
        if (visiblePresets.isNotEmpty() && visiblePresets.none { it.id == selectedPresetId }) {
            selectedPresetId = visiblePresets.first().id
        }
    }
    val selectedPreset = visiblePresets.find { it.id == selectedPresetId } ?: visiblePresets.firstOrNull()

    val worktreeResult = state.worktrees
    val existingWorktrees = worktreeResult?.worktrees.orEmpty()
    val mainWorktree = existingWorktrees.firstOrNull { it.isMain }
    val linkedWorktrees = existingWorktrees.filterNot { it.isMain }
    val trimmedWorktree = worktree.trim()
    val worktreeHint = remember(worktree, worktreeResult) {
        describeWorktreePreview(worktree, worktreeResult)
    }

    val canLaunch = selectedPreset != null && !state.loadingPresets && !state.spawning

    MuxSheetFrame(
        onDismiss = model::closeSpawn,
        title = stringResource(R.string.new_tab_title),
        subtitle = currentProject?.displayName() ?: projectId,
        footer = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ErrorPanel(state.spawnError)
                Button(
                    onClick = {
                        val preset = selectedPreset ?: return@Button
                        val wt = trimmedWorktree.ifEmpty { null }
                        if (surface == NewTabSurface.CHAT) {
                            model.spawnChat(
                                preset = preset,
                                initialPrompt = initialPrompt.trim().ifEmpty { null },
                                worktree = wt,
                            )
                        } else {
                            model.spawn(preset = preset, worktree = wt)
                        }
                    },
                    enabled = canLaunch,
                    shape = Square,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.accent,
                        contentColor = colors.onAccent,
                        disabledContainerColor = colors.bg2,
                        disabledContentColor = colors.fg2,
                    ),
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                ) {
                    if (state.spawning) {
                        SquareStepIndicator(color = colors.onAccent)
                        Spacer(Modifier.width(10.dp))
                        Text(if (trimmedWorktree.isNotEmpty()) "正在准备 worktree 并启动…" else "正在创建会话…")
                    } else {
                        Icon(Icons.Outlined.PlayArrow, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            buildString {
                                append(if (surface == NewTabSurface.CHAT) "创建对话" else "启动终端")
                                selectedPreset?.let { append(" · ${it.label}") }
                            },
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        },
    ) {
        Column(
            Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (projects.size > 1) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("目标工作区", style = MaterialTheme.typography.labelSmall, color = colors.fg2)
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        projects.forEach { proj ->
                            MuxChip(
                                label = proj.displayName(),
                                selected = proj.id == projectId,
                                leadingIcon = Icons.Outlined.Folder,
                                onClick = { if (proj.id != projectId) model.loadPresets(proj.id) },
                            )
                        }
                    }
                }
            }

            MuxSegmentedSwitch(
                options = listOf(
                    NewTabSurface.CHAT to stringResource(R.string.surface_chat),
                    NewTabSurface.CLI to stringResource(R.string.surface_cli),
                ),
                selected = surface,
                onSelect = { surface = it },
                modifier = Modifier.fillMaxWidth(),
            )

            // Agent preset selector
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MuxSectionHeading(
                    title = if (surface == NewTabSurface.CHAT) "选择对话 Agent (Pi RPC / ACP)" else "选择终端 / CLI Agent",
                    count = visiblePresets.size,
                )
                if (state.loadingPresets) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(colors.bg0, Square)
                            .border(BorderStroke(1.dp, colors.line), Square)
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SquareStepIndicator(color = colors.cobalt)
                        Text("正在读取主机预设与 Git worktree…", style = MaterialTheme.typography.bodySmall, color = colors.fg2)
                    }
                } else if (visiblePresets.isEmpty()) {
                    Text(
                        "当前主机未检测到支持原生对话模式的 Agent，请切换到命令行 (CLI) 模式。",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.fg2,
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        visiblePresets.chunked(2).forEach { pair ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                pair.forEach { preset ->
                                    AgentPresetSelectCard(
                                        preset = preset,
                                        surface = surface,
                                        selected = preset.id == selectedPreset?.id,
                                        onClick = { selectedPresetId = preset.id },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                if (pair.size == 1) Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }

            // Git Worktree section
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Icon(Icons.Outlined.AccountTree, null, tint = colors.fg2, modifier = Modifier.size(15.dp))
                        Text("Git Worktree（可选）", style = MaterialTheme.typography.labelSmall, color = colors.fg1)
                    }
                    Text(
                        if (worktreeResult != null && !worktreeResult.isGitRepo) "非 Git 仓库" else "独立分支目录",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.fg2,
                        fontFamily = MonoFamily,
                    )
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .background(colors.bg0, Square)
                        .border(BorderStroke(1.dp, if (trimmedWorktree.isNotEmpty()) colors.cobalt else colors.controlLine), Square)
                        .padding(start = 10.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(Modifier.weight(1f).padding(vertical = 8.dp), contentAlignment = Alignment.CenterStart) {
                        if (worktree.isEmpty()) {
                            Text(
                                "例如 feat/login（不存在自动创建）",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.fg2,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = worktree,
                            onValueChange = { worktree = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodySmall.copy(
                                color = colors.fg0,
                                fontFamily = MonoFamily,
                            ),
                            cursorBrush = SolidColor(colors.cobalt),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (worktree.isNotEmpty()) {
                        IconButton(onClick = { worktree = "" }, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Outlined.Close, contentDescription = "清空 worktree", tint = colors.fg2, modifier = Modifier.size(16.dp))
                        }
                    }
                }
                if (worktreeResult?.isGitRepo == true && existingWorktrees.isNotEmpty()) {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        MuxChip(
                            label = buildString {
                                append("主目录")
                                mainWorktree?.branch?.takeIf { it.isNotBlank() }?.let { append(" ($it)") }
                            },
                            selected = trimmedWorktree.isEmpty(),
                            mono = true,
                            onClick = { worktree = "" },
                        )
                        linkedWorktrees.forEach { wt ->
                            val value = wt.branch?.takeIf { it.isNotBlank() } ?: wt.path
                            val isSelected = trimmedWorktree == value || trimmedWorktree == wt.path
                            MuxChip(
                                label = wt.name,
                                selected = isSelected,
                                mono = true,
                                onClick = { worktree = value },
                            )
                        }
                    }
                }
                Text(
                    worktreeHint.text,
                    style = MaterialTheme.typography.labelSmall,
                    color = when (worktreeHint.tone) {
                        WorktreeHintTone.CREATE -> colors.cobalt
                        WorktreeHintTone.REUSE -> colors.green
                        WorktreeHintTone.WARNING -> colors.warningFg
                        WorktreeHintTone.NEUTRAL -> colors.fg2
                    },
                )
            }

            if (surface == NewTabSurface.CHAT) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("首条指令（可选）", style = MaterialTheme.typography.labelSmall, color = colors.fg1)
                    BasicTextField(
                        value = initialPrompt,
                        onValueChange = { initialPrompt = it },
                        maxLines = 4,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.fg0),
                        cursorBrush = SolidColor(colors.cobalt),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .background(colors.bg0, Square)
                            .border(BorderStroke(1.dp, colors.controlLine), Square)
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        decorationBox = { inner ->
                            if (initialPrompt.isEmpty()) {
                                Text(
                                    stringResource(R.string.initial_prompt_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.fg2,
                                )
                            }
                            inner()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun AgentPresetSelectCard(
    preset: AgentPreset,
    surface: NewTabSurface,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MuxTheme.colors
    val driverTag = when {
        preset.agentType == AgentType.SHELL || preset.id == "shell" -> "Shell"
        surface == NewTabSurface.CLI -> "CLI"
        preset.agentType == AgentType.PI || preset.agentType == AgentType.PIE -> "Pi RPC"
        else -> "ACP"
    }
    Surface(
        shape = Square,
        color = if (selected) colors.accentBg else colors.bg0,
        border = BorderStroke(if (selected) 1.5.dp else 1.dp, if (selected) colors.cobalt else colors.controlLine),
        modifier = modifier
            .heightIn(min = 66.dp)
            .semantics { this.selected = selected }
            .clickable(role = Role.RadioButton, onClick = onClick),
    ) {
        Column(Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (selected) {
                        Icon(Icons.Outlined.Check, null, tint = colors.cobalt, modifier = Modifier.size(15.dp))
                    }
                    Text(
                        preset.label,
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.fg0,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box(
                    Modifier
                        .background(if (selected) colors.cobalt else colors.bg2, Square)
                        .border(BorderStroke(1.dp, if (selected) colors.cobalt else colors.line), Square)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(
                        driverTag,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selected) colors.onAccent else colors.fg1,
                        fontFamily = MonoFamily,
                    )
                }
            }
            Text(
                preset.program,
                style = MaterialTheme.typography.labelSmall,
                color = colors.fg2,
                fontFamily = MonoFamily,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
