package com.muxlane.android

import android.app.Application
import android.content.Intent
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import muxlane.chat.ApprovalReply
import muxlane.chat.ChatApproveParams
import muxlane.chat.ChatApprovalNoticeEvent
import muxlane.chat.ChatAttachment
import muxlane.chat.ChatConfigureParams
import muxlane.chat.ChatDeltaEvent
import muxlane.chat.ChatDeltaOp
import muxlane.chat.ChatDriverKind
import muxlane.chat.ChatHistoryResult
import muxlane.chat.ChatListResult
import muxlane.chat.ChatQueueDeleteParams
import muxlane.chat.ChatSendParams
import muxlane.chat.ChatSessionSummary
import muxlane.chat.ChatSpawnParams
import muxlane.chat.ChatSubscribeParams
import muxlane.chat.ChatSubscribeResult
import muxlane.chat.ChatTimelineSnapshot
import muxlane.chat.PendingApproval
import muxlane.chat.StreamingBehavior
import muxlane.crypto.E2eeKeyPair
import muxlane.crypto.E2eeSession
import muxlane.crypto.E2eeUpgradeParams
import muxlane.crypto.E2eeUpgradeResult
import muxlane.protocol.AgentInstance
import muxlane.protocol.AgentPreset
import muxlane.protocol.AgentRenameParams
import muxlane.protocol.AgentSpawnParams
import muxlane.protocol.AgentStatusEvent
import muxlane.protocol.AgentType
import muxlane.protocol.BotDefinitionSummary
import muxlane.protocol.BotListResult
import muxlane.protocol.BotRunRecord
import muxlane.protocol.BotRunsParams
import muxlane.protocol.BotRunsResult
import muxlane.protocol.BotTriggerParams
import muxlane.protocol.Events
import muxlane.protocol.Features
import muxlane.protocol.HelloResult
import muxlane.protocol.Methods
import muxlane.protocol.PairBeginParams
import muxlane.protocol.PairBeginResult
import muxlane.protocol.Project
import muxlane.protocol.ProjectAddParams
import muxlane.protocol.ProjectDeleteParams
import muxlane.protocol.Snapshot
import muxlane.protocol.TermDataEvent
import muxlane.protocol.TermInputParams
import muxlane.protocol.TermReplayChunkEvent
import muxlane.protocol.TermResizeParams
import muxlane.protocol.TermResyncEvent
import muxlane.protocol.TermSubscribeParams
import muxlane.protocol.TermSubscribeResult
import muxlane.protocol.WorktreeListResult
import muxlane.protocol.b64Decode
import muxlane.protocol.b64Encode
import muxlane.protocol.encodeParams
import muxlane.protocol.gzipDecode
import muxlane.protocol.muxlaneJson
import muxlane.session.Pairing
import muxlane.term.VirtualTerminal
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

enum class SessionPaneMode { CHAT, TERMINAL }

data class UiState(
    val relayUrl: String = "",
    val hostId: String = "",
    val connecting: Boolean = false,
    val connected: Boolean = false,
    val refreshing: Boolean = false,
    val e2eeActive: Boolean = false,
    val usingLan: Boolean = false,
    val serverVersion: String? = null,
    val serverFeatures: Set<String> = emptySet(),
    val lastLatencyMs: Long? = null,
    val error: String? = null,
    val toast: ToastMessage? = null,
    val pairings: List<Pairing> = emptyList(),
    val pairing: Pairing? = null,
    val addingMachine: Boolean = false,
    val snapshot: Snapshot? = null,
    val selectedAgent: String? = null,
    val openTabs: List<String> = emptyList(),
    val sessionMode: SessionPaneMode = SessionPaneMode.TERMINAL,
    val browseMode: WorkspaceBrowseMode = WorkspaceBrowseMode.TREE,
    val workspaceQuery: String = "",
    val sessionFilter: SessionFilterMode = SessionFilterMode.ALL,
    val agentsNeedsYouOnly: Boolean = false,
    val projectCollapsedOverrides: Map<String, Boolean> = emptyMap(),
    val emptyProjectsExpanded: Boolean = false,
    val themeMode: AppThemeMode = AppThemeMode.SYSTEM,
    val terminalThemeMode: TerminalThemeMode = TerminalThemeMode.MATCH_APP,
    val terminalTextScale: Float = 1.0f,
    val chatTextScale: Float = 1.0f,
    val notificationPromptDismissed: Boolean = false,
    val quickCommands: List<QuickCommandItem> = defaultQuickCommands(),
    val draftsByAgent: Map<String, String> = emptyMap(),
    val chatSessions: Map<String, ChatSessionSummary> = emptyMap(),
    val chatTimelines: Map<String, ChatTimelineSnapshot> = emptyMap(),
    val globalApprovals: List<PendingApproval> = emptyList(),
    val bots: List<BotDefinitionSummary> = emptyList(),
    val botRuns: List<BotRunRecord> = emptyList(),
    val presets: List<AgentPreset> = emptyList(),
    val loadingPresets: Boolean = false,
    val worktrees: WorktreeListResult? = null,
    val spawnProject: String? = null,
    val spawning: Boolean = false,
    val spawnError: String? = null,
    val showAddProject: Boolean = false,
    val addingProject: Boolean = false,
    val addProjectError: String? = null,
    val renameAgentTarget: AgentInstance? = null,
    val confirmDelete: String? = null,
    val confirmDeleteProject: Project? = null,
    val confirmRemoveHost: String? = null,
)

class MuxlaneSession(private val app: Application) {
    private data class RemoteResize(val cols: Int, val rows: Int)

    private val store = PrefsStore(app)
    private val initialPairings = store.loadAll()
    private val initialPairing = store.activeHostId()?.let { id -> initialPairings.find { it.hostId == id } }
    private val initialSettings = store.loadSettings()
    private val client = RelayClient()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val toastSeq = AtomicLong(1)

    val terminal = VirtualTerminal()
    private val _terminalRevision = MutableStateFlow(0L)
    val terminalRevision: StateFlow<Long> = _terminalRevision
    private val _state = MutableStateFlow(
        UiState(
            relayUrl = initialPairing?.relayUrl.orEmpty(),
            pairings = initialPairings,
            pairing = initialPairing,
            browseMode = initialSettings.browseMode,
            emptyProjectsExpanded = initialSettings.emptyProjectsExpanded,
            themeMode = initialSettings.themeMode,
            terminalThemeMode = initialSettings.terminalThemeMode,
            chatTextScale = initialSettings.chatTextScale,
            terminalTextScale = initialSettings.terminalTextScale,
            notificationPromptDismissed = initialSettings.notificationPromptDismissed,
            quickCommands = initialSettings.quickCommands,
        ),
    )
    val state: StateFlow<UiState> = _state

    private var connectionJob: Job? = null
    private var termSub: String? = null
    private var chatSub: String? = null
    private var replayId: Long? = null
    private var nextChunk = 0
    private var lastRemoteResize: RemoteResize? = null

