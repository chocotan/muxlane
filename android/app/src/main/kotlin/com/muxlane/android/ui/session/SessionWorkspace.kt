package com.muxlane.android.ui.session

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.ViewSidebar
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.DriveFileRenameOutline
import androidx.compose.material.icons.outlined.FormatSize
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Tab
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.muxlane.android.MonoFamily
import com.muxlane.android.MuxTheme
import com.muxlane.android.MuxlaneViewModel
import com.muxlane.android.R
import com.muxlane.android.SessionPaneMode
import com.muxlane.android.SessionTabSummary
import com.muxlane.android.Square
import com.muxlane.android.TabularNumberFeature
import com.muxlane.android.ToastLevel
import com.muxlane.android.UiState
import com.muxlane.android.buildSessionTabSummaries
import com.muxlane.android.displayName
import com.muxlane.android.driverBadgeLabel
import com.muxlane.android.statusColor
import com.muxlane.android.ui.chat.ChatTimelinePane
import com.muxlane.android.ui.components.ErrorPanel
import com.muxlane.android.ui.components.SquareStepIndicator
import com.muxlane.android.ui.components.WorkingDotSpinner
import com.muxlane.android.ui.terminal.TerminalPane
import com.muxlane.android.ui.workspace.WorkspacesPane
import kotlinx.coroutines.launch
import muxlane.chat.SessionDriverMode
import muxlane.protocol.AgentStatus
import muxlane.protocol.AgentType

