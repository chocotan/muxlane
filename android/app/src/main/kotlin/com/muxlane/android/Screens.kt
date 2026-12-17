package com.muxlane.android

import android.annotation.SuppressLint
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.muxlane.android.ui.components.MuxToastHost
import com.muxlane.android.ui.onboarding.PairOnboardingScreen
import com.muxlane.android.ui.session.NewTabSheet
import com.muxlane.android.ui.session.RenameSessionDialog
import com.muxlane.android.ui.session.SessionWorkspace
import com.muxlane.android.ui.settings.DiagnosticsSettingsSheet
import com.muxlane.android.ui.workspace.AddProjectSheet
import com.muxlane.android.ui.workspace.HomeHubScaffold
import com.muxlane.android.ui.workspace.WorkspacesPane

private enum class RootTarget {
    PAIR,
    SPLIT_WIDE,
    HUB,
    SESSION,
}

@SuppressLint("UnusedBoxWithConstraintsScope")
@Composable
fun MuxlaneRoot(model: MuxlaneViewModel) {
    val state by model.state.collectAsState()
    val colors = MuxTheme.colors
    val reducedMotion = MuxTheme.reducedMotion
    var showDiagnostics by remember { mutableStateOf(false) }
    var wideSidebarOpen by remember { mutableStateOf(true) }

    val openNewTab: (String?) -> Unit = { projectId ->
        val fallbackProject = projectId ?: state.snapshot?.projects?.firstOrNull()?.id
        if (fallbackProject != null) {
            model.loadPresets(fallbackProject)
        } else if (state.connected) {
            model.openAddProject()
        }
    }

    Surface(Modifier.fillMaxSize(), shape = Square, color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize()) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val isWideLayout = maxWidth >= 720.dp
                val target = when {
                    state.addingMachine || state.pairings.isEmpty() -> RootTarget.PAIR
                    state.pairing != null && isWideLayout -> RootTarget.SPLIT_WIDE
                    state.selectedAgent != null -> RootTarget.SESSION
                    else -> RootTarget.HUB
                }

                AnimatedContent(
                    targetState = target,
                    transitionSpec = {
                        if (reducedMotion) {
                            fadeIn(tween(1)) togetherWith fadeOut(tween(1))
                        } else if (initialState == RootTarget.HUB && targetState == RootTarget.SESSION) {
                            (slideInHorizontally(tween(MuxMotion.standardMs)) { it / 6 } + fadeIn(tween(MuxMotion.standardMs))) togetherWith
                                (slideOutHorizontally(tween(MuxMotion.exitMs)) { -it / 10 } + fadeOut(tween(MuxMotion.exitMs)))
                        } else if (initialState == RootTarget.SESSION && targetState == RootTarget.HUB) {
                            (slideInHorizontally(tween(MuxMotion.standardMs)) { -it / 8 } + fadeIn(tween(MuxMotion.standardMs))) togetherWith
                                (slideOutHorizontally(tween(MuxMotion.exitMs)) { it / 6 } + fadeOut(tween(MuxMotion.exitMs)))
                        } else {
                            fadeIn(tween(MuxMotion.fastMs)) togetherWith fadeOut(tween(MuxMotion.exitMs))
                        }
                    },
                    label = "muxlane_root_screen",
                ) { screen ->
                    when (screen) {
                        RootTarget.PAIR -> PairOnboardingScreen(model = model, state = state)
                        RootTarget.SPLIT_WIDE -> Row(Modifier.fillMaxSize()) {
                            if (wideSidebarOpen) {
                                Box(Modifier.width(324.dp).fillMaxHeight()) {
                                    WorkspacesPane(
                                        model = model,
                                        state = state,
                                        showSidebarChrome = true,
                                        onOpenNewTab = openNewTab,
                                        onOpenDiagnostics = { showDiagnostics = true },
                                        onHideSidebar = { wideSidebarOpen = false },
                                    )
                                }
                                Box(Modifier.width(1.dp).fillMaxHeight().background(colors.line))
                            }
                            Box(Modifier.weight(1f).fillMaxHeight()) {
                                SessionWorkspace(
                                    model = model,
                                    state = state,
                                    wideSplitMode = true,
                                    sidebarVisible = wideSidebarOpen,
                                    onToggleSidebar = { wideSidebarOpen = !wideSidebarOpen },
                                    onOpenNewTab = openNewTab,
                                    onOpenDiagnostics = { showDiagnostics = true },
                                )
                            }
                        }
                        RootTarget.HUB -> HomeHubScaffold(
                            model = model,
                            state = state,
                            onOpenNewTab = openNewTab,
                            onOpenDiagnostics = { showDiagnostics = true },
                        )
                        RootTarget.SESSION -> SessionWorkspace(
                            model = model,
                            state = state,
                            wideSplitMode = false,
                            sidebarVisible = false,
                            onToggleSidebar = null,
                            onOpenNewTab = openNewTab,
                            onOpenDiagnostics = { showDiagnostics = true },
                        )
                    }
                }
            }

            MuxToastHost(
                toast = state.toast,
                onDismiss = model::dismissToast,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 64.dp),
            )
        }

        if (state.spawnProject != null) {
            NewTabSheet(model = model, state = state)
        }

        if (state.showAddProject) {
            AddProjectSheet(
                state = state,
                onAdd = model::addProject,
                onDismiss = model::closeAddProject,
            )
        }

        if (showDiagnostics) {
            DiagnosticsSettingsSheet(
                state = state,
                onReconnect = model::reconnect,
                onAddMachine = { model.beginAddMachine() },
                onSwitchMachine = model::selectMachine,
                onRemoveMachine = model::requestRemoveMachine,
                onThemeMode = model::setThemeMode,
                onTerminalThemeMode = model::setTerminalThemeMode,
                onChatTextScale = model::setChatTextScale,
                onTerminalTextScale = model::setTerminalTextScale,
                onResetQuickCommands = model::resetQuickCommands,
                onDismiss = { showDiagnostics = false },
            )
        }

        state.renameAgentTarget?.let { target ->
            RenameSessionDialog(
                initialTitle = target.title.ifBlank { target.id },
                onConfirm = model::confirmRenameAgent,
                onDismiss = model::cancelRenameAgent,
            )
        }

        state.confirmDelete?.let { agentId ->
            val agent = state.snapshot?.agents?.find { it.id == agentId }
            DeleteConfirmDialog(
                title = agent?.title ?: agentId,
                hasWorktree = !agent?.worktree.isNullOrBlank(),
                onConfirm = model::confirmDelete,
                onDismiss = model::cancelDelete,
            )
        }

        state.confirmDeleteProject?.let { project ->
            DeleteProjectConfirmDialog(
                name = project.displayName(),
                onConfirm = model::confirmDeleteProject,
                onDismiss = model::cancelDeleteProject,
            )
        }

        state.confirmRemoveHost?.let { hostId ->
            val label = state.pairings.find { it.hostId == hostId }?.machineName ?: hostId
            RemoveMachineConfirmDialog(
                name = label,
                onConfirm = model::confirmRemoveMachine,
                onDismiss = model::cancelRemoveMachine,
            )
        }
    }
}