    init {
        scope.launch {
            client.events.collect { event ->
                runCatching {
                    when (event.event) {
                        Events.STATE_CHANGED -> {
                            refreshSnapshot()
                            refreshChatList()
                            refreshBots()
                        }
                        Events.AGENT_STATUS -> {
                            val status = muxlaneJson.decodeFromJsonElement(AgentStatusEvent.serializer(), event.params)
                            _state.value.pairing?.let { pairing ->
                                RelayService.notifyStatus(app, pairing.hostId, snapshotAgent(status.agent), status)
                            }
                            refreshSnapshot()
                        }
                        Events.TERM_DATA -> {
                            val data = muxlaneJson.decodeFromJsonElement(TermDataEvent.serializer(), event.params)
                            if (data.agent == _state.value.selectedAgent) {
                                terminal.write(gzipDecode(b64Decode(data.dataB64)))
                                redrawTerminal()
                            }
                        }
                        Events.TERM_RESYNC -> {
                            val data = muxlaneJson.decodeFromJsonElement(TermResyncEvent.serializer(), event.params)
                            if (data.agent == _state.value.selectedAgent) {
                                terminal.reset()
                                terminal.write(gzipDecode(b64Decode(data.replayB64)))
                                redrawTerminal()
                            }
                        }
                        Events.TERM_REPLAY_CHUNK -> {
                            val data = muxlaneJson.decodeFromJsonElement(TermReplayChunkEvent.serializer(), event.params)
                            if (data.agent == _state.value.selectedAgent && data.subId == termSub) {
                                val bytes = gzipDecode(b64Decode(data.dataB64))
                                if (replayId != data.replayId) {
                                    if (data.chunkIndex != 0) return@collect
                                    replayId = data.replayId
                                    nextChunk = 1
                                    terminal.reset()
                                    terminal.write(bytes)
                                } else if (data.chunkIndex == nextChunk) {
                                    nextChunk += 1
                                    terminal.write(bytes)
                                }
                                redrawTerminal()
                            }
                        }
                        Events.TERM_EXIT -> if (_state.value.selectedAgent != null) refreshSnapshot()
                        Events.CHAT_DELTA -> {
                            val delta = muxlaneJson.decodeFromJsonElement(ChatDeltaEvent.serializer(), event.params)
                            applyChatDeltaEvent(delta)
                        }
                        Events.CHAT_APPROVAL -> {
                            val notice = muxlaneJson.decodeFromJsonElement(ChatApprovalNoticeEvent.serializer(), event.params)
                            handleChatApprovalNotice(notice)
                        }
                        Events.BOT_UPDATED, Events.BOT_RUN_UPDATED -> refreshBots()
                    }
                }.onFailure { error ->
                    if (error !is CancellationException) setError(error)
                }
            }
        }
    }

    fun start() {
        if (_state.value.pairing == null) return
        app.startForegroundService(Intent(app, RelayService::class.java))
        ensureConnected()
    }

    fun ensureConnected() {
        if (_state.value.pairing == null || connectionJob?.isActive == true) return
        connectionJob = scope.launch { reconnectLoop() }
    }

    fun retryNow() {
        scope.launch {
            stopConnection()
            ensureConnected()
        }
    }

