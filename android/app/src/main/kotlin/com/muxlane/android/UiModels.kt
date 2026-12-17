package com.muxlane.android

import androidx.annotation.StringRes
import muxlane.chat.ChatSessionSummary
import muxlane.chat.PendingApproval
import muxlane.chat.SessionDriverMode
import muxlane.protocol.AgentInstance
import muxlane.protocol.AgentPreset
import muxlane.protocol.AgentStatus
import muxlane.protocol.AgentType
import muxlane.protocol.Project
import muxlane.protocol.Snapshot
import muxlane.protocol.WorktreeListResult

enum class AppThemeMode(val storageKey: String) {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark"),
    ;

    companion object {
        fun fromKey(raw: String?): AppThemeMode =
            entries.firstOrNull { it.storageKey == raw } ?: SYSTEM
    }
}

enum class TerminalThemeMode(val storageKey: String) {
    MATCH_APP("match_app"),
    LIGHT("light"),
    DARK("dark"),
    ;

    companion object {
        fun fromKey(raw: String?): TerminalThemeMode =
            entries.firstOrNull { it.storageKey == raw } ?: MATCH_APP
    }
}

enum class WorkspaceBrowseMode(val storageKey: String) {
    TREE("tree"),
    FLAT("flat"),
    ;

    companion object {
        fun fromKey(raw: String?): WorkspaceBrowseMode =
            entries.firstOrNull { it.storageKey == raw } ?: TREE
    }
}

enum class SessionFilterMode {
    ALL,
    NEEDS_YOU,
    WORKING,
}

enum class AgentGroupBy {
    STATUS,
    PROJECT,
    DRIVER,
}

enum class NewTabSurface {
    CHAT,
    CLI,
}

enum class TabPriorityGroup {
    NEEDS_YOU,
    WORKING,
    OTHER,
}

enum class ToastLevel {
    INFO,
    SUCCESS,
    ERROR,
}

data class ToastMessage(
    val id: Long,
    val text: String,
    val level: ToastLevel = ToastLevel.INFO,
)

data class SessionTabSummary(
    val agentId: String,
    val title: String,
    val projectId: String,
    val projectName: String,
    val worktree: String?,
    val agentType: AgentType,
    val status: AgentStatus,
    val isChatCapable: Boolean,
    val driverMode: SessionDriverMode,
    val pendingApprovalsCount: Int,
    val isStreaming: Boolean,
    val statusSince: Long,
    val seen: Boolean,
    val group: TabPriorityGroup,
)

data class AgentListRowModel(
    val agent: AgentInstance,
    val projectName: String,
    val projectBranch: String?,
    val isChatCapable: Boolean,
    val driverLabel: String,
    val pendingApprovalsCount: Int,
    val isStreaming: Boolean,
    val needsYou: Boolean,
)

data class AgentListSectionModel(
    val key: String,
    val title: String,
    val rows: List<AgentListRowModel>,
)

data class AgentListProjection(
    val sections: List<AgentListSectionModel>,
    val idleRows: List<AgentListRowModel>,
    val totalCount: Int,
    val needsYouCount: Int,
    val workingCount: Int,
)

data class QuickCommandItem(
    val id: String,
    val label: String,
    val command: String,
    val forChat: Boolean,
    val forTerminal: Boolean,
)

enum class WorktreeHintTone {
    NEUTRAL,
    REUSE,
    CREATE,
    WARNING,
}

data class WorktreePreviewHint(
    val text: String,
    val tone: WorktreeHintTone,
)

internal fun defaultQuickCommands(): List<QuickCommandItem> = listOf(
    QuickCommandItem("status", "Git Status", "git status -sb\r", forChat = false, forTerminal = true),
    QuickCommandItem("diff", "Git Diff", "git diff --stat\r", forChat = false, forTerminal = true),
    QuickCommandItem("log", "最近提交", "git log -n 8 --oneline\r", forChat = false, forTerminal = true),
    QuickCommandItem("worktrees", "查看 Worktree", "git worktree list\r", forChat = false, forTerminal = true),
    QuickCommandItem("compact", "压缩上下文", "/compact", forChat = true, forTerminal = false),
    QuickCommandItem("clear", "清空对话", "/clear", forChat = true, forTerminal = false),
    QuickCommandItem("plan", "列出执行计划", "请先输出下一步最小验证计划，确认后再修改文件。", forChat = true, forTerminal = false),
    QuickCommandItem("review", "自查当前改动", "请检查当前工作区改动，指出潜在 bug、边界条件和遗漏测试。", forChat = true, forTerminal = false),
)