@Composable
private fun DeleteConfirmDialog(
    title: String,
    hasWorktree: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MuxTheme.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = Square,
        containerColor = colors.bg1,
        titleContentColor = colors.fg0,
        textContentColor = colors.fg1,
        title = { Text(stringResource(R.string.delete_session_title)) },
        text = {
            Text(
                buildString {
                    append("确定销毁会话「$title」？远端运行中的代理将被终止。")
                    if (hasWorktree) append("\n\n关联的 Git worktree 目录和分支会保留在磁盘上，后续新建会话仍可复用。")
                },
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm, shape = Square) {
                Text(stringResource(R.string.delete), color = colors.red)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, shape = Square) {
                Text(stringResource(R.string.cancel), color = colors.fg1)
            }
        },
    )
}

@Composable
private fun DeleteProjectConfirmDialog(
    name: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MuxTheme.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = Square,
        containerColor = colors.bg1,
        titleContentColor = colors.fg0,
        textContentColor = colors.fg1,
        title = { Text(stringResource(R.string.delete_project_title)) },
        text = { Text("确定从 Muxlane 移除工作区「$name」？该项目下运行中的会话将被销毁，但本地磁盘文件不会被删除。") },
        confirmButton = {
            TextButton(onClick = onConfirm, shape = Square) {
                Text(stringResource(R.string.delete), color = colors.red)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, shape = Square) {
                Text(stringResource(R.string.cancel), color = colors.fg1)
            }
        },
    )
}

@Composable
private fun RemoveMachineConfirmDialog(
    name: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MuxTheme.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = Square,
        containerColor = colors.bg1,
        titleContentColor = colors.fg0,
        textContentColor = colors.fg1,
        title = { Text(stringResource(R.string.remove_machine_title)) },
        text = { Text("将移除主机「$name」的本地配对凭据。") },
        confirmButton = {
            TextButton(onClick = onConfirm, shape = Square) {
                Text(stringResource(R.string.delete), color = colors.red)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, shape = Square) {
                Text(stringResource(R.string.cancel), color = colors.fg1)
            }
        },
    )
}