    fun refreshAll() {
        if (!_state.value.connected) {
            retryNow()
            return
        }
        scope.launch {
            _state.value = _state.value.copy(refreshing = true, error = null)
            val started = SystemClock.elapsedRealtime()
            runCatching {
                refreshSnapshot()
                refreshChatList()
                refreshBots()
                val latency = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)
                _state.value = _state.value.copy(lastLatencyMs = latency)
            }.onFailure(::setError)
            _state.value = _state.value.copy(refreshing = false)
        }
    }

    fun showToast(text: String, level: ToastLevel = ToastLevel.INFO) {
        _state.value = _state.value.copy(toast = ToastMessage(toastSeq.getAndIncrement(), text, level))
    }

    fun dismissToast() {
        _state.value = _state.value.copy(toast = null)
    }

    fun dismissError() {
        _state.value = _state.value.copy(error = null)
    }

    fun beginAddMachine(relayUrl: String = "", hostId: String = "") {
        scope.launch {
            if (_state.value.pairing != null) stopConnection()
            store.setActiveHost(null)
            _state.value = _state.value.copy(
                relayUrl = relayUrl,
                hostId = hostId.trim(),
                pairing = null,
                addingMachine = true,
                snapshot = null,
                selectedAgent = null,
                openTabs = emptyList(),
                chatSessions = emptyMap(),
                chatTimelines = emptyMap(),
                globalApprovals = emptyList(),
                e2eeActive = false,
                usingLan = false,
                serverVersion = null,
                serverFeatures = emptySet(),
                lastLatencyMs = null,
                error = null,
            )
            app.stopService(Intent(app, RelayService::class.java))
        }
    }

    fun cancelAddMachine() {
        val fallback = _state.value.pairings.firstOrNull()
        _state.value = _state.value.copy(addingMachine = false, relayUrl = fallback?.relayUrl.orEmpty(), hostId = "", error = null)
        if (fallback != null && _state.value.pairing == null) {
            selectMachine(fallback.hostId)
        }
    }

    fun selectMachine(hostId: String) {
        val target = _state.value.pairings.find { it.hostId == hostId } ?: return
        scope.launch {
            stopConnection()
            store.setActiveHost(hostId)
            _state.value = _state.value.copy(
                pairing = target,
                addingMachine = false,
                relayUrl = target.relayUrl,
                hostId = "",
                selectedAgent = null,
                openTabs = emptyList(),
                chatSessions = emptyMap(),
                chatTimelines = emptyMap(),
                globalApprovals = emptyList(),
                serverVersion = null,
                serverFeatures = emptySet(),
                lastLatencyMs = null,
                error = null,
            )
            start()
        }
    }

    fun openNotification(hostId: String, agentId: String) {
        val target = _state.value.pairings.find { it.hostId == hostId } ?: return
        val currentlyConnectedSameHost = _state.value.pairing?.hostId == hostId && _state.value.connected
        if (currentlyConnectedSameHost) {
            openAgent(agentId)
            return
        }
        scope.launch {
            stopConnection()
            store.setActiveHost(hostId)
            _state.value = _state.value.copy(
                pairing = target,
                addingMachine = false,
                relayUrl = target.relayUrl,
                hostId = "",
                selectedAgent = agentId,
                openTabs = appendOrFocusTab(emptyList(), agentId),
                sessionMode = SessionPaneMode.CHAT,
                error = null,
            )
            start()
        }
    }

    fun backToMachines() {
        scope.launch {
            stopConnection()
            store.setActiveHost(null)
            _state.value = _state.value.copy(
                pairing = null,
                addingMachine = false,
                snapshot = null,
                selectedAgent = null,
                openTabs = emptyList(),
                chatSessions = emptyMap(),
                chatTimelines = emptyMap(),
                globalApprovals = emptyList(),
                presets = emptyList(),
                worktrees = null,
                spawnProject = null,
                error = null,
            )
            app.stopService(Intent(app, RelayService::class.java))
        }
    }

    fun requestRemoveMachine(hostId: String) {
        _state.value = _state.value.copy(confirmRemoveHost = hostId)
    }

    fun cancelRemoveMachine() {
        _state.value = _state.value.copy(confirmRemoveHost = null)
    }

    fun confirmRemoveMachine() {
        val hostId = _state.value.confirmRemoveHost ?: return
        scope.launch {
            val removingActive = _state.value.pairing?.hostId == hostId
            if (removingActive) {
                stopConnection()
                terminal.reset()
                redrawTerminal()
            }
            store.remove(hostId)
            val pairings = store.loadAll()
            val nextActive = if (removingActive) pairings.firstOrNull() else _state.value.pairing
            if (removingActive && nextActive != null) {
                store.setActiveHost(nextActive.hostId)
            }
            _state.value = _state.value.copy(
                pairings = pairings,
                pairing = nextActive,
                snapshot = if (removingActive) null else _state.value.snapshot,
                selectedAgent = if (removingActive) null else _state.value.selectedAgent,
                openTabs = if (removingActive) emptyList() else _state.value.openTabs,
                chatSessions = if (removingActive) emptyMap() else _state.value.chatSessions,
                chatTimelines = if (removingActive) emptyMap() else _state.value.chatTimelines,
                globalApprovals = if (removingActive) emptyList() else _state.value.globalApprovals,
                confirmRemoveHost = null,
                error = null,
            )
            showToast("已移除主机配对", ToastLevel.INFO)
            if (removingActive) {
                if (nextActive != null) start() else app.stopService(Intent(app, RelayService::class.java))
            }
        }
    }

    fun stop() {
        connectionJob?.cancel()
        connectionJob = null
        client.close()
        termSub = null
        chatSub = null
        lastRemoteResize = null
        _state.value = _state.value.copy(
            connecting = false,
            connected = false,
            e2eeActive = false,
            usingLan = false,
            snapshot = null,
        )
    }

    fun setRelay(url: String) {
        _state.value = _state.value.copy(relayUrl = url, error = null)
    }

    fun setHostId(hostId: String) {
        _state.value = _state.value.copy(
            hostId = hostId.filter { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }.take(64),
            error = null,
        )
    }

    fun pair() {
        val hostId = _state.value.hostId.trim()
        val relay = runCatching { normalizeRelayUrl(_state.value.relayUrl) }
            .getOrElse {
                _state.value = _state.value.copy(error = it.message)
                return
            }
        if (hostId.isEmpty()) {
            _state.value = _state.value.copy(error = "请填写机器 ID")
            return
        }
        scope.launch {
            stopConnection()
            _state.value = _state.value.copy(connecting = true, connected = false, error = null, relayUrl = relay)
            runCatching {
                client.connect(joinRelay(relay, "phone/$hostId"))
                val device = android.os.Build.MODEL.replace(" ", "-").take(24).ifEmpty { "phone" }
                val response = client.call(
                    Methods.PAIR_BEGIN,
                    encodeParams(PairBeginParams.serializer(), PairBeginParams(hostId = hostId, device = device)),
                )
                val result = muxlaneJson.decodeFromJsonElement(
                    PairBeginResult.serializer(),
                    response.result ?: error(response.error?.message ?: "添加失败"),
                )
                val pairing = Pairing(
                    relayUrl = relay,
                    hostId = result.machine.machineId,
                    token = result.token,
                    machineName = result.machine.name,
                    lanUrl = result.lanWsUrl,
                )
                store.save(pairing)
                store.setActiveHost(pairing.hostId)
                client.close()
                _state.value = _state.value.copy(
                    pairings = store.loadAll(),
                    pairing = pairing,
                    addingMachine = false,
                    hostId = "",
                    connecting = false,
                    connected = false,
                    error = null,
                )
                showToast("已配对主机 ${pairing.machineName}", ToastLevel.SUCCESS)
                start()
            }.onFailure {
                client.close()
                _state.value = _state.value.copy(
                    connecting = false,
                    connected = false,
                    error = when {
                        message(it) == "尚未连接" -> "中继未连接，请检查网络或地址"
                        else -> message(it)
                    },
                )
            }
        }
    }

    fun unpair() {
        val hostId = _state.value.pairing?.hostId ?: return
        _state.value = _state.value.copy(confirmRemoveHost = hostId)
    }

    fun isChatOnlySession(agentId: String): Boolean =
        isChatOnlySession(snapshotAgent(agentId))

    fun openAgent(id: String) {
        val mode = if (isChatOnlySession(id)) SessionPaneMode.CHAT else SessionPaneMode.TERMINAL
        val nextTabs = appendOrFocusTab(_state.value.openTabs, id)
        _state.value = _state.value.copy(
            selectedAgent = id,
            openTabs = nextTabs,
            sessionMode = mode,
            error = null,
        )
        if (_state.value.connected) {
            scope.launch {
                runCatching {
                    if (mode == SessionPaneMode.CHAT) {
                        unsubscribeTermLocked()
                        subscribeChat(id)
                    } else {
                        unsubscribeChatLocked()
                        subscribeTerm(id)
                    }
                }.onFailure(::setError)
            }
        } else {
            start()
        }
    }

    fun stepTab(delta: Int) {
        val nextId = stepTabInOrder(_state.value.openTabs, _state.value.selectedAgent, delta) ?: return
        if (nextId != _state.value.selectedAgent) openAgent(nextId)
    }

    fun closeTab(agentId: String) {
        val closingActive = _state.value.selectedAgent == agentId
        val (nextTabs, nextSelected) = removeTabAndNextSelection(
            openTabs = _state.value.openTabs,
            closingId = agentId,
            currentSelected = _state.value.selectedAgent,
        )
        if (!closingActive) {
            _state.value = _state.value.copy(openTabs = nextTabs)
            return
        }
        val oldTerm = termSub
        val oldChat = chatSub
        termSub = null
        chatSub = null
        _state.value = _state.value.copy(openTabs = nextTabs, selectedAgent = null)
        if (_state.value.connected) {
            scope.launch {
                if (oldTerm != null) runCatching { client.call(Methods.TERM_UNSUBSCRIBE, obj("sub_id" to oldTerm)) }
                if (oldChat != null) runCatching { client.call(Methods.CHAT_UNSUBSCRIBE, obj("sub_id" to oldChat)) }
                if (nextSelected != null) openAgent(nextSelected)
            }
        } else if (nextSelected != null) {
            openAgent(nextSelected)
        }
    }

    fun setBrowseMode(mode: WorkspaceBrowseMode) {
        store.setBrowseMode(mode)
        _state.value = _state.value.copy(browseMode = mode)
    }

    fun setWorkspaceQuery(query: String) {
        _state.value = _state.value.copy(workspaceQuery = query)
    }

    fun setSessionFilter(filter: SessionFilterMode) {
        _state.value = _state.value.copy(
            sessionFilter = filter,
            agentsNeedsYouOnly = filter == SessionFilterMode.NEEDS_YOU,
        )
    }

    fun toggleAgentsNeedsYouOnly() {
        val next = if (_state.value.sessionFilter == SessionFilterMode.NEEDS_YOU) {
            SessionFilterMode.ALL
        } else {
            SessionFilterMode.NEEDS_YOU
        }
        setSessionFilter(next)
    }

    fun toggleProjectCollapsed(projectId: String, currentlyCollapsed: Boolean) {
        _state.value = _state.value.copy(
            projectCollapsedOverrides = _state.value.projectCollapsedOverrides + (projectId to !currentlyCollapsed),
        )
    }

    fun toggleEmptyProjectsExpanded() {
        val next = !_state.value.emptyProjectsExpanded
        store.setEmptyProjectsExpanded(next)
        _state.value = _state.value.copy(emptyProjectsExpanded = next)
    }

    fun setThemeMode(mode: AppThemeMode) {
        store.setThemeMode(mode)
        _state.value = _state.value.copy(themeMode = mode)
    }

    fun setTerminalThemeMode(mode: TerminalThemeMode) {
        store.setTerminalThemeMode(mode)
        _state.value = _state.value.copy(terminalThemeMode = mode)
    }

    fun setTerminalTextScale(scale: Float) {
        val clamped = scale.coerceIn(0.7f, 1.65f)
        store.setTerminalTextScale(clamped)
        _state.value = _state.value.copy(terminalTextScale = clamped)
    }

    fun setChatTextScale(scale: Float) {
        val clamped = scale.coerceIn(0.85f, 1.4f)
        store.setChatTextScale(clamped)
        _state.value = _state.value.copy(chatTextScale = clamped)
    }

    fun dismissNotificationPrompt() {
        store.setNotificationPromptDismissed(true)
        _state.value = _state.value.copy(notificationPromptDismissed = true)
    }

    fun addQuickCommand(label: String, command: String, forChat: Boolean, forTerminal: Boolean) {
        val cleanLabel = label.trim()
        val cleanCmd = command.trim()
        if (cleanLabel.isEmpty() || cleanCmd.isEmpty()) return
        val normalizedCmd = if (forTerminal && !forChat && !cleanCmd.endsWith("\r") && !cleanCmd.endsWith("\n")) {
            "$cleanCmd\r"
        } else {
            cleanCmd
        }
        val item = QuickCommandItem(
            id = "custom_${System.currentTimeMillis()}",
            label = cleanLabel,
            command = normalizedCmd,
            forChat = forChat,
            forTerminal = forTerminal,
        )
        val updated = _state.value.quickCommands + item
        store.saveQuickCommands(updated)
        _state.value = _state.value.copy(quickCommands = updated)
        showToast("已添加快捷指令「$cleanLabel」", ToastLevel.SUCCESS)
    }

    fun removeQuickCommand(id: String) {
        val updated = _state.value.quickCommands.filterNot { it.id == id }
        store.saveQuickCommands(updated)
        _state.value = _state.value.copy(quickCommands = updated)
    }

    fun resetQuickCommands() {
        val defaults = defaultQuickCommands()
        store.resetQuickCommands()
        _state.value = _state.value.copy(quickCommands = defaults)
        showToast("已恢复默认快捷指令", ToastLevel.INFO)
    }

    fun updateDraft(agentId: String, text: String) {
        val next = if (text.isEmpty()) {
            _state.value.draftsByAgent - agentId
        } else {
            _state.value.draftsByAgent + (agentId to text)
        }
        _state.value = _state.value.copy(draftsByAgent = next)
    }

    fun closeAgent() {
        val oldTerm = termSub
        val oldChat = chatSub
        termSub = null
        chatSub = null
        _state.value = _state.value.copy(selectedAgent = null)
        if (_state.value.connected) {
            scope.launch {
                if (oldTerm != null) runCatching { client.call(Methods.TERM_UNSUBSCRIBE, obj("sub_id" to oldTerm)) }
                if (oldChat != null) runCatching { client.call(Methods.CHAT_UNSUBSCRIBE, obj("sub_id" to oldChat)) }
            }
        }
    }

    fun sendChatPrompt(
        text: String,
        attachments: List<ChatAttachment> = emptyList(),
        steer: Boolean = true,
    ) {
        val agent = _state.value.selectedAgent ?: return
        val trimmed = text.trim()
        if (trimmed.isEmpty() && attachments.isEmpty()) return
        val streaming = _state.value.chatTimelines[agent]?.meta?.isStreaming == true
        val behavior = if (streaming) {
            if (steer) StreamingBehavior.STEER else StreamingBehavior.FOLLOW_UP
        } else {
            null
        }
        updateDraft(agent, "")
        rpc {
            val resp = client.call(
                Methods.CHAT_SEND,
                encodeParams(
                    ChatSendParams.serializer(),
                    ChatSendParams(
                        agent = agent,
                        text = trimmed,
                        attachments = attachments,
                        streamingBehavior = behavior,
                    ),
                ),
            )
            resp.error?.let { error(it.message) }
        }
    }

    fun deleteQueuedMessage(agent: String, messageId: String) {
        rpc {
            val resp = client.call(
                Methods.CHAT_QUEUE_DELETE,
                encodeParams(
                    ChatQueueDeleteParams.serializer(),
                    ChatQueueDeleteParams(agent = agent, messageId = messageId),
                ),
            )
            resp.error?.let { error(it.message) }
        }
    }

    fun abortChat() {
        val agent = _state.value.selectedAgent ?: return
        rpc {
            client.call(Methods.CHAT_ABORT, obj("agent" to agent)).error?.let { error(it.message) }
            showToast("已发送中止请求", ToastLevel.INFO)
        }
    }

    fun configureChat(provider: String? = null, modelId: String? = null, thinkingLevel: String? = null) {
        val agent = _state.value.selectedAgent ?: return
        rpc {
            client.call(
                Methods.CHAT_CONFIGURE,
                encodeParams(
                    ChatConfigureParams.serializer(),
                    ChatConfigureParams(
                        agent = agent,
                        provider = provider,
                        modelId = modelId,
                        thinkingLevel = thinkingLevel,
                    ),
                ),
            ).error?.let { error(it.message) }
            showToast("已更新会话配置", ToastLevel.SUCCESS)
        }
    }

    fun respondApproval(agent: String, approvalId: String, reply: ApprovalReply) {
        scope.launch {
            if (!_state.value.connected) {
                setError(IllegalStateException("连接未就绪，请稍后再试"))
                return@launch
            }
            runCatching {
                val resp = client.call(
                    Methods.CHAT_APPROVE,
                    encodeParams(ChatApproveParams.serializer(), ChatApproveParams(agent, approvalId, reply)),
                )
                resp.error?.let { error(it.message) }
                removeApprovalLocal(agent, approvalId)
                RelayService.cancelApprovalNotification(app, approvalId)
                showToast("已回复审批请求", ToastLevel.SUCCESS)
            }.onFailure(::setError)
        }
    }

    fun sendInput(text: String, onResult: (Boolean) -> Unit = {}): Boolean {
        return sendInputBytes(text.toByteArray(), onResult)
    }

    fun scrollTerminal(rows: Int, col: Int, row: Int) {
        val agent = _state.value.selectedAgent
        if (agent == null || !_state.value.connected || rows == 0) return
        val count = rows.coerceIn(-100, 100)
        sendInputBytes(
            buildString {
                repeat(kotlin.math.abs(count)) {
                    append(String(tmuxWheelReport(count > 0, col, row), Charsets.ISO_8859_1))
                }
            }.toByteArray(Charsets.ISO_8859_1),
        )
    }

    fun claimTerminalSize() {
        val agent = _state.value.selectedAgent ?: return
        if (!_state.value.connected) return
        scope.launch {
            runCatching { sendResizeIfNeeded(agent, terminal.cols, terminal.rows) }.onFailure(::setError)
        }
    }

    private fun sendInputBytes(data: ByteArray, onResult: (Boolean) -> Unit = {}): Boolean {
        val agent = _state.value.selectedAgent
        if (agent == null || !_state.value.connected) {
            onResult(false)
            return false
        }
        scope.launch {
            val result = runCatching {
                client.call(
                    Methods.TERM_INPUT,
                    encodeParams(TermInputParams.serializer(), TermInputParams(agent, b64Encode(data))),
                )
            }
            result.exceptionOrNull()?.let(::setError)
            onResult(result.isSuccess)
        }
        return true
    }

    fun resize(cols: Int, rows: Int) {
        if (cols != terminal.cols || rows != terminal.rows) {
            terminal.resize(cols, rows)
            redrawTerminal()
        }
        val agent = _state.value.selectedAgent ?: return
        if (!_state.value.connected || _state.value.sessionMode != SessionPaneMode.TERMINAL) return
        scope.launch {
            runCatching { sendResizeIfNeeded(agent, cols, rows) }.onFailure(::setError)
        }
    }

    private suspend fun sendResizeIfNeeded(agent: String, cols: Int, rows: Int) {
        val size = RemoteResize(cols, rows)
        if (!_state.value.connected || _state.value.selectedAgent != agent || lastRemoteResize == size) return
        client.call(
            Methods.TERM_RESIZE,
            encodeParams(TermResizeParams.serializer(), TermResizeParams(agent, cols, rows)),
        ).error?.let { error(it.message) }
        if (_state.value.connected && _state.value.selectedAgent == agent) lastRemoteResize = size
    }

    fun clearTerminal() {
        terminal.reset()
        redrawTerminal()
        showToast("已清屏", ToastLevel.INFO)
    }

    fun loadPresets(project: String) {
        if (!_state.value.connected) {
            _state.value = _state.value.copy(error = "连接未就绪")
            start()
            return
        }
        // Open sheet immediately with skeleton loading for crisp responsiveness
        _state.value = _state.value.copy(
            spawnProject = project,
            presets = emptyList(),
            worktrees = null,
            loadingPresets = true,
            spawning = false,
            spawnError = null,
            error = null,
        )
        scope.launch {
            runCatching {
                val response = client.call(Methods.PRESET_LIST, obj("project" to project))
                val presets = muxlaneJson.decodeFromJsonElement(
                    ListSerializer(AgentPreset.serializer()),
                    response.result ?: error(response.error?.message ?: "无法加载预设"),
                )
                val worktrees = runCatching {
                    val wtResp = client.call(Methods.WORKTREE_LIST, obj("project" to project))
                    wtResp.result?.let {
                        muxlaneJson.decodeFromJsonElement(WorktreeListResult.serializer(), it)
                    }
                }.getOrNull()
                if (_state.value.spawnProject == project) {
                    _state.value = _state.value.copy(
                        presets = presets,
                        worktrees = worktrees,
                        loadingPresets = false,
                        spawnError = null,
                    )
                }
            }.onFailure { err ->
                if (_state.value.spawnProject == project) {
                    _state.value = _state.value.copy(
                        loadingPresets = false,
                        spawnError = message(err),
                    )
                }
            }
        }
    }

    fun spawn(preset: AgentPreset, worktree: String? = null) {
        val project = _state.value.spawnProject ?: return
        if (_state.value.spawning) return
        val normalizedWorktree = worktree?.trim()?.takeIf { it.isNotEmpty() }
        _state.value = _state.value.copy(spawning = true, spawnError = null)
        scope.launch {
            runCatching {
                val response = client.call(
                    Methods.AGENT_SPAWN,
                    encodeParams(
                        AgentSpawnParams.serializer(),
                        AgentSpawnParams(
                            project = project,
                            agentType = preset.agentType,
                            program = preset.program.takeIf { preset.id != "shell" },
                            args = preset.args,
                            presetName = preset.label,
                            worktree = normalizedWorktree,
                        ),
                    ),
                )
                response.error?.let { error(it.message) }
                val spawned = response.result?.let {
                    runCatching { muxlaneJson.decodeFromJsonElement(AgentInstance.serializer(), it) }.getOrNull()
                }
                _state.value = _state.value.copy(
                    spawnProject = null,
                    presets = emptyList(),
                    worktrees = null,
                    loadingPresets = false,
                    spawning = false,
                    spawnError = null,
                    projectCollapsedOverrides = _state.value.projectCollapsedOverrides - project,
                    error = null,
                )
                refreshSnapshot()
                if (spawned != null) openAgent(spawned.id)
                showToast("已启动终端会话", ToastLevel.SUCCESS)
            }.onFailure { err ->
                _state.value = _state.value.copy(
                    spawning = false,
                    spawnError = message(err),
                )
            }
        }
    }

    fun spawnChat(preset: AgentPreset, initialPrompt: String? = null, worktree: String? = null) {
        val project = _state.value.spawnProject ?: return
        if (_state.value.spawning) return
        val driver = presetChatDriver(preset.agentType)
        if (driver == null) {
            spawn(preset, worktree = worktree)
            return
        }
        val prompt = initialPrompt?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedWorktree = worktree?.trim()?.takeIf { it.isNotEmpty() }
        _state.value = _state.value.copy(spawning = true, spawnError = null)
        scope.launch {
            runCatching {
                val response = client.call(
                    Methods.CHAT_SPAWN,
                    encodeParams(
                        ChatSpawnParams.serializer(),
                        ChatSpawnParams(
                            project = project,
                            agentType = preset.agentType,
                            program = preset.program,
                            args = preset.args.takeIf { it.isNotEmpty() },
                            presetName = preset.label,
                            driver = driver,
                            initialPrompt = prompt,
                            worktree = normalizedWorktree,
                        ),
                    ),
                )
                val spawned = muxlaneJson.decodeFromJsonElement(
                    AgentInstance.serializer(),
                    response.result ?: error(response.error?.message ?: "无法创建对话会话"),
                )
                _state.value = _state.value.copy(
                    spawnProject = null,
                    presets = emptyList(),
                    worktrees = null,
                    loadingPresets = false,
                    spawning = false,
                    spawnError = null,
                    projectCollapsedOverrides = _state.value.projectCollapsedOverrides - project,
                    error = null,
                )
                refreshSnapshot()
                refreshChatList()
                openAgent(spawned.id)
                showToast("已创建对话会话", ToastLevel.SUCCESS)
            }.onFailure { err ->
                _state.value = _state.value.copy(
                    spawning = false,
                    spawnError = message(err),
                )
            }
        }
    }

    fun closeSpawn() {
        _state.value = _state.value.copy(
            spawnProject = null,
            presets = emptyList(),
            worktrees = null,
            loadingPresets = false,
            spawning = false,
            spawnError = null,
        )
    }

    fun openAddProject() {
        _state.value = _state.value.copy(showAddProject = true, addingProject = false, addProjectError = null)
    }

    fun closeAddProject() {
        _state.value = _state.value.copy(showAddProject = false, addingProject = false, addProjectError = null)
    }

    fun addProject(path: String, name: String?, createIfMissing: Boolean) {
        val trimmedPath = path.trim()
        if (trimmedPath.isEmpty()) {
            _state.value = _state.value.copy(addProjectError = "请输入远端项目路径")
            return
        }
        if (_state.value.addingProject) return
        _state.value = _state.value.copy(addingProject = true, addProjectError = null)
        scope.launch {
            runCatching {
                val resp = client.call(
                    Methods.PROJECT_ADD,
                    encodeParams(
                        ProjectAddParams.serializer(),
                        ProjectAddParams(
                            path = trimmedPath,
                            name = name?.trim()?.takeIf { it.isNotEmpty() },
                            createIfMissing = createIfMissing,
                        ),
                    ),
                )
                resp.error?.let { error(it.message) }
                _state.value = _state.value.copy(
                    showAddProject = false,
                    addingProject = false,
                    addProjectError = null,
                )
                refreshSnapshot()
                showToast("已添加工作区", ToastLevel.SUCCESS)
            }.onFailure { err ->
                _state.value = _state.value.copy(
                    addingProject = false,
                    addProjectError = message(err),
                )
            }
        }
    }

    fun requestDeleteProject(project: Project) {
        _state.value = _state.value.copy(confirmDeleteProject = project)
    }

    fun cancelDeleteProject() {
        _state.value = _state.value.copy(confirmDeleteProject = null)
    }

    fun confirmDeleteProject() {
        val project = _state.value.confirmDeleteProject ?: return
        rpc {
            val resp = client.call(
                Methods.PROJECT_DELETE,
                encodeParams(ProjectDeleteParams.serializer(), ProjectDeleteParams(project.id)),
            )
            resp.error?.let { error(it.message) }
            _state.value = _state.value.copy(confirmDeleteProject = null)
            refreshSnapshot()
            refreshChatList()
            showToast("已移除工作区「${project.displayName()}」", ToastLevel.INFO)
        }
    }

    fun requestRenameAgent(agent: AgentInstance) {
        _state.value = _state.value.copy(renameAgentTarget = agent)
    }

    fun cancelRenameAgent() {
        _state.value = _state.value.copy(renameAgentTarget = null)
    }

    fun confirmRenameAgent(newTitle: String) {
        val target = _state.value.renameAgentTarget ?: return
        val trimmed = newTitle.trim()
        if (trimmed.isEmpty()) return
        rpc {
            val resp = client.call(
                Methods.AGENT_RENAME,
                encodeParams(AgentRenameParams.serializer(), AgentRenameParams(target.id, trimmed)),
            )
            resp.error?.let { error(it.message) }
            _state.value = _state.value.copy(renameAgentTarget = null)
            refreshSnapshot()
            showToast("已重命名为「$trimmed」", ToastLevel.SUCCESS)
        }
    }

    fun requestDelete(agent: String) {
        _state.value = _state.value.copy(confirmDelete = agent)
    }

    fun cancelDelete() {
        _state.value = _state.value.copy(confirmDelete = null)
    }

    fun confirmDelete() {
        val agent = _state.value.confirmDelete ?: return
        rpc {
            val response = client.call(Methods.AGENT_DELETE, obj("agent" to agent))
            response.error?.let { error(it.message) }
            val closingActive = _state.value.selectedAgent == agent
            val (nextTabs, nextSelected) = removeTabAndNextSelection(
                openTabs = _state.value.openTabs,
                closingId = agent,
                currentSelected = _state.value.selectedAgent,
            )
            _state.value = _state.value.copy(
                confirmDelete = null,
                openTabs = nextTabs,
                draftsByAgent = _state.value.draftsByAgent - agent,
                chatTimelines = _state.value.chatTimelines - agent,
                chatSessions = _state.value.chatSessions - agent,
                globalApprovals = _state.value.globalApprovals.filterNot { it.agent == agent },
                error = null,
            )
            if (closingActive) {
                closeAgent()
                if (nextSelected != null) openAgent(nextSelected)
            }
            refreshSnapshot()
            refreshChatList()
            showToast("已销毁远端会话", ToastLevel.INFO)
        }
    }

    fun markSeen(agent: String) {
        if (!_state.value.connected) return
        scope.launch { runCatching { client.call(Methods.AGENT_MARK_SEEN, obj("agent" to agent)) } }
    }

    private suspend fun reconnectLoop() {
        var waitMs = 1_000L
        while (scope.isActive) {
            val target = _state.value.pairing ?: break
            _state.value = _state.value.copy(
                connecting = true,
                connected = false,
                e2eeActive = false,
                usingLan = false,
                snapshot = null,
            )
            try {
                var usedLan = false
                val connectStart = SystemClock.elapsedRealtime()
                val closed = target.lanUrl?.takeIf { it.isNotBlank() }?.let { lanUrl ->
                    runCatching {
                        val c = client.connect(lanUrl, timeoutMs = 1_500L)
                        usedLan = true
                        c
                    }.getOrNull()
                } ?: client.connect(joinRelay(target.relayUrl, "phone/${target.hostId}"))

                val response = client.call(
                    Methods.PAIR_BEGIN,
                    encodeParams(PairBeginParams.serializer(), PairBeginParams(token = target.token)),
                )
                response.error?.let { error(it.message) }
                val result = muxlaneJson.decodeFromJsonElement(
                    PairBeginResult.serializer(),
                    response.result ?: error("认证失败"),
                )

                val helloStart = SystemClock.elapsedRealtime()
                val helloResp = runCatching { client.call(Methods.SYSTEM_HELLO, JsonObject(emptyMap())) }.getOrNull()
                val latency = (SystemClock.elapsedRealtime() - helloStart).coerceAtLeast(1L)
                val hello = helloResp?.result?.let {
                    runCatching { muxlaneJson.decodeFromJsonElement(HelloResult.serializer(), it) }.getOrNull()
                }

                var e2eeActive = false
                if (hello?.features?.contains(Features.E2EE) == true) {
                    val kp = E2eeKeyPair.generate()
                    val clientNonce = E2eeKeyPair.randomNonce16()
                    val upResp = client.call(
                        Methods.E2EE_UPGRADE,
                        encodeParams(
                            E2eeUpgradeParams.serializer(),
                            E2eeUpgradeParams(
                                client_pubkey_b64 = b64Encode(kp.publicSec1),
                                client_nonce_b64 = b64Encode(clientNonce),
                            ),
                        ),
                    )
                    upResp.error?.let { error(it.message) }
                    val upRes = muxlaneJson.decodeFromJsonElement(
                        E2eeUpgradeResult.serializer(),
                        upResp.result ?: error("E2EE 握手失败"),
                    )
                    val e2eeSession = E2eeSession.deriveClient(
                        localKeys = kp,
                        serverPubSec1 = b64Decode(upRes.server_pubkey_b64),
                        pairingToken = result.token,
                        clientNonce = clientNonce,
                        serverNonce = b64Decode(upRes.server_nonce_b64),
                    )
                    client.setE2eeSession(e2eeSession)
                    e2eeActive = true
                }

                val updated = target.copy(
                    token = result.token,
                    machineName = result.machine.name,
                    hostId = result.machine.machineId,
                    lanUrl = result.lanWsUrl ?: hello?.lanWsUrl ?: target.lanUrl,
                )
                store.save(updated)
                _state.value = _state.value.copy(
                    pairings = store.loadAll(),
                    pairing = updated,
                    relayUrl = updated.relayUrl,
                    connecting = false,
                    connected = true,
                    usingLan = usedLan,
                    e2eeActive = e2eeActive,
                    serverVersion = hello?.version ?: result.machine.version,
                    serverFeatures = hello?.features?.toSet().orEmpty(),
                    lastLatencyMs = latency.coerceAtMost(SystemClock.elapsedRealtime() - connectStart + 1),
                    error = null,
                )
                client.call(Methods.EVENTS_SUBSCRIBE, JsonNull).error?.let { error(it.message) }
                refreshSnapshot()
                refreshChatList()
                refreshBots()
                _state.value.selectedAgent?.let { agent ->
                    val mode = if (isChatOnlySession(agent)) SessionPaneMode.CHAT else SessionPaneMode.TERMINAL
                    _state.value = _state.value.copy(sessionMode = mode)
                    if (mode == SessionPaneMode.CHAT) subscribeChat(agent) else subscribeTerm(agent)
                }
                waitMs = 1_000L
                val cause = closed.await()
                if (cause != null) throw cause
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                client.close()
                _state.value = _state.value.copy(
                    connecting = false,
                    connected = false,
                    e2eeActive = false,
                    usingLan = false,
                    snapshot = null,
                    error = message(error),
                )
            }
            if (_state.value.pairing == null) break
            delay(waitMs)
            waitMs = min(waitMs * 2, 30_000L)
        }
    }

    private suspend fun stopConnection() {
        val job = connectionJob
        connectionJob = null
        job?.cancelAndJoin()
        client.close()
        termSub = null
        chatSub = null
        _state.value = _state.value.copy(
            connecting = false,
            connected = false,
            e2eeActive = false,
            usingLan = false,
            snapshot = null,
        )
    }

    private suspend fun refreshSnapshot() {
        val response = client.call(Methods.STATE_LIST, JsonNull)
        val snapshot = muxlaneJson.decodeFromJsonElement(
            Snapshot.serializer(),
            response.result ?: error(response.error?.message ?: "无法读取会话状态"),
        )
        val prunedTabs = pruneStaleTabs(_state.value.openTabs, snapshot.agents)
        val currentSelected = _state.value.selectedAgent
        val nextSelected = if (currentSelected != null && snapshot.agents.any { it.id == currentSelected }) {
            currentSelected
        } else {
            null
        }
        _state.value = _state.value.copy(
            snapshot = snapshot,
            openTabs = prunedTabs,
            selectedAgent = nextSelected,
            error = null,
        )
    }

    private suspend fun refreshChatList() {
        val resp = runCatching { client.call(Methods.CHAT_LIST, JsonObject(emptyMap())) }.getOrNull() ?: return
        val result = resp.result?.let {
            runCatching { muxlaneJson.decodeFromJsonElement(ChatListResult.serializer(), it) }.getOrNull()
        } ?: return
        val sessions = result.sessions.associateBy { it.agent }
        val collectedApprovals = ArrayList<PendingApproval>()
        result.sessions.filter { it.pendingApprovals > 0 }.forEach { summary ->
            val histResp = runCatching {
                client.call(Methods.CHAT_HISTORY, obj("agent" to summary.agent))
            }.getOrNull()
            val hist = histResp?.result?.let {
                runCatching { muxlaneJson.decodeFromJsonElement(ChatHistoryResult.serializer(), it) }.getOrNull()
            }
            if (hist != null) collectedApprovals.addAll(hist.pendingApprovals)
        }
        _state.value = _state.value.copy(
            chatSessions = sessions,
            globalApprovals = collectedApprovals.distinctBy { it.id },
        )
    }

    private suspend fun refreshBots() {
        val botsResp = runCatching { client.call(Methods.BOT_LIST, JsonObject(emptyMap())) }.getOrNull() ?: return
        val bots = botsResp.result?.let {
            runCatching { muxlaneJson.decodeFromJsonElement(BotListResult.serializer(), it) }.getOrNull()
        }?.bots ?: return
        val runsResp = runCatching {
            client.call(Methods.BOT_RUNS, encodeParams(BotRunsParams.serializer(), BotRunsParams(limit = 30)))
        }.getOrNull()
        val runs = runsResp?.result?.let {
            runCatching { muxlaneJson.decodeFromJsonElement(BotRunsResult.serializer(), it) }.getOrNull()
        }?.runs ?: _state.value.botRuns
        _state.value = _state.value.copy(bots = bots, botRuns = runs)
    }

    fun triggerBot(botId: String) {
        rpc {
            val resp = client.call(
                Methods.BOT_TRIGGER,
                encodeParams(BotTriggerParams.serializer(), BotTriggerParams(botId = botId, source = "manual")),
            )
            resp.error?.let { error(it.message) }
            refreshBots()
            showToast("已触发 Bot 运行", ToastLevel.SUCCESS)
        }
    }

    private suspend fun subscribeChat(agent: String) {
        unsubscribeChatLocked()
        val response = client.call(
            Methods.CHAT_SUBSCRIBE,
            encodeParams(ChatSubscribeParams.serializer(), ChatSubscribeParams(agent)),
        )
        val result = muxlaneJson.decodeFromJsonElement(
            ChatSubscribeResult.serializer(),
            response.result ?: error(response.error?.message ?: "无法订阅对话流"),
        )
        if (_state.value.selectedAgent != agent) {
            runCatching { client.call(Methods.CHAT_UNSUBSCRIBE, obj("sub_id" to result.subId)) }
            return
        }
        chatSub = result.subId
        val snap = ChatTimelineSnapshot.fromHistory(result.history)
        val mergedGlobal = (_state.value.globalApprovals.filterNot { it.agent == agent } + snap.pendingApprovals)
            .distinctBy { it.id }
        _state.value = _state.value.copy(
            chatTimelines = _state.value.chatTimelines + (agent to snap),
            globalApprovals = mergedGlobal,
        )
        markSeen(agent)
    }

    private suspend fun unsubscribeChatLocked() {
        val old = chatSub ?: return
        chatSub = null
        runCatching { client.call(Methods.CHAT_UNSUBSCRIBE, obj("sub_id" to old)) }
    }

    private suspend fun unsubscribeTermLocked() {
        val old = termSub ?: return
        termSub = null
        runCatching { client.call(Methods.TERM_UNSUBSCRIBE, obj("sub_id" to old)) }
    }

    private suspend fun subscribeTerm(agent: String) {
        unsubscribeTermLocked()
        lastRemoteResize = null
        terminal.reset()
        redrawTerminal()
        val response = client.call(
            Methods.TERM_SUBSCRIBE,
            encodeParams(
                TermSubscribeParams.serializer(),
                TermSubscribeParams(
                    agent = agent,
                    acceptReplayChunks = true,
                    acceptReplayGzip = true,
                    acceptDataGzip = true,
                ),
            ),
        )
        val result = muxlaneJson.decodeFromJsonElement(
            TermSubscribeResult.serializer(),
            response.result ?: error(response.error?.message ?: "无法订阅终端"),
        )
        if (_state.value.selectedAgent != agent) {
            client.call(Methods.TERM_UNSUBSCRIBE, obj("sub_id" to result.subId))
            return
        }
        termSub = result.subId
        replayId = null
        nextChunk = 0
        if (result.replayB64.isNotEmpty()) terminal.write(gzipDecode(b64Decode(result.replayB64)))
        lastRemoteResize = null
        sendResizeIfNeeded(agent, terminal.cols, terminal.rows)
        markSeen(agent)
        redrawTerminal()
    }

    private fun applyChatDeltaEvent(delta: ChatDeltaEvent) {
        val current = _state.value.chatTimelines[delta.agent] ?: ChatTimelineSnapshot(agent = delta.agent)
        val next = current.applyDelta(delta)
        val nextApprovals = when (val op = delta.delta) {
            is ChatDeltaOp.ApprovalRequested ->
                (_state.value.globalApprovals.filterNot { it.id == op.approval.id } + op.approval)
            is ChatDeltaOp.ApprovalResolved ->
                _state.value.globalApprovals.filterNot { it.id == op.approvalId }
            else -> _state.value.globalApprovals
        }
        val existingSummary = _state.value.chatSessions[delta.agent]
        val nextSessions = if (existingSummary != null) {
            _state.value.chatSessions + (
                delta.agent to existingSummary.copy(
                    meta = next.meta,
                    pendingApprovals = next.pendingApprovals.size,
                    seq = next.seq,
                )
            )
        } else {
            _state.value.chatSessions
        }
        _state.value = _state.value.copy(
            chatTimelines = _state.value.chatTimelines + (delta.agent to next),
            chatSessions = nextSessions,
            globalApprovals = nextApprovals,
        )
    }

    private fun handleChatApprovalNotice(notice: ChatApprovalNoticeEvent) {
        val pairing = _state.value.pairing
        notice.approval?.let { approval ->
            _state.value = _state.value.copy(
                globalApprovals = _state.value.globalApprovals.filterNot { it.id == approval.id } + approval,
            )
            if (pairing != null) {
                RelayService.notifyApproval(app, pairing.hostId, snapshotAgent(notice.agent), approval)
            }
        }
        notice.resolvedId?.let { id ->
            removeApprovalLocal(notice.agent, id)
            RelayService.cancelApprovalNotification(app, id)
        }
    }

    private fun removeApprovalLocal(agent: String, approvalId: String) {
        val currentTimeline = _state.value.chatTimelines[agent]
        val updatedTimelines = if (currentTimeline != null) {
            _state.value.chatTimelines + (
                agent to currentTimeline.copy(
                    pendingApprovals = currentTimeline.pendingApprovals.filterNot { it.id == approvalId },
                )
            )
        } else {
            _state.value.chatTimelines
        }
        _state.value = _state.value.copy(
            chatTimelines = updatedTimelines,
            globalApprovals = _state.value.globalApprovals.filterNot { it.id == approvalId },
        )
    }

    private fun rpc(block: suspend () -> Unit) {
        if (!_state.value.connected) {
            _state.value = _state.value.copy(
                error = if (_state.value.connecting) "正在连接…" else "连接未恢复",
            )
            start()
            return
        }
        scope.launch { runCatching { block() }.onFailure(::setError) }
    }

    private fun redrawTerminal() {
        _terminalRevision.value += 1
    }

    private fun setError(error: Throwable) {
        if (error !is CancellationException) _state.value = _state.value.copy(error = message(error))
    }

    private fun snapshotAgent(id: String): AgentInstance? = _state.value.snapshot?.agents?.find { it.id == id }

    private fun message(error: Throwable): String = error.message?.takeIf { it.isNotBlank() } ?: "连接失败"
}