internal fun describeWorktreePreview(
    rawInput: String,
    worktreeResult: WorktreeListResult?,
): WorktreePreviewHint {
    val trimmed = rawInput.trim()
    if (worktreeResult != null && !worktreeResult.isGitRepo) {
        return if (trimmed.isEmpty()) {
            WorktreePreviewHint("当前目录非 Git 仓库，将直接使用项目目录", WorktreeHintTone.NEUTRAL)
        } else {
            WorktreePreviewHint("当前目录非 Git 仓库，填写 worktree 可能会创建失败", WorktreeHintTone.WARNING)
        }
    }
    if (trimmed.isEmpty()) {
        val mainBranch = worktreeResult?.worktrees?.firstOrNull { it.isMain }?.branch
        val label = if (!mainBranch.isNullOrBlank()) "将使用主工作目录 ($mainBranch)" else "留空将使用项目主目录"
        return WorktreePreviewHint(label, WorktreeHintTone.NEUTRAL)
    }
    val existing = worktreeResult?.worktrees?.firstOrNull { wt ->
        wt.branch == trimmed || wt.name == trimmed || wt.path == trimmed
    }
    if (existing != null) {
        return WorktreePreviewHint("将复用现有 worktree：${existing.name}", WorktreeHintTone.REUSE)
    }
    val looksLikePath = trimmed.startsWith("/") || trimmed.startsWith("~/") || trimmed.startsWith("./") || trimmed.startsWith("../")
    if (looksLikePath) {
        return WorktreePreviewHint("将直接使用指定目录：$trimmed", WorktreeHintTone.REUSE)
    }
    return WorktreePreviewHint("将在 .muxlane-worktrees/$trimmed 自动创建并切换", WorktreeHintTone.CREATE)
}

internal fun appendOrFocusTab(openTabs: List<String>, agentId: String): List<String> {
    if (agentId in openTabs) return openTabs
    return openTabs + agentId
}

internal fun removeTabAndNextSelection(
    openTabs: List<String>,
    closingId: String,
    currentSelected: String?,
): Pair<List<String>, String?> {
    val index = openTabs.indexOf(closingId)
    val nextTabs = openTabs.filterNot { it == closingId }
    val nextSelected = when {
        currentSelected != closingId -> currentSelected?.takeIf { it in nextTabs }
        nextTabs.isEmpty() -> null
        index < 0 -> nextTabs.lastOrNull()
        index < nextTabs.size -> nextTabs[index]
        else -> nextTabs.lastOrNull()
    }
    return nextTabs to nextSelected
}

internal fun stepTabInOrder(openTabs: List<String>, currentSelected: String?, delta: Int): String? {
    if (openTabs.size <= 1) return currentSelected
    val currentIdx = openTabs.indexOf(currentSelected).takeIf { it >= 0 } ?: 0
    val targetIdx = currentIdx + delta
    if (targetIdx !in openTabs.indices) return null
    return openTabs[targetIdx]
}

internal fun pruneStaleTabs(openTabs: List<String>, agents: List<AgentInstance>): List<String> {
    val validIds = agents.map { it.id }.toSet()
    return openTabs.filter { it in validIds }
}

internal fun isChatOnlySession(agent: AgentInstance?): Boolean =
    agent != null && agent.tmuxSession.isNullOrBlank()