@Composable
internal fun SessionWorkspace(
    model: MuxlaneViewModel,
    state: UiState,
    wideSplitMode: Boolean,
    sidebarVisible: Boolean,
    onToggleSidebar: (() -> Unit)?,
    onOpenNewTab: (String?) -> Unit,
    onOpenDiagnostics: () -> Unit,
) {
    val colors = MuxTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val agentId = state.selectedAgent
    val tabSummaries = remember(state.openTabs, state.snapshot, state.chatSessions, state.globalApprovals) {
        buildSessionTabSummaries(
            openTabs = state.openTabs,
            snapshot = state.snapshot,
            chatSessions = state.chatSessions,
            globalApprovals = state.globalApprovals,
        )
    }

    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    var showTabsSheet by remember { mutableStateOf(false) }
    var showActivitySheet by remember { mutableStateOf(false) }
    var showDetailsSheet by remember { mutableStateOf(false) }
    var showQuickCommandsSheet by remember { mutableStateOf(false) }
    var showTextSizeSheet by remember { mutableStateOf(false) }
    var showSlashMenu by remember(agentId) { mutableStateOf(false) }

    if (!wideSplitMode) {
        BackHandler(enabled = drawerState.isOpen) {
            scope.launch { drawerState.close() }
        }
        BackHandler(enabled = !drawerState.isOpen && agentId != null) {
            model.closeAgent()
        }
    }

    if (agentId == null) {
        EmptySessionSplitPlaceholder(
            hasProjects = !state.snapshot?.projects.isNullOrEmpty(),
            connected = state.connected,
            openTabsCount = tabSummaries.size,
            onOpenFirstTab = { tabSummaries.lastOrNull()?.let { model.openAgent(it.agentId) } },
            onNewTab = { onOpenNewTab(state.snapshot?.projects?.firstOrNull()?.id) },
            onOpenDiagnostics = onOpenDiagnostics,
        )
        return
    }

    val agent = state.snapshot?.agents?.find { it.id == agentId }
    val project = state.snapshot?.projects?.find { it.id == agent?.project }
    val chatMeta = state.chatTimelines[agentId]?.meta ?: state.chatSessions[agentId]?.meta
    val isChatOnly = model.isChatOnlySession(agentId)
    val activePaneMode = if (isChatOnly) SessionPaneMode.CHAT else SessionPaneMode.TERMINAL
    val subagents = chatMeta?.subagents.orEmpty()
    val bgJobs = chatMeta?.backgroundJobs.orEmpty()
    val runningActivityCount = subagents.count { it.status == "running" || it.status == "queued" } +
        bgJobs.count { it.status == "running" }
    val totalActivityCount = subagents.size + bgJobs.size
    val otherApproval = state.globalApprovals.firstOrNull { it.agent != agentId }

    val workspaceContent: @Composable () -> Unit = {
        Column(Modifier.fillMaxSize().background(colors.bg1)) {
            SessionWorkspaceHeader(
                title = agent?.title ?: agentId,
                subtitle = buildString {
                    append(project?.displayName() ?: agent?.project.orEmpty())
                    agent?.worktree?.takeIf { it.isNotBlank() }?.let { wt ->
                        if (isNotEmpty()) append(" · ")
                        append(wt)
                    }
                    if (isNotEmpty()) append(" · ")
                    append(
                        driverBadgeLabel(
                            agent?.agentType ?: AgentType.UNKNOWN,
                            if (isChatOnly) chatMeta?.driver ?: SessionDriverMode.PI_RPC else SessionDriverMode.TERMINAL_PTY,
                        ),
                    )
                },
                isStreaming = chatMeta?.isStreaming == true,
                connected = state.connected,
                hasOtherAttention = otherApproval != null,
                openTabsCount = tabSummaries.size,
                wideSplitMode = wideSplitMode,
                sidebarVisible = sidebarVisible,
                sessionMode = activePaneMode,
                runningActivityCount = runningActivityCount,
                totalActivityCount = totalActivityCount,
                onToggleSidebar = onToggleSidebar,
                onOpenQuickDrawer = { scope.launch { drawerState.open() } },
                onOpenActivity = { showActivitySheet = true },
                onOpenDetails = { showDetailsSheet = true },
                onOpenTabsSheet = { showTabsSheet = true },
                onOpenNewTab = { onOpenNewTab(agent?.project ?: state.snapshot?.projects?.firstOrNull()?.id) },
                onRenameAgent = { agent?.let(model::requestRenameAgent) },
                onOpenQuickCommands = { showQuickCommandsSheet = true },
                onOpenTextSize = { showTextSizeSheet = true },
                onClaimSize = model::claimTerminalSize,
                onCopyTerminalScreen = {
                    val text = model.terminal.visibleScreenText()
                    if (text.isBlank()) {
                        model.showToast("当前屏幕为空", ToastLevel.INFO)
                    } else {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("terminal", text))
                        model.showToast("已复制当前终端屏幕内容", ToastLevel.SUCCESS)
                    }
                },
                onClearTerminal = model::clearTerminal,
                onOpenDiagnostics = onOpenDiagnostics,
                onCloseTab = { model.closeTab(agentId) },
                onDeleteAgent = { model.requestDelete(agentId) },
            )

            // Wide-screen horizontal square tab strip when multiple tabs are open
            if (wideSplitMode && tabSummaries.size > 1) {
                WideSessionTabBar(
                    tabs = tabSummaries,
                    activeAgentId = agentId,
                    onSelect = { model.openAgent(it.agentId) },
                    onClose = { model.closeTab(it.agentId) },
                )
            }

            state.error?.let { err ->
                Box(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                    ErrorPanel(
                        error = err,
                        onRetry = if (!state.connected) model::reconnect else null,
                        onDismiss = model::dismissError,
                    )
                }
            }

            if (otherApproval != null) {
                val otherAgentTitle = state.snapshot?.agents?.find { it.id == otherApproval.agent }?.title ?: otherApproval.agent
                Surface(
                    color = colors.accentBg,
                    border = BorderStroke(1.dp, colors.accentBorder),
                    shape = Square,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { model.openAgent(otherApproval.agent) },
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 42.dp)
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(Icons.Outlined.NotificationsActive, null, tint = colors.cobalt, modifier = Modifier.size(16.dp))
                        Text(
                            "$otherAgentTitle 等待回复 · 点击切换",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.fg0,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = colors.cobalt, modifier = Modifier.size(18.dp))
                    }
                }
            }

            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (activePaneMode == SessionPaneMode.CHAT) {
                    ChatTimelinePane(
                        model = model,
                        agentId = agentId,
                        state = state,
                        showSlashMenu = showSlashMenu,
                        onToggleSlash = { showSlashMenu = !showSlashMenu },
                        onDismissSlash = { showSlashMenu = false },
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    TerminalPane(
                        model = model,
                        agentId = agentId,
                        state = state,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }

    if (wideSplitMode) {
        workspaceContent()
    } else {
        // Gesture-safe ModalNavigationDrawer: drag-to-close when open, zero edge conflict with system back or terminal scroll when closed
        ModalNavigationDrawer(
            drawerState = drawerState,
            gesturesEnabled = drawerState.isOpen,
            scrimColor = colors.scrim,
            drawerContent = {
                ModalDrawerSheet(
                    drawerShape = Square,
                    drawerContainerColor = colors.bg0,
                    drawerContentColor = colors.fg0,
                    modifier = Modifier.widthIn(min = 296.dp, max = 332.dp).fillMaxHeight(),
                ) {
                    WorkspacesPane(
                        model = model,
                        state = state,
                        showSidebarChrome = true,
                        onOpenNewTab = { projId ->
                            scope.launch { drawerState.close() }
                            onOpenNewTab(projId)
                        },
                        onOpenDiagnostics = {
                            scope.launch { drawerState.close() }
                            onOpenDiagnostics()
                        },
                        onHideSidebar = { scope.launch { drawerState.close() } },
                        onAfterSelectAgent = { scope.launch { drawerState.close() } },
                    )
                }
            },
            content = workspaceContent,
        )
    }

    if (showActivitySheet) {
        SessionActivitySheet(
            subagents = subagents,
            bgJobs = bgJobs,
            onRunCommand = { cmd ->
                showActivitySheet = false
                model.sendChatPrompt(cmd, steer = false)
            },
            onDismiss = { showActivitySheet = false },
        )
    }

    if (showTabsSheet) {
        OpenTabsSheet(
            tabs = tabSummaries,
            activeAgentId = agentId,
            onSelect = { tab ->
                showTabsSheet = false
                model.openAgent(tab.agentId)
            },
            onCloseTab = { tab -> model.closeTab(tab.agentId) },
            onNewTab = {
                showTabsSheet = false
                onOpenNewTab(agent?.project ?: state.snapshot?.projects?.firstOrNull()?.id)
            },
            onDismiss = { showTabsSheet = false },
        )
    }

    if (showDetailsSheet) {
        SessionDetailsSheet(
            state = state,
            agent = agent,
            agentTitle = agent?.title ?: agentId,
            projectName = project?.displayName() ?: agent?.project.orEmpty(),
            projectPath = project?.path.orEmpty(),
            worktree = agent?.worktree,
            workdir = agent?.workdir,
            driverLabel = driverBadgeLabel(
                agent?.agentType ?: AgentType.UNKNOWN,
                if (isChatOnly) chatMeta?.driver ?: SessionDriverMode.PI_RPC else SessionDriverMode.TERMINAL_PTY,
            ),
            modelName = chatMeta?.currentModel?.let { "${it.name.ifBlank { it.id }} (${it.provider})" },
            thinkingLevel = chatMeta?.thinkingLevel,
            terminalDims = if (!isChatOnly) "${model.terminal.cols}×${model.terminal.rows}" else null,
            onCopyText = { label, value ->
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText(label, value))
                model.showToast("已复制$label", ToastLevel.SUCCESS)
            },
            onRename = {
                showDetailsSheet = false
                agent?.let(model::requestRenameAgent)
            },
            onOpenTextSize = {
                showDetailsSheet = false
                showTextSizeSheet = true
            },
            onDismiss = { showDetailsSheet = false },
        )
    }

    if (showQuickCommandsSheet) {
        QuickCommandsSheet(
            mode = activePaneMode,
            allCommands = state.quickCommands,
            onRun = { cmd ->
                showQuickCommandsSheet = false
                if (activePaneMode == SessionPaneMode.CHAT) {
                    model.sendChatPrompt(cmd.command, steer = false)
                } else {
                    model.sendInput(cmd.command)
                }
            },
            onAdd = { label, command ->
                model.addQuickCommand(
                    label = label,
                    command = command,
                    forChat = activePaneMode == SessionPaneMode.CHAT,
                    forTerminal = activePaneMode == SessionPaneMode.TERMINAL,
                )
            },
            onDelete = model::removeQuickCommand,
            onDismiss = { showQuickCommandsSheet = false },
        )
    }

    if (showTextSizeSheet) {
        SessionTextSizeSheet(
            mode = activePaneMode,
            chatScale = state.chatTextScale,
            terminalScale = state.terminalTextScale,
            onChatScaleChange = model::setChatTextScale,
            onTerminalScaleChange = model::setTerminalTextScale,
            onDismiss = { showTextSizeSheet = false },
        )
    }
}

