package com.muxlane.android

import muxlane.chat.ApprovalSource
import muxlane.chat.ChatSessionMeta
import muxlane.chat.ChatSessionSummary
import muxlane.chat.PendingApproval
import muxlane.chat.SessionDriverMode
import muxlane.protocol.AgentInstance
import muxlane.protocol.AgentPreset
import muxlane.protocol.AgentStatus
import muxlane.protocol.AgentType
import muxlane.protocol.Project
import muxlane.protocol.Snapshot
import muxlane.protocol.WorktreeInfo
import muxlane.protocol.WorktreeListResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileArchitectureTest {
    @Test
    fun tabHelpersManageOpenCloseAndSteppingCleanly() {
        val t1 = appendOrFocusTab(emptyList(), "a1")
        val t2 = appendOrFocusTab(t1, "a2")
        val t3 = appendOrFocusTab(t2, "a3")
        assertEquals(listOf("a1", "a2", "a3"), t3)
        assertEquals(t3, appendOrFocusTab(t3, "a2"))

        assertEquals("a2", stepTabInOrder(t3, "a1", 1))
        assertEquals("a1", stepTabInOrder(t3, "a2", -1))
        assertNull(stepTabInOrder(t3, "a1", -1))
        assertNull(stepTabInOrder(t3, "a3", 1))

        val (afterCloseMid, nextMid) = removeTabAndNextSelection(t3, "a2", "a2")
        assertEquals(listOf("a1", "a3"), afterCloseMid)
        assertEquals("a3", nextMid)

        val (afterCloseInactive, sameActive) = removeTabAndNextSelection(t3, "a1", "a3")
        assertEquals(listOf("a2", "a3"), afterCloseInactive)
        assertEquals("a3", sameActive)

        val (afterCloseLast, nextLast) = removeTabAndNextSelection(listOf("a1"), "a1", "a1")
        assertTrue(afterCloseLast.isEmpty())
        assertNull(nextLast)
    }

    @Test
    fun buildSessionTabSummariesGroupsByNeedsYouWorkingAndOther() {
        val snapshot = Snapshot(
            projects = listOf(Project(id = "p1", name = "muxlane", path = "/repo/muxlane", branch = "main")),
            agents = listOf(
                AgentInstance(id = "a1", project = "p1", agentType = AgentType.PI, title = "Pi Worker", status = AgentStatus.WORKING, worktree = "feat/ui"),
                AgentInstance(id = "a2", project = "p1", agentType = AgentType.OPENCODE, title = "OpenCode Fix", status = AgentStatus.IDLE),
                AgentInstance(id = "a3", project = "p1", agentType = AgentType.QWEN, title = "Qwen Docs", status = AgentStatus.DONE),
            ),
        )
        val chatSessions = mapOf(
            "a1" to ChatSessionSummary(agent = "a1", meta = ChatSessionMeta(driver = SessionDriverMode.PI_RPC, isStreaming = true)),
            "a2" to ChatSessionSummary(agent = "a2", meta = ChatSessionMeta(driver = SessionDriverMode.ACP), pendingApprovals = 1),
        )
        val approvals = listOf(
            PendingApproval(
                id = "apr1",
                agent = "a2",
                source = ApprovalSource.ACP_PERMISSION,
                method = "permission",
                title = "Allow bash",
            ),
        )

        val tabs = buildSessionTabSummaries(
            openTabs = listOf("a1", "a2", "a3", "missing"),
            snapshot = snapshot,
            chatSessions = chatSessions,
            globalApprovals = approvals,
        )
        assertEquals(3, tabs.size)
        assertEquals(TabPriorityGroup.WORKING, tabs[0].group)
        assertEquals("feat/ui", tabs[0].worktree)
        assertEquals(TabPriorityGroup.NEEDS_YOU, tabs[1].group)
        assertEquals(1, tabs[1].pendingApprovalsCount)
        assertEquals(TabPriorityGroup.OTHER, tabs[2].group)
    }

    @Test
    fun buildAgentListProjectionSeparatesActiveAndFoldableIdleAndGroupsByDriver() {
        val snapshot = Snapshot(
            projects = listOf(
                Project(id = "p1", name = "core", path = "/repo/core", branch = "main"),
                Project(id = "p2", name = "app", path = "/repo/app", branch = "feat/ui"),
            ),
            agents = listOf(
                AgentInstance(id = "a1", project = "p1", agentType = AgentType.PI, title = "Pi Session", status = AgentStatus.BLOCKED),
                AgentInstance(id = "a2", project = "p2", agentType = AgentType.OPENCODE, title = "OpenCode", status = AgentStatus.WORKING),
                AgentInstance(id = "a3", project = "p2", agentType = AgentType.SHELL, title = "bash", status = AgentStatus.IDLE),
            ),
        )
        val chats = mapOf(
            "a1" to ChatSessionSummary(agent = "a1", meta = ChatSessionMeta(driver = SessionDriverMode.PI_RPC)),
            "a2" to ChatSessionSummary(agent = "a2", meta = ChatSessionMeta(driver = SessionDriverMode.ACP)),
        )

        val statusProj = buildAgentListProjection(
            snapshot = snapshot,
            chatSessions = chats,
            globalApprovals = emptyList(),
            groupBy = AgentGroupBy.STATUS,
            query = "",
            needsYouOnly = false,
        )
        assertEquals(2, statusProj.sections.size)
        assertEquals("needs_you", statusProj.sections[0].key)
        assertEquals("working", statusProj.sections[1].key)
        assertEquals(1, statusProj.idleRows.size)
        assertEquals("a3", statusProj.idleRows.first().agent.id)

        val workingOnly = buildAgentListProjection(
            snapshot = snapshot,
            chatSessions = chats,
            globalApprovals = emptyList(),
            groupBy = AgentGroupBy.STATUS,
            query = "",
            needsYouOnly = false,
            filterMode = SessionFilterMode.WORKING,
        )
        assertEquals(1, workingOnly.totalCount)
        assertEquals("a2", workingOnly.sections.first().rows.first().agent.id)

        val driverProj = buildAgentListProjection(
            snapshot = snapshot,
            chatSessions = chats,
            globalApprovals = emptyList(),
            groupBy = AgentGroupBy.DRIVER,
            query = "pi",
            needsYouOnly = false,
        )
        assertEquals(1, driverProj.totalCount)
        assertEquals("Pi · 对话", driverProj.sections.first().title)
    }

    @Test
    fun isChatOnlySessionMatchesDesktopTmuxRule() {
        val chatAgent = AgentInstance(id = "a1", project = "p1", agentType = AgentType.PIE, title = "Pie", tmuxSession = null)
        val ptyAgent = AgentInstance(id = "a2", project = "p1", agentType = AgentType.PIE, title = "Pie CLI", tmuxSession = "muxlane-a2")
        assertTrue(isChatOnlySession(chatAgent))
        assertFalse(isChatOnlySession(ptyAgent))
    }

    @Test
    fun orderAgentPresetsPutsPiAndGenericAcpFirstAndSeparatesShell() {
        val presets = listOf(
            AgentPreset(id = "shell", label = "Shell", agentType = AgentType.SHELL, program = "/bin/zsh"),
            AgentPreset(id = "claude", label = "Claude", agentType = AgentType.CLAUDE, program = "claude"),
            AgentPreset(id = "opencode", label = "OpenCode", agentType = AgentType.OPENCODE, program = "opencode"),
            AgentPreset(id = "pi", label = "Pi", agentType = AgentType.PI, program = "pi"),
        )
        val (agents, shell) = orderAgentPresetsPiFirst(presets)
        assertEquals("shell", shell?.id)
        assertEquals(listOf("pi", "opencode", "claude"), agents.map { it.id })
    }

    @Test
    fun emptyProjectsDefaultToCollapsedUnlessOverriddenOrSearching() {
        assertTrue(isProjectCollapsedByDefault("p_empty", 0, emptyMap(), searching = false))
        assertFalse(isProjectCollapsedByDefault("p_active", 2, emptyMap(), searching = false))
        assertFalse(isProjectCollapsedByDefault("p_empty", 0, mapOf("p_empty" to false), searching = false))
        assertTrue(isProjectCollapsedByDefault("p_active", 2, mapOf("p_active" to true), searching = false))
        assertFalse(isProjectCollapsedByDefault("p_empty", 0, mapOf("p_empty" to true), searching = true))
        assertFalse(UiState().emptyProjectsExpanded)
    }

    @Test
    fun searchFiltersMatchAgentWorktreeNamesAndWorkingFilter() {
        val projects = listOf(Project(id = "p1", name = "muxlane", path = "/repo/muxlane", branch = "main"))
        val agents = listOf(
            AgentInstance(
                id = "a1",
                project = "p1",
                agentType = AgentType.PI,
                title = "Pi",
                status = AgentStatus.WORKING,
                worktree = "feat/login",
                workdir = "/repo/muxlane/.muxlane-worktrees/feat/login",
            ),
            AgentInstance(
                id = "a2",
                project = "p1",
                agentType = AgentType.SHELL,
                title = "Shell",
                status = AgentStatus.IDLE,
            ),
        )
        val (filteredProjects, filteredAgents) = filterProjectsAndAgents(
            projects = projects,
            agents = agents,
            query = "feat/login",
            needsYouOnly = false,
            approvals = emptyList(),
        )
        assertEquals(1, filteredProjects.size)
        assertEquals(listOf("a1"), filteredAgents["p1"]?.map { it.id })

        val (_, workingOnly) = filterProjectsAndAgents(
            projects = projects,
            agents = agents,
            query = "",
            needsYouOnly = false,
            approvals = emptyList(),
            filterMode = SessionFilterMode.WORKING,
        )
        assertEquals(listOf("a1"), workingOnly["p1"]?.map { it.id })
    }

    @Test
    fun worktreePreviewHintDistinguishesMainReuseCreateAndNonGit() {
        val gitResult = WorktreeListResult(
            isGitRepo = true,
            worktrees = listOf(
                WorktreeInfo(path = "/repo", branch = "main", name = "main", isMain = true),
                WorktreeInfo(path = "/repo/.muxlane-worktrees/feat/auth", branch = "feat/auth", name = "feat/auth", managed = true),
            ),
        )
        assertEquals(WorktreeHintTone.NEUTRAL, describeWorktreePreview("", gitResult).tone)
        assertEquals(WorktreeHintTone.REUSE, describeWorktreePreview("feat/auth", gitResult).tone)
        assertEquals(WorktreeHintTone.CREATE, describeWorktreePreview("feat/payments", gitResult).tone)
        assertEquals(WorktreeHintTone.REUSE, describeWorktreePreview("~/custom/dir", gitResult).tone)

        val nonGit = WorktreeListResult(isGitRepo = false)
        assertEquals(WorktreeHintTone.NEUTRAL, describeWorktreePreview("", nonGit).tone)
        assertEquals(WorktreeHintTone.WARNING, describeWorktreePreview("feat/x", nonGit).tone)
    }

    @Test
    fun themeAndBrowseEnumKeysRoundTripSafely() {
        assertEquals(AppThemeMode.DARK, AppThemeMode.fromKey("dark"))
        assertEquals(AppThemeMode.SYSTEM, AppThemeMode.fromKey("unknown"))
        assertEquals(TerminalThemeMode.DARK, TerminalThemeMode.fromKey("dark"))
        assertEquals(TerminalThemeMode.MATCH_APP, TerminalThemeMode.fromKey(null))
        assertEquals(WorkspaceBrowseMode.FLAT, WorkspaceBrowseMode.fromKey("flat"))
        assertEquals(WorkspaceBrowseMode.TREE, WorkspaceBrowseMode.fromKey("invalid"))
    }
}