internal fun buildSessionTabSummaries(
    openTabs: List<String>,
    snapshot: Snapshot?,
    chatSessions: Map<String, ChatSessionSummary>,
    globalApprovals: List<PendingApproval>,
): List<SessionTabSummary> {
    val agentsById = snapshot?.agents?.associateBy { it.id }.orEmpty()
    val projectsById = snapshot?.projects?.associateBy { it.id }.orEmpty()
    return openTabs.mapNotNull { id ->
        val agent = agentsById[id] ?: return@mapNotNull null
        val summary = chatSessions[id]
        val chatOnly = isChatOnlySession(agent)
        val approvalsForAgent = maxOf(
            summary?.pendingApprovals ?: 0,
            globalApprovals.count { it.agent == id },
        )
        val project = projectsById[agent.project]
        val isStreaming = summary?.meta?.isStreaming == true
        val needsYou = agent.status == AgentStatus.BLOCKED || approvalsForAgent > 0
        val working = agent.status == AgentStatus.WORKING || isStreaming
        val group = when {
            needsYou || agent.status == AgentStatus.FAILED -> TabPriorityGroup.NEEDS_YOU
            working -> TabPriorityGroup.WORKING
            else -> TabPriorityGroup.OTHER
        }
        SessionTabSummary(
            agentId = id,
            title = agent.title,
            projectId = agent.project,
            projectName = project?.displayName() ?: agent.project,
            worktree = agent.worktree,
            agentType = agent.agentType,
            status = agent.status,
            isChatCapable = chatOnly,
            driverMode = if (chatOnly) {
                summary?.meta?.driver ?: SessionDriverMode.PI_RPC
            } else {
                SessionDriverMode.TERMINAL_PTY
            },
            pendingApprovalsCount = approvalsForAgent,
            isStreaming = isStreaming,
            statusSince = agent.statusSince,
            seen = agent.seen,
            group = group,
        )
    }
}