@Composable
private fun WideSessionTabBar(
    tabs: List<SessionTabSummary>,
    activeAgentId: String,
    onSelect: (SessionTabSummary) -> Unit,
    onClose: (SessionTabSummary) -> Unit,
) {
    val colors = MuxTheme.colors
    Column(Modifier.fillMaxWidth().background(colors.bg0)) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEachIndexed { idx, tab ->
                if (idx > 0) Box(Modifier.width(1.dp).height(38.dp).background(colors.line))
                val active = tab.agentId == activeAgentId
                Row(
                    Modifier
                        .height(38.dp)
                        .background(if (active) colors.bg1 else colors.bg0, Square)
                        .clickable { onSelect(tab) }
                        .padding(start = 10.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (tab.status == AgentStatus.WORKING) {
                        WorkingDotSpinner(color = colors.cobalt)
                    } else {
                        Box(Modifier.size(6.dp).background(statusColor(tab.status, colors), Square))
                    }
                    Text(
                        tab.title,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (active) colors.fg0 else colors.fg2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 156.dp),
                    )
                    IconButton(onClick = { onClose(tab) }, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Outlined.Close, stringResource(R.string.close_tab), tint = colors.fg2, modifier = Modifier.size(14.dp))
                    }
                }
            }
        }
        HorizontalDivider(color = colors.line)
    }
}