class MuxlaneViewModel(app: Application) : AndroidViewModel(app) {
    private val session = (app as MuxlaneApp).session
    val terminal = session.terminal
    val terminalRevision = session.terminalRevision
    val state = session.state

    init {
        session.start()
    }

    fun setRelay(url: String) = session.setRelay(url)
    fun setHostId(hostId: String) = session.setHostId(hostId)
    fun pair() = session.pair()
    fun reconnect() = session.retryNow()
    fun refreshAll() = session.refreshAll()
    fun showToast(text: String, level: ToastLevel = ToastLevel.INFO) = session.showToast(text, level)
    fun dismissToast() = session.dismissToast()
    fun dismissError() = session.dismissError()
    fun beginAddMachine(relayUrl: String = "", hostId: String = "") = session.beginAddMachine(relayUrl, hostId)
    fun cancelAddMachine() = session.cancelAddMachine()
    fun selectMachine(hostId: String) = session.selectMachine(hostId)
    fun openNotification(hostId: String, agentId: String) = session.openNotification(hostId, agentId)
    fun backToMachines() = session.backToMachines()
    fun requestRemoveMachine(hostId: String) = session.requestRemoveMachine(hostId)
    fun cancelRemoveMachine() = session.cancelRemoveMachine()
    fun confirmRemoveMachine() = session.confirmRemoveMachine()
    fun unpair() = session.unpair()
    fun isChatOnlySession(agentId: String) = session.isChatOnlySession(agentId)
    fun openAgent(id: String) = session.openAgent(id)
    fun stepTab(delta: Int) = session.stepTab(delta)
    fun closeTab(agentId: String) = session.closeTab(agentId)
    fun setBrowseMode(mode: WorkspaceBrowseMode) = session.setBrowseMode(mode)
    fun setWorkspaceQuery(query: String) = session.setWorkspaceQuery(query)
    fun setSessionFilter(filter: SessionFilterMode) = session.setSessionFilter(filter)
    fun toggleAgentsNeedsYouOnly() = session.toggleAgentsNeedsYouOnly()
    fun toggleProjectCollapsed(projectId: String, currentlyCollapsed: Boolean) =
        session.toggleProjectCollapsed(projectId, currentlyCollapsed)
    fun toggleEmptyProjectsExpanded() = session.toggleEmptyProjectsExpanded()
    fun setThemeMode(mode: AppThemeMode) = session.setThemeMode(mode)
    fun setTerminalThemeMode(mode: TerminalThemeMode) = session.setTerminalThemeMode(mode)
    fun setTerminalTextScale(scale: Float) = session.setTerminalTextScale(scale)
    fun setChatTextScale(scale: Float) = session.setChatTextScale(scale)
    fun dismissNotificationPrompt() = session.dismissNotificationPrompt()
    fun addQuickCommand(label: String, command: String, forChat: Boolean, forTerminal: Boolean) =
        session.addQuickCommand(label, command, forChat, forTerminal)
    fun removeQuickCommand(id: String) = session.removeQuickCommand(id)
    fun resetQuickCommands() = session.resetQuickCommands()
    fun updateDraft(agentId: String, text: String) = session.updateDraft(agentId, text)
    fun closeAgent() = session.closeAgent()
    fun sendChatPrompt(text: String, attachments: List<ChatAttachment> = emptyList(), steer: Boolean = true) =
        session.sendChatPrompt(text, attachments, steer)
    fun deleteQueuedMessage(agent: String, messageId: String) = session.deleteQueuedMessage(agent, messageId)
    fun abortChat() = session.abortChat()
    fun configureChat(provider: String? = null, modelId: String? = null, thinkingLevel: String? = null) =
        session.configureChat(provider, modelId, thinkingLevel)
    fun respondApproval(agent: String, approvalId: String, reply: ApprovalReply) =
        session.respondApproval(agent, approvalId, reply)
    fun sendInput(text: String, onResult: (Boolean) -> Unit = {}): Boolean = session.sendInput(text, onResult)
    fun scrollTerminal(rows: Int, col: Int, row: Int) = session.scrollTerminal(rows, col, row)
    fun claimTerminalSize() = session.claimTerminalSize()
    fun resize(cols: Int, rows: Int) = session.resize(cols, rows)
    fun clearTerminal() = session.clearTerminal()
    fun loadPresets(project: String) = session.loadPresets(project)
    fun spawn(preset: AgentPreset, worktree: String? = null) = session.spawn(preset, worktree)
    fun spawnChat(preset: AgentPreset, initialPrompt: String? = null, worktree: String? = null) =
        session.spawnChat(preset, initialPrompt, worktree)
    fun closeSpawn() = session.closeSpawn()
    fun openAddProject() = session.openAddProject()
    fun closeAddProject() = session.closeAddProject()
    fun addProject(path: String, name: String?, createIfMissing: Boolean) =
        session.addProject(path, name, createIfMissing)
    fun requestDeleteProject(project: Project) = session.requestDeleteProject(project)
    fun cancelDeleteProject() = session.cancelDeleteProject()
    fun confirmDeleteProject() = session.confirmDeleteProject()
    fun requestRenameAgent(agent: AgentInstance) = session.requestRenameAgent(agent)
    fun cancelRenameAgent() = session.cancelRenameAgent()
    fun confirmRenameAgent(newTitle: String) = session.confirmRenameAgent(newTitle)
    fun requestDelete(agent: String) = session.requestDelete(agent)
    fun cancelDelete() = session.cancelDelete()
    fun confirmDelete() = session.confirmDelete()
    fun markSeen(agent: String) = session.markSeen(agent)
    fun triggerBot(botId: String) = session.triggerBot(botId)
}

internal fun presetChatDriver(agentType: AgentType): ChatDriverKind? = when (agentType) {
    AgentType.PI, AgentType.PIE -> ChatDriverKind.PI_RPC
    AgentType.OPENCODE, AgentType.GEMINI, AgentType.QWEN, AgentType.KIMI, AgentType.AGY -> ChatDriverKind.ACP
    else -> null
}

/** Legacy X10 wheel reports are understood by tmux with mouse mode enabled. */
internal fun tmuxWheelReport(up: Boolean, col: Int, row: Int): ByteArray {
    val button = if (up) 64 else 65
    return byteArrayOf(
        0x1B,
        '['.code.toByte(),
        'M'.code.toByte(),
        (32 + button).toByte(),
        (33 + col.coerceIn(0, 222)).toByte(),
        (33 + row.coerceIn(0, 222)).toByte(),
    )
}

private fun obj(vararg pairs: Pair<String, String>): JsonObject =
    JsonObject(pairs.associate { it.first to JsonPrimitive(it.second) })