internal fun buildAgentListProjection(
    snapshot: Snapshot?,
    chatSessions: Map<String, ChatSessionSummary>,
    globalApprovals: List<PendingApproval>,
    groupBy: AgentGroupBy,
    query: String,
    needsYouOnly: Boolean,
    filterMode: SessionFilterMode = if (needsYouOnly) SessionFilterMode.NEEDS_YOU else SessionFilterMode.ALL,
): AgentListProjection {
    val projectsById = snapshot?.projects?.associateBy { it.id }.orEmpty()
    val needle = query.trim().lowercase()
    val allRows = snapshot?.agents.orEmpty().map { agent ->
        val project = projectsById[agent.project]
        val chat = chatSessions[agent.id]
        val chatOnly = isChatOnlySession(agent)
        val approvalsCount = maxOf(
            chat?.pendingApprovals ?: 0,
            globalApprovals.count { it.agent == agent.id },
        )
        val needsYou = agent.status == AgentStatus.BLOCKED || approvalsCount > 0 || agent.status == AgentStatus.FAILED
        AgentListRowModel(
            agent = agent,
            projectName = project?.displayName() ?: agent.project,
            projectBranch = project?.branch,
            isChatCapable = chatOnly,
            driverLabel = driverBadgeLabel(
                agent.agentType,
                if (chatOnly) chat?.meta?.driver ?: SessionDriverMode.PI_RPC else SessionDriverMode.TERMINAL_PTY,
            ),
            pendingApprovalsCount = approvalsCount,
            isStreaming = chat?.meta?.isStreaming == true,
            needsYou = needsYou,
        )
    }
    val needsYouTotal = allRows.count { it.needsYou }
    val workingTotal = allRows.count { !it.needsYou && (it.agent.status == AgentStatus.WORKING || it.isStreaming) }

    val filtered = allRows.filter { row ->
        val matchesFilter = when (filterMode) {
            SessionFilterMode.ALL -> true
            SessionFilterMode.NEEDS_YOU -> row.needsYou || !row.agent.seen
            SessionFilterMode.WORKING -> row.agent.status == AgentStatus.WORKING || row.isStreaming
        }
        val matchesQuery = needle.isEmpty() ||
            row.agent.title.lowercase().contains(needle) ||
            row.projectName.lowercase().contains(needle) ||
            row.driverLabel.lowercase().contains(needle) ||
            (row.agent.worktree?.lowercase()?.contains(needle) == true)
        matchesFilter && matchesQuery
    }.sortedWith(
        compareBy<AgentListRowModel>(
            { if (it.needsYou) 0 else 1 },
            { statusPriority(it.agent.status) },
            { -it.agent.statusSince },
        ),
    )

    if (groupBy == AgentGroupBy.STATUS && filterMode == SessionFilterMode.ALL && needle.isEmpty()) {
        val activeNeedYou = filtered.filter { it.needsYou }
        val activeWorking = filtered.filter { !it.needsYou && (it.agent.status == AgentStatus.WORKING || it.isStreaming) }
        val activeDone = filtered.filter { !it.needsYou && it.agent.status == AgentStatus.DONE && !it.isStreaming }
        val idle = filtered.filter {
            !it.needsYou &&
                it.agent.status != AgentStatus.WORKING &&
                !it.isStreaming &&
                it.agent.status != AgentStatus.DONE
        }
        val sections = buildList {
            if (activeNeedYou.isNotEmpty()) add(AgentListSectionModel("needs_you", "需要你确认", activeNeedYou))
            if (activeWorking.isNotEmpty()) add(AgentListSectionModel("working", "进行中", activeWorking))
            if (activeDone.isNotEmpty()) add(AgentListSectionModel("done", "最近完成", activeDone))
        }
        return AgentListProjection(
            sections = sections,
            idleRows = idle,
            totalCount = filtered.size,
            needsYouCount = needsYouTotal,
            workingCount = workingTotal,
        )
    }

    val grouped = when (groupBy) {
        AgentGroupBy.STATUS -> filtered.groupBy {
            when {
                it.needsYou -> "needs_you" to "需要你确认"
                it.agent.status == AgentStatus.WORKING || it.isStreaming -> "working" to "进行中"
                it.agent.status == AgentStatus.DONE -> "done" to "已完成"
                else -> "idle" to "空闲"
            }
        }
        AgentGroupBy.PROJECT -> filtered.groupBy { row ->
            row.agent.project to row.projectName
        }
        AgentGroupBy.DRIVER -> filtered.groupBy { row ->
            row.driverLabel to row.driverLabel
        }
    }
    val sections = grouped.entries.map { (keyPair, rows) ->
        AgentListSectionModel(key = keyPair.first, title = keyPair.second, rows = rows)
    }
    return AgentListProjection(
        sections = sections,
        idleRows = emptyList(),
        totalCount = filtered.size,
        needsYouCount = needsYouTotal,
        workingCount = workingTotal,
    )
}

internal fun filterProjectsAndAgents(
    projects: List<Project>,
    agents: List<AgentInstance>,
    query: String,
    needsYouOnly: Boolean,
    approvals: List<PendingApproval>,
    filterMode: SessionFilterMode = if (needsYouOnly) SessionFilterMode.NEEDS_YOU else SessionFilterMode.ALL,
    chatSessions: Map<String, ChatSessionSummary> = emptyMap(),
): Pair<List<Project>, Map<String, List<AgentInstance>>> {
    val needle = query.trim().lowercase()
    val grouped = agents.groupBy { it.project }
    val resultProjects = ArrayList<Project>()
    val resultAgents = LinkedHashMap<String, List<AgentInstance>>()

    for (project in projects) {
        val projectMatches = needle.isEmpty() ||
            project.displayName().lowercase().contains(needle) ||
            project.path.lowercase().contains(needle) ||
            (project.branch?.lowercase()?.contains(needle) == true)
        val candidates = grouped[project.id].orEmpty()
        val matchingAgents = candidates.filter { agent ->
            val hasApproval = approvals.any { it.agent == agent.id }
            val isStreaming = chatSessions[agent.id]?.meta?.isStreaming == true
            val matchesFilter = when (filterMode) {
                SessionFilterMode.ALL -> true
                SessionFilterMode.NEEDS_YOU ->
                    agent.status == AgentStatus.BLOCKED ||
                        agent.status == AgentStatus.FAILED ||
                        hasApproval ||
                        !agent.seen
                SessionFilterMode.WORKING ->
                    agent.status == AgentStatus.WORKING || isStreaming
            }
            val matchesText = projectMatches ||
                agent.title.lowercase().contains(needle) ||
                agent.agentType.name.lowercase().contains(needle) ||
                (agent.worktree?.lowercase()?.contains(needle) == true)
            matchesFilter && matchesText
        }.sortedWith(compareBy({ statusPriority(it.status) }, { -it.statusSince }))

        if (matchingAgents.isNotEmpty() || (filterMode == SessionFilterMode.ALL && projectMatches)) {
            resultProjects.add(project)
            resultAgents[project.id] = matchingAgents
        }
    }
    return resultProjects to resultAgents
}