@Composable
private fun EmptySessionSplitPlaceholder(
    hasProjects: Boolean,
    connected: Boolean,
    openTabsCount: Int,
    onOpenFirstTab: () -> Unit,
    onNewTab: () -> Unit,
    onOpenDiagnostics: () -> Unit,
) {
    val colors = MuxTheme.colors
    Column(
        Modifier.fillMaxSize().background(colors.bg1).padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(56.dp)
                .background(colors.bg0, Square)
                .border(BorderStroke(1.dp, colors.line), Square),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Outlined.Terminal, null, tint = colors.fg2, modifier = Modifier.size(28.dp))
        }
        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.no_open_tab_title), style = MaterialTheme.typography.titleMedium, color = colors.fg0)
        Spacer(Modifier.height(4.dp))
        Text(stringResource(R.string.no_open_tab_subtitle), style = MaterialTheme.typography.bodySmall, color = colors.fg2)
        Spacer(Modifier.height(18.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (openTabsCount > 0) {
                OutlinedButton(
                    onClick = onOpenFirstTab,
                    shape = Square,
                    border = BorderStroke(1.dp, colors.controlLine),
                    modifier = Modifier.heightIn(min = 44.dp),
                ) { Text("恢复会话 ($openTabsCount)", color = colors.fg0) }
            }
            if (hasProjects && connected) {
                Button(
                    onClick = onNewTab,
                    shape = Square,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.accent,
                        contentColor = colors.onAccent,
                    ),
                    modifier = Modifier.heightIn(min = 44.dp),
                ) {
                    Icon(Icons.Outlined.Add, null, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.new_tab_title))
                }
            } else {
                OutlinedButton(
                    onClick = onOpenDiagnostics,
                    shape = Square,
                    border = BorderStroke(1.dp, colors.controlLine),
                    modifier = Modifier.heightIn(min = 44.dp),
                ) { Text(stringResource(R.string.host_settings), color = colors.fg0) }
            }
        }
    }
}