internal fun orderAgentPresetsPiFirst(presets: List<AgentPreset>): Pair<List<AgentPreset>, AgentPreset?> {
    val shell = presets.firstOrNull { it.agentType == AgentType.SHELL || it.id == "shell" }
    val agents = presets
        .filter { it.agentType != AgentType.SHELL && it.id != "shell" }
        .sortedWith(
            compareBy<AgentPreset> { presetPriority(it.agentType) }
                .thenBy { it.label.lowercase() },
        )
    return agents to shell
}

private fun presetPriority(type: AgentType): Int = when (type) {
    AgentType.PI, AgentType.PIE -> 0
    AgentType.OPENCODE -> 1
    AgentType.QWEN -> 2
    AgentType.KIMI -> 3
    AgentType.AGY -> 4
    AgentType.GEMINI -> 5
    AgentType.CODEX -> 6
    AgentType.CLAUDE -> 8
    else -> 7
}

internal fun driverBadgeLabel(agentType: AgentType, driver: SessionDriverMode?): String {
    val base = when (agentType) {
        AgentType.PI -> "Pi"
        AgentType.PIE -> "Pie"
        AgentType.OPENCODE -> "OpenCode"
        AgentType.QWEN -> "Qwen"
        AgentType.KIMI -> "Kimi"
        AgentType.AGY -> "AGY"
        AgentType.GEMINI -> "Gemini"
        AgentType.CODEX -> "Codex"
        AgentType.CLAUDE -> "Claude"
        AgentType.SHELL -> "Shell"
        AgentType.UNKNOWN -> "Agent"
    }
    return when (driver) {
        SessionDriverMode.PI_RPC -> "$base · 对话"
        SessionDriverMode.ACP -> "$base · ACP"
        SessionDriverMode.TERMINAL_PTY, null -> "$base · CLI"
    }
}

internal fun Project.displayName(): String = name.ifBlank { path.substringAfterLast('/') }

internal fun formatRelativeAge(timestampSecs: Long, nowMs: Long): String {
    if (timestampSecs <= 0L) return ""
    val normalizedMs = if (timestampSecs > 10_000_000_000L) timestampSecs else timestampSecs * 1000L
    val diffSec = ((nowMs - normalizedMs) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 60L -> "刚刚"
        diffSec < 3600L -> "${diffSec / 60L}m"
        diffSec < 86400L -> "${diffSec / 3600L}h"
        else -> "${diffSec / 86400L}d"
    }
}

@StringRes
internal fun statusLabelRes(status: AgentStatus): Int = when (status) {
    AgentStatus.WORKING -> R.string.status_working
    AgentStatus.BLOCKED -> R.string.status_blocked
    AgentStatus.DONE -> R.string.status_done
    AgentStatus.FAILED -> R.string.status_failed
    else -> R.string.status_idle
}

internal fun statusPriority(status: AgentStatus): Int = when (status) {
    AgentStatus.BLOCKED -> 0
    AgentStatus.FAILED -> 1
    AgentStatus.WORKING -> 2
    AgentStatus.DONE -> 3
    else -> 4
}

internal fun isProjectCollapsedByDefault(
    projectId: String,
    sessionCount: Int,
    overrides: Map<String, Boolean>,
    searching: Boolean,
): Boolean {
    if (searching) return false
    return overrides[projectId] ?: (sessionCount == 0)
}