@Composable
private fun SessionWorkspaceHeader(
    title: String,
    subtitle: String,
    isStreaming: Boolean,
    connected: Boolean,
    hasOtherAttention: Boolean,
    openTabsCount: Int,
    wideSplitMode: Boolean,
    sidebarVisible: Boolean,
    sessionMode: SessionPaneMode,
    runningActivityCount: Int,
    totalActivityCount: Int,
    onToggleSidebar: (() -> Unit)?,
    onOpenQuickDrawer: () -> Unit,
    onOpenActivity: () -> Unit,
    onOpenDetails: () -> Unit,
    onOpenTabsSheet: () -> Unit,
    onOpenNewTab: () -> Unit,
    onRenameAgent: () -> Unit,
    onOpenQuickCommands: () -> Unit,
    onOpenTextSize: () -> Unit,
    onClaimSize: () -> Unit,
    onCopyTerminalScreen: () -> Unit,
    onClearTerminal: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onCloseTab: () -> Unit,
    onDeleteAgent: () -> Unit,
) {
    val colors = MuxTheme.colors
    var moreExpanded by remember { mutableStateOf(false) }

    Surface(color = colors.bg1, contentColor = colors.fg0) {
        Column(Modifier.fillMaxWidth().statusBarsPadding()) {
            Row(
                Modifier.fillMaxWidth().height(54.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Box {
                    IconButton(
                        onClick = {
                            if (wideSplitMode && onToggleSidebar != null) {
                                onToggleSidebar()
                            } else {
                                onOpenQuickDrawer()
                            }
                        },
                        modifier = Modifier.size(44.dp),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Outlined.ViewSidebar,
                            contentDescription = if (wideSplitMode && sidebarVisible) "收起边栏" else "工作区侧栏",
                            tint = colors.fg1,
                            modifier = Modifier.size(21.dp),
                        )
                    }
                    if (hasOtherAttention) {
                        Box(
                            Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = 8.dp, end = 8.dp)
                                .size(7.dp)
                                .background(colors.yellow, Square),
                        )
                    }
                }

                Column(
                    Modifier
                        .weight(1f)
                        .clickable(onClick = onOpenDetails)
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            title,
                            style = MaterialTheme.typography.titleMedium,
                            color = colors.fg0,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (isStreaming) {
                            SquareStepIndicator(color = colors.cobalt, blockSize = 4.dp, gap = 2.dp, blockCount = 3)
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Box(Modifier.size(6.dp).background(if (connected) colors.green else colors.red, Square))
                        Text(
                            subtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.fg2,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                if (totalActivityCount > 0) {
                    Row(
                        Modifier
                            .heightIn(min = 36.dp)
                            .background(if (runningActivityCount > 0) colors.accentBg else colors.bg2, Square)
                            .border(
                                BorderStroke(1.dp, if (runningActivityCount > 0) colors.accentBorder else colors.controlLine),
                                Square,
                            )
                            .clickable(onClick = onOpenActivity)
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            Icons.Outlined.Layers,
                            contentDescription = "子代理与后台任务",
                            tint = if (runningActivityCount > 0) colors.cobalt else colors.fg1,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            if (runningActivityCount > 0) "$runningActivityCount" else "$totalActivityCount",
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = TabularNumberFeature),
                            color = if (runningActivityCount > 0) colors.cobalt else colors.fg1,
                            fontFamily = MonoFamily,
                        )
                    }
                    Spacer(Modifier.width(2.dp))
                }

                // Direct 1-tap open tabs counter button (Chrome/browser style square tab indicator)
                if (!wideSplitMode && openTabsCount > 0) {
                    Box(
                        Modifier
                            .size(40.dp)
                            .clickable(onClick = onOpenTabsSheet),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier
                                .size(22.dp)
                                .background(colors.bg0, Square)
                                .border(BorderStroke(1.5.dp, colors.fg1), Square),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                if (openTabsCount > 9) "9+" else openTabsCount.toString(),
                                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = TabularNumberFeature),
                                color = colors.fg0,
                                fontFamily = MonoFamily,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }

                IconButton(onClick = onOpenNewTab, modifier = Modifier.size(42.dp)) {
                    Icon(Icons.Outlined.Add, stringResource(R.string.new_tab_title), tint = colors.fg1, modifier = Modifier.size(20.dp))
                }

                Box {
                    IconButton(onClick = { moreExpanded = true }, modifier = Modifier.size(42.dp)) {
                        Icon(Icons.Outlined.MoreVert, "更多操作", tint = colors.fg1, modifier = Modifier.size(20.dp))
                    }
                    DropdownMenu(expanded = moreExpanded, onDismissRequest = { moreExpanded = false }) {
                        DropdownMenuItem(
                            text = { Text("全部已打开标签 ($openTabsCount)") },
                            leadingIcon = { Icon(Icons.Outlined.Tab, null) },
                            onClick = { moreExpanded = false; onOpenTabsSheet() },
                        )
                        DropdownMenuItem(
                            text = { Text("重命名会话") },
                            leadingIcon = { Icon(Icons.Outlined.DriveFileRenameOutline, null) },
                            onClick = { moreExpanded = false; onRenameAgent() },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.quick_commands)) },
                            leadingIcon = { Icon(Icons.Outlined.Terminal, null) },
                            onClick = { moreExpanded = false; onOpenQuickCommands() },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.text_size_settings)) },
                            leadingIcon = { Icon(Icons.Outlined.FormatSize, null) },
                            onClick = { moreExpanded = false; onOpenTextSize() },
                        )
                        if (sessionMode == SessionPaneMode.TERMINAL) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.terminal_copy_screen)) },
                                leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) },
                                onClick = { moreExpanded = false; onCopyTerminalScreen() },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.terminal_reclaim_size)) },
                                leadingIcon = { Icon(Icons.Outlined.Tune, null) },
                                onClick = { moreExpanded = false; onClaimSize() },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.terminal_clear)) },
                                leadingIcon = { Icon(Icons.Outlined.DeleteSweep, null) },
                                onClick = { moreExpanded = false; onClearTerminal() },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.host_settings)) },
                            leadingIcon = { Icon(Icons.Outlined.Settings, null) },
                            onClick = { moreExpanded = false; onOpenDiagnostics() },
                        )
                        HorizontalDivider(color = colors.line)
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.close_tab)) },
                            leadingIcon = { Icon(Icons.Outlined.Close, null) },
                            onClick = { moreExpanded = false; onCloseTab() },
                        )
                        DropdownMenuItem(
                            text = { Text("销毁远端会话", color = colors.red) },
                            leadingIcon = { Icon(Icons.Outlined.DeleteOutline, null, tint = colors.red) },
                            onClick = { moreExpanded = false; onDeleteAgent() },
                        )
                    }
                }
            }
            HorizontalDivider(color = colors.line)
        }
    }
}
