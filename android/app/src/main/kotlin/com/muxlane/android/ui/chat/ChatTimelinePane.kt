package com.muxlane.android.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.muxlane.android.MonoFamily
import com.muxlane.android.MuxMotion
import com.muxlane.android.MuxTheme
import com.muxlane.android.MuxlaneViewModel
import com.muxlane.android.R
import com.muxlane.android.Square
import com.muxlane.android.TabularNumberFeature
import com.muxlane.android.ToastLevel
import com.muxlane.android.UiState
import com.muxlane.android.ui.components.SquareStepIndicator
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import muxlane.chat.ChatAttachment
import muxlane.chat.ChatSessionMeta
import muxlane.chat.ChatSlashCommand
import muxlane.chat.DiffOp
import muxlane.chat.MessageUsage
import muxlane.chat.NoticeLevel
import muxlane.chat.PlanEntryStatus
import muxlane.chat.TimelineEntry
import muxlane.chat.ToolCallKind
import muxlane.chat.ToolCallState
import muxlane.chat.ToolDiff
import muxlane.chat.computeUnifiedDiffLines

internal sealed class MobileTimelineItem {
    abstract val key: String

    data class Single(val entry: TimelineEntry) : MobileTimelineItem() {
        override val key: String = entry.id
    }

    data class ExplorationCluster(
        val id: String,
        val tools: List<TimelineEntry.ToolCall>,
    ) : MobileTimelineItem() {
        override val key: String = id
    }
}

internal fun buildMobileTimelineItems(entries: List<TimelineEntry>): List<MobileTimelineItem> {
    val out = ArrayList<MobileTimelineItem>(entries.size)
    var index = 0
    while (index < entries.size) {
        val current = entries[index]
        if (current is TimelineEntry.ToolCall && isExplorationTool(current)) {
            val group = ArrayList<TimelineEntry.ToolCall>()
            while (index < entries.size) {
                val candidate = entries[index]
                if (candidate is TimelineEntry.ToolCall && isExplorationTool(candidate)) {
                    group.add(candidate)
                    index += 1
                } else {
                    break
                }
            }
            if (group.size >= 2) {
                out.add(MobileTimelineItem.ExplorationCluster("cluster:${group.first().id}", group))
            } else {
                group.forEach { out.add(MobileTimelineItem.Single(it)) }
            }
        } else {
            out.add(MobileTimelineItem.Single(current))
            index += 1
        }
    }
    return out
}

private fun isExplorationTool(tool: TimelineEntry.ToolCall): Boolean =
    (
        tool.kind == ToolCallKind.READ ||
            tool.kind == ToolCallKind.SEARCH ||
            tool.kind == ToolCallKind.FETCH ||
            tool.kind == ToolCallKind.THINK
        ) &&
        !tool.isError &&
        tool.diff == null &&
        tool.attachments.isEmpty()

@Composable
internal fun ChatTimelinePane(
    model: MuxlaneViewModel,
    agentId: String,
    state: UiState,
    showSlashMenu: Boolean,
    onToggleSlash: () -> Unit,
    onDismissSlash: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MuxTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val timeline = state.chatTimelines[agentId]
    val meta = timeline?.meta ?: state.chatSessions[agentId]?.meta
    val entries = timeline?.entries.orEmpty()
    val pendingApprovals = timeline?.pendingApprovals ?: state.globalApprovals.filter { it.agent == agentId }
    val items = remember(entries) { buildMobileTimelineItems(entries) }
    val expandedClusters = remember(agentId) { mutableStateMapOf<String, Boolean>() }
    val expandedThinking = remember(agentId) { mutableStateMapOf<String, Boolean>() }
    var lightboxAttachment by remember(agentId) { mutableStateOf<ChatAttachment?>(null) }
    val savedDraft = state.draftsByAgent[agentId].orEmpty()
    var draft by remember(agentId) { mutableStateOf(TextFieldValue(savedDraft, TextRange(savedDraft.length))) }
    val pendingAttachments = remember(agentId) { mutableStateListOf<ChatAttachment>() }
    var steerWhenStreaming by remember(agentId) { mutableStateOf(true) }

    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(maxItems = 4)) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            var added = 0
            for (uri in uris) {
                val encoded = encodePickedImageAttachment(context, uri)
                if (encoded != null) {
                    pendingAttachments.add(encoded)
                    added += 1
                }
            }
            if (added > 0) {
                model.showToast("已添加 $added 张图片", ToastLevel.INFO)
            } else {
                model.showToast("无法读取所选图片", ToastLevel.ERROR)
            }
        }
    }

    val draftSlashQuery = remember(draft.text) {
        if (draft.text.startsWith("/") && !draft.text.contains('\n') && !draft.text.contains(' ')) {
            draft.text.removePrefix("/")
        } else {
            null
        }
    }
    val effectiveSlashOpen = showSlashMenu || draftSlashQuery != null
    val slashItems = remember(meta?.availableCommands, draftSlashQuery) {
        filterMobileSlashCommands(
            available = meta?.availableCommands.orEmpty(),
            query = draftSlashQuery.orEmpty(),
        )
    }

    val listState = rememberLazyListState()
    val atBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            info.totalItemsCount == 0 || lastVisible >= info.totalItemsCount - 2
        }
    }
    LaunchedEffect(
        items.size,
        items.lastOrNull()?.let {
            when (it) {
                is MobileTimelineItem.Single -> when (val e = it.entry) {
                    is TimelineEntry.AssistantText -> e.text.length
                    is TimelineEntry.Thinking -> e.text.length
                    is TimelineEntry.ToolCall -> (e.output?.length ?: 0) + e.attachments.size + e.state.hashCode()
                    else -> 0
                }
                is MobileTimelineItem.ExplorationCluster -> it.tools.size
            }
        },
    ) {
        if (items.isNotEmpty() && atBottom) {
            listState.scrollToItem(items.lastIndex)
        }
    }

    val baseDensity = LocalDensity.current
    val scaledDensity = Density(
        density = baseDensity.density,
        fontScale = baseDensity.fontScale * state.chatTextScale,
    )

    Column(modifier.fillMaxSize().background(colors.bg1)) {
        if (meta != null && (meta.currentModel != null || meta.availableModels.isNotEmpty() || meta.thinkingLevel != null)) {
            ChatModelConfigStrip(
                meta = meta,
                onConfigureModel = { provider, modelId ->
                    model.configureChat(provider = provider, modelId = modelId)
                },
                onConfigureThinking = { level ->
                    model.configureChat(thinkingLevel = level)
                },
            )
        }

        Box(
            Modifier.weight(1f).fillMaxWidth(),
            contentAlignment = Alignment.TopCenter,
        ) {
            CompositionLocalProvider(LocalDensity provides scaledDensity) {
                Column(
                    Modifier
                        .fillMaxHeight()
                        .fillMaxWidth()
                        .widthIn(max = 840.dp),
                ) {
                    if (items.isEmpty()) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.padding(horizontal = 28.dp),
                            ) {
                                if (!state.connected) SquareStepIndicator(color = colors.cobalt)
                                Text(
                                    stringResource(R.string.empty_chat),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.fg2,
                                )
                            }
                        }
                    } else {
                        Box(Modifier.fillMaxSize()) {
                            LazyColumn(
                                state = listState,
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                items(items, key = { it.key }) { item ->
                                    when (item) {
                                        is MobileTimelineItem.ExplorationCluster -> {
                                            val isExpanded = expandedClusters[item.id] == true
                                            ExplorationClusterCard(
                                                tools = item.tools,
                                                expanded = isExpanded,
                                                onToggle = { expandedClusters[item.id] = !isExpanded },
                                                onPreviewImage = { lightboxAttachment = it },
                                                onCopy = { label, text -> copyToClipboard(context, model, label, text) },
                                            )
                                        }
                                        is MobileTimelineItem.Single -> when (val entry = item.entry) {
                                            is TimelineEntry.UserMessage -> UserMessageCard(
                                                entry = entry,
                                                onPreviewImage = { lightboxAttachment = it },
                                                onCopy = { copyToClipboard(context, model, "消息", entry.text) },
                                            )
                                            is TimelineEntry.Thinking -> {
                                                val isExpanded = expandedThinking[entry.id] ?: entry.streaming
                                                ThinkingCard(
                                                    entry = entry,
                                                    expanded = isExpanded,
                                                    onToggle = { expandedThinking[entry.id] = !isExpanded },
                                                )
                                            }
                                            is TimelineEntry.AssistantText -> AssistantMessageCard(
                                                entry = entry,
                                                onCopy = { label, text -> copyToClipboard(context, model, label, text) },
                                            )
                                            is TimelineEntry.ToolCall -> ToolCallCard(
                                                entry = entry,
                                                onPreviewImage = { lightboxAttachment = it },
                                                onCopy = { label, text -> copyToClipboard(context, model, label, text) },
                                            )
                                            is TimelineEntry.Plan -> PlanCard(entry)
                                            is TimelineEntry.Notice -> NoticeCard(entry)
                                        }
                                    }
                                }
                            }
                            val reducedMotion = MuxTheme.reducedMotion
                            androidx.compose.animation.AnimatedVisibility(
                                visible = !atBottom,
                                enter = fadeIn(tween(if (reducedMotion) 1 else MuxMotion.fastMs)),
                                exit = fadeOut(tween(if (reducedMotion) 1 else MuxMotion.exitMs)),
                                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
                            ) {
                                Surface(
                                    modifier = Modifier.clickable {
                                        scope.launch { listState.animateScrollToItem(items.lastIndex) }
                                    },
                                    shape = Square,
                                    color = colors.bg1,
                                    border = BorderStroke(1.dp, colors.controlLine),
                                    shadowElevation = 3.dp,
                                ) {
                                    Row(
                                        Modifier.heightIn(min = 38.dp).padding(horizontal = 12.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                    ) {
                                        Icon(Icons.Outlined.ArrowDownward, null, tint = colors.cobalt, modifier = Modifier.size(15.dp))
                                        Text("回到最新", style = MaterialTheme.typography.labelMedium, color = colors.fg0)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        Column(
            Modifier
                .fillMaxWidth()
                .background(colors.bg1)
                .imePadding()
                .navigationBarsPadding(),
        ) {
            if (meta != null) {
                SessionDockStrip(
                    goal = meta.goal,
                    tasks = meta.tasks,
                    subagents = meta.subagents,
                    backgroundJobs = meta.backgroundJobs,
                )
            }
            if (!meta?.queuedMessages.isNullOrEmpty()) {
                QueuedMessagesStrip(
                    messages = meta!!.queuedMessages,
                    onDelete = { msgId -> model.deleteQueuedMessage(agentId, msgId) },
                )
            }
            pendingApprovals.firstOrNull()?.let { approval ->
                InlineApprovalBanner(
                    approval = approval,
                    queueTotal = pendingApprovals.size,
                    onReply = { reply -> model.respondApproval(agentId, approval.id, reply) },
                )
            }
            if (effectiveSlashOpen && slashItems.isNotEmpty()) {
                SlashQuickMenu(
                    commands = slashItems,
                    onPick = { cmd ->
                        onDismissSlash()
                        when (cmd.name) {
                            "abort" -> {
                                draft = TextFieldValue("", TextRange.Zero, composition = null)
                                model.updateDraft(agentId, "")
                                model.abortChat()
                            }
                            else -> {
                                if (!cmd.argumentHint.isNullOrBlank()) {
                                    val inserted = "/${cmd.name} "
                                    draft = TextFieldValue(inserted, TextRange(inserted.length), composition = null)
                                    model.updateDraft(agentId, inserted)
                                } else {
                                    draft = TextFieldValue("", TextRange.Zero, composition = null)
                                    model.updateDraft(agentId, "")
                                    model.sendChatPrompt("/${cmd.name}", steer = steerWhenStreaming)
                                }
                            }
                        }
                    },
                )
            }
            PendingAttachmentsStrip(
                attachments = pendingAttachments,
                onRemove = { idx -> if (idx in pendingAttachments.indices) pendingAttachments.removeAt(idx) },
            )
            ChatComposerBar(
                draft = draft,
                onDraftChange = {
                    draft = it
                    model.updateDraft(agentId, it.text)
                },
                hasPendingAttachments = pendingAttachments.isNotEmpty(),
                inputEnabled = meta?.supportsChatInput != false,
                isStreaming = meta?.isStreaming == true,
                steerWhenStreaming = steerWhenStreaming,
                onToggleSteerMode = { steerWhenStreaming = !steerWhenStreaming },
                contextUsed = meta?.contextUsedTokens,
                contextWindow = meta?.contextWindowTokens,
                costUsd = meta?.totalCostUsd ?: meta?.stats?.totalCostUsd,
                stats = meta?.stats,
                slashOpen = effectiveSlashOpen,
                onToggleSlash = onToggleSlash,
                onPickImage = {
                    photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                },
                onSend = { steer ->
                    val text = draft.text.trim()
                    val attachmentsCopy = pendingAttachments.toList()
                    if (text.isNotEmpty() || attachmentsCopy.isNotEmpty()) {
                        draft = TextFieldValue("", TextRange.Zero, composition = null)
                        pendingAttachments.clear()
                        model.sendChatPrompt(text, attachments = attachmentsCopy, steer = steer)
                    }
                },
                onAbort = model::abortChat,
            )
        }
    }

    lightboxAttachment?.let { att ->
        ImageLightboxDialog(
            attachment = att,
            onDismiss = { lightboxAttachment = null },
        )
    }
}

private fun copyToClipboard(context: Context, model: MuxlaneViewModel, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    model.showToast("已复制$label", ToastLevel.SUCCESS)
}

@Composable
private fun ChatModelConfigStrip(
    meta: ChatSessionMeta,
    onConfigureModel: (String?, String) -> Unit,
    onConfigureThinking: (String) -> Unit,
) {
    val colors = MuxTheme.colors
    var modelMenuOpen by remember { mutableStateOf(false) }
    var thinkingMenuOpen by remember { mutableStateOf(false) }
    Surface(color = colors.bg0, contentColor = colors.fg0) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val modelLabel = meta.currentModel?.name?.takeIf { it.isNotBlank() }
                    ?: meta.currentModel?.id
                    ?: stringResource(R.string.model_picker)
                Box {
                    Row(
                        modifier = Modifier
                            .heightIn(min = 36.dp)
                            .background(colors.bg1, Square)
                            .border(BorderStroke(1.dp, colors.controlLine), Square)
                            .clickable(enabled = meta.availableModels.isNotEmpty()) { modelMenuOpen = true }
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(modelLabel, style = MaterialTheme.typography.labelMedium, color = colors.fg0)
                        if (meta.availableModels.isNotEmpty()) {
                            Icon(Icons.Outlined.KeyboardArrowDown, null, tint = colors.fg2, modifier = Modifier.size(16.dp))
                        }
                    }
                    DropdownMenu(expanded = modelMenuOpen, onDismissRequest = { modelMenuOpen = false }) {
                        meta.availableModels.forEach { m ->
                            val isSelected = meta.currentModel?.id == m.id
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        "${m.name.ifBlank { m.id }} (${m.provider})",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                    )
                                },
                                trailingIcon = if (isSelected) {
                                    { Icon(Icons.Outlined.Check, null, tint = colors.cobalt, modifier = Modifier.size(16.dp)) }
                                } else {
                                    null
                                },
                                onClick = {
                                    modelMenuOpen = false
                                    onConfigureModel(m.provider.ifBlank { null }, m.id)
                                },
                            )
                        }
                    }
                }
                if (meta.thinkingLevel != null || meta.availableThinkingLevels.isNotEmpty()) {
                    Box {
                        Row(
                            modifier = Modifier
                                .heightIn(min = 36.dp)
                                .background(colors.bg1, Square)
                                .border(BorderStroke(1.dp, colors.controlLine), Square)
                                .clickable(enabled = meta.availableThinkingLevels.isNotEmpty()) { thinkingMenuOpen = true }
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                "${stringResource(R.string.thinking_picker)} · ${meta.thinkingLevel ?: "default"}",
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.fg1,
                            )
                            if (meta.availableThinkingLevels.isNotEmpty()) {
                                Icon(Icons.Outlined.KeyboardArrowDown, null, tint = colors.fg2, modifier = Modifier.size(16.dp))
                            }
                        }
                        DropdownMenu(expanded = thinkingMenuOpen, onDismissRequest = { thinkingMenuOpen = false }) {
                            meta.availableThinkingLevels.forEach { level ->
                                val isSelected = meta.thinkingLevel == level
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            level,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                        )
                                    },
                                    trailingIcon = if (isSelected) {
                                        { Icon(Icons.Outlined.Check, null, tint = colors.cobalt, modifier = Modifier.size(16.dp)) }
                                    } else {
                                        null
                                    },
                                    onClick = {
                                        thinkingMenuOpen = false
                                        onConfigureThinking(level)
                                    },
                                )
                            }
                        }
                    }
                }
            }
            HorizontalDivider(color = colors.line)
        }
    }
}

@Composable
private fun UserMessageCard(
    entry: TimelineEntry.UserMessage,
    onPreviewImage: (ChatAttachment) -> Unit,
    onCopy: () -> Unit,
) {
    val colors = MuxTheme.colors
    Row(
        Modifier.fillMaxWidth().padding(top = 6.dp),
        horizontalArrangement = Arrangement.End,
    ) {
        Surface(
            modifier = Modifier.widthIn(max = 336.dp),
            shape = Square,
            color = colors.userSurface,
            border = BorderStroke(1.dp, colors.userBorder),
        ) {
            Column(
                Modifier.padding(horizontal = 13.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (entry.text.isNotBlank()) {
                    SelectionContainer {
                        Text(
                            entry.text,
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.fg0,
                        )
                    }
                }
                if (entry.attachments.isNotEmpty()) {
                    AttachmentImageStrip(
                        attachments = entry.attachments,
                        onPreviewImage = onPreviewImage,
                    )
                }
                if (entry.text.isNotBlank()) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        Row(
                            Modifier
                                .clickable(onClick = onCopy)
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Icon(Icons.Outlined.ContentCopy, contentDescription = "复制我的消息", tint = colors.fg2, modifier = Modifier.size(12.dp))
                            Text("复制", style = MaterialTheme.typography.labelSmall, color = colors.fg2)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AssistantMessageCard(
    entry: TimelineEntry.AssistantText,
    onCopy: (label: String, text: String) -> Unit,
) {
    val colors = MuxTheme.colors
    val haptic = LocalHapticFeedback.current
    val blocks = remember(entry.text) { parseMarkdownBlocks(entry.text) }
    Column(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (entry.streaming) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SquareStepIndicator(color = colors.cobalt, blockSize = 4.dp, gap = 2.dp, blockCount = 3)
                Text(
                    entry.model?.ifBlank { null } ?: "正在输出",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.fg2,
                )
            }
        }
        SelectionContainer {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                blocks.forEach { block ->
                    when (block) {
                        is MarkdownBlock.Heading -> Text(
                            inlineMarkdown(block.text, colors),
                            style = when (block.level) {
                                1 -> MaterialTheme.typography.titleLarge
                                2 -> MaterialTheme.typography.titleMedium
                                else -> MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold)
                            },
                            color = colors.fg0,
                        )
                        is MarkdownBlock.Paragraph -> Text(
                            inlineMarkdown(block.text, colors),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.fg0,
                        )
                        is MarkdownBlock.HorizontalRule -> HorizontalDivider(
                            color = colors.controlLine,
                            modifier = Modifier.padding(vertical = 4.dp),
                        )
                        is MarkdownBlock.Quote -> Row(
                            Modifier
                                .fillMaxWidth()
                                .background(colors.codeBg, Square)
                                .border(BorderStroke(1.dp, colors.line), Square)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Box(Modifier.width(2.dp).height(18.dp).background(colors.cobalt))
                            Spacer(Modifier.width(8.dp))
                            Text(inlineMarkdown(block.text, colors), style = MaterialTheme.typography.bodyMedium, color = colors.fg1)
                        }
                        is MarkdownBlock.BulletItem -> Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Text(
                                block.marker,
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.cobalt,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                inlineMarkdown(block.text, colors),
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.fg0,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        is MarkdownBlock.Table -> MarkdownTableBlock(block)
                        is MarkdownBlock.CodeBlock -> MarkdownCodeBlock(
                            block = block,
                            onCopy = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onCopy("代码", block.code)
                            },
                        )
                    }
                }
            }
        }
        if (!entry.streaming && entry.text.isNotBlank()) {
            val usageSummary = entry.usage?.let(::formatMessageUsage).orEmpty()
            val footerParts = buildList {
                entry.model?.takeIf { it.isNotBlank() }?.let(::add)
                if (usageSummary.isNotEmpty()) add(usageSummary)
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    footerParts.joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = TabularNumberFeature),
                    color = colors.fg2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onCopy("回复内容", entry.text)
                    },
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        Icons.Outlined.ContentCopy,
                        contentDescription = "复制回复",
                        tint = colors.fg2,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun MarkdownCodeBlock(
    block: MarkdownBlock.CodeBlock,
    onCopy: () -> Unit,
) {
    val colors = MuxTheme.colors
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1_600)
            copied = false
        }
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = Square,
        color = colors.codeBg,
        border = BorderStroke(1.dp, colors.line),
    ) {
        Column {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(colors.codeHeader)
                    .padding(start = 10.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    block.language.ifBlank { "code" },
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.fg2,
                    fontFamily = MonoFamily,
                )
                Row(
                    modifier = Modifier
                        .heightIn(min = 36.dp)
                        .clickable {
                            copied = true
                            onCopy()
                        }
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        if (copied) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
                        contentDescription = "复制代码",
                        tint = if (copied) colors.green else colors.fg2,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        if (copied) "已复制" else "复制",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (copied) colors.green else colors.fg2,
                    )
                }
            }
            HorizontalDivider(color = colors.line)
            Box(Modifier.horizontalScroll(rememberScrollState()).padding(10.dp)) {
                Text(
                    block.code,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = MonoFamily,
                        lineHeight = 20.sp,
                    ),
                    color = colors.fg0,
                )
            }
        }
    }
}

@Composable
private fun MarkdownTableBlock(table: MarkdownBlock.Table) {
    val colors = MuxTheme.colors
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = Square,
        color = colors.bg1,
        border = BorderStroke(1.dp, colors.line),
    ) {
        Box(Modifier.horizontalScroll(rememberScrollState())) {
            Column {
                Row(Modifier.background(colors.codeHeader)) {
                    table.headers.forEachIndexed { idx, header ->
                        if (idx > 0) Box(Modifier.width(1.dp).height(34.dp).background(colors.line))
                        Text(
                            inlineMarkdown(header, colors),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.fg0,
                            modifier = Modifier.widthIn(min = 96.dp, max = 220.dp).padding(horizontal = 10.dp, vertical = 7.dp),
                        )
                    }
                }
                table.rows.forEach { row ->
                    HorizontalDivider(color = colors.line)
                    Row {
                        table.headers.indices.forEach { idx ->
                            if (idx > 0) Box(Modifier.width(1.dp).height(34.dp).background(colors.line))
                            Text(
                                inlineMarkdown(row.getOrNull(idx).orEmpty(), colors),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.fg1,
                                modifier = Modifier.widthIn(min = 96.dp, max = 220.dp).padding(horizontal = 10.dp, vertical = 7.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ThinkingCard(
    entry: TimelineEntry.Thinking,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val colors = MuxTheme.colors
    val reducedMotion = MuxTheme.reducedMotion
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 38.dp)
                .clickable(onClick = onToggle)
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                if (expanded) Icons.Outlined.KeyboardArrowDown else Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = if (expanded) "收起思考过程" else "展开思考过程",
                tint = colors.fg2,
                modifier = Modifier.size(16.dp),
            )
            Text(
                buildString {
                    append(if (entry.streaming) "正在思考" else stringResource(R.string.thinking_title))
                    entry.durationMs?.takeIf { it > 0 }?.let { ms ->
                        append(if (ms >= 1000) " · ${"%.1f".format(ms / 1000.0)}s" else " · ${ms}ms")
                    }
                },
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = TabularNumberFeature),
                color = colors.fg2,
            )
            Spacer(Modifier.weight(1f))
            if (entry.streaming) SquareStepIndicator(color = colors.cobalt, blockSize = 4.dp, gap = 2.dp, blockCount = 3)
        }
        AnimatedVisibility(
            visible = expanded && entry.text.isNotBlank(),
            enter = if (reducedMotion) fadeIn(tween(1)) else expandVertically(tween(MuxMotion.fastMs)) + fadeIn(tween(MuxMotion.fastMs)),
            exit = if (reducedMotion) fadeOut(tween(1)) else shrinkVertically(tween(MuxMotion.exitMs)) + fadeOut(tween(MuxMotion.exitMs)),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 7.dp, top = 2.dp, bottom = 4.dp),
            ) {
                Box(Modifier.width(1.dp).background(colors.line))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .border(BorderStroke(1.dp, colors.line), Square)
                        .background(colors.bg0, Square)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    Text(entry.text, style = MaterialTheme.typography.bodySmall, color = colors.fg1)
                }
            }
        }
    }
}

@Composable
private fun ExplorationClusterCard(
    tools: List<TimelineEntry.ToolCall>,
    expanded: Boolean,
    onToggle: () -> Unit,
    onPreviewImage: (ChatAttachment) -> Unit,
    onCopy: (label: String, text: String) -> Unit,
) {
    val colors = MuxTheme.colors
    val reducedMotion = MuxTheme.reducedMotion
    val active = tools.any { it.state == ToolCallState.PENDING || it.state == ToolCallState.RUNNING }
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 38.dp)
                .clickable(onClick = onToggle)
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                if (expanded) Icons.Outlined.KeyboardArrowDown else Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = if (expanded) "收起探索步骤" else "展开探索步骤",
                tint = colors.fg2,
                modifier = Modifier.size(16.dp),
            )
            Text(
                if (active) "正在探索 (${tools.size} 步)" else "已完成探索 · ${tools.size} 步",
                style = MaterialTheme.typography.labelMedium,
                color = colors.fg1,
                modifier = Modifier.weight(1f),
            )
            if (active) SquareStepIndicator(color = colors.cobalt, blockSize = 4.dp, gap = 2.dp, blockCount = 3)
        }
        AnimatedVisibility(
            visible = expanded,
            enter = if (reducedMotion) fadeIn(tween(1)) else expandVertically(tween(MuxMotion.fastMs)) + fadeIn(tween(MuxMotion.fastMs)),
            exit = if (reducedMotion) fadeOut(tween(1)) else shrinkVertically(tween(MuxMotion.exitMs)) + fadeOut(tween(MuxMotion.exitMs)),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 10.dp, top = 2.dp, bottom = 4.dp)
                    .border(BorderStroke(1.dp, colors.line), Square)
                    .background(colors.bg0, Square)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                tools.forEach { t ->
                    ToolCallCard(entry = t, onPreviewImage = onPreviewImage, onCopy = onCopy, compact = true)
                }
            }
        }
    }
}

private fun toolVerbLabel(entry: TimelineEntry.ToolCall): String {
    val running = entry.state == ToolCallState.PENDING || entry.state == ToolCallState.RUNNING
    return when (entry.kind) {
        ToolCallKind.READ -> if (running) "正在读取" else "读取"
        ToolCallKind.SEARCH -> if (running) "正在搜索" else "搜索"
        ToolCallKind.EDIT -> if (running) "正在编辑" else "编辑"
        ToolCallKind.WRITE -> if (running) "正在写入" else "写入"
        ToolCallKind.BASH -> if (running) "正在运行" else "运行"
        ToolCallKind.FETCH -> if (running) "正在抓取" else "抓取"
        ToolCallKind.THINK -> if (running) "正在思考" else "思考"
        ToolCallKind.OTHER -> entry.name.ifBlank { "工具" }
    }
}

@Composable
private fun ToolCallCard(
    entry: TimelineEntry.ToolCall,
    onPreviewImage: (ChatAttachment) -> Unit,
    onCopy: (label: String, text: String) -> Unit,
    compact: Boolean = false,
) {
    val colors = MuxTheme.colors
    val hasExpandableDetail = entry.diff != null || !entry.output.isNullOrBlank()
    var outputExpanded by remember(entry.id) { mutableStateOf(entry.isError) }
    val running = entry.state == ToolCallState.PENDING || entry.state == ToolCallState.RUNNING
    val failed = entry.isError || entry.state == ToolCallState.FAILED || (entry.exitCode != null && entry.exitCode != 0)
    val statusColor = when {
        failed -> colors.red
        running -> colors.cobalt
        else -> colors.green
    }
    val verb = toolVerbLabel(entry)
    val summary = remember(entry.id, entry.title, entry.input, entry.locations) { toolSummary(entry) }
    val durationLabel = entry.durationMs?.takeIf { it > 0 }?.let { ms ->
        if (ms >= 1000) "${"%.1f".format(ms / 1000.0)}s" else "${ms}ms"
    }

    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .then(
                    if (hasExpandableDetail) Modifier.clickable { outputExpanded = !outputExpanded } else Modifier,
                )
                .padding(vertical = if (compact) 3.dp else 5.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.padding(top = 6.dp).size(7.dp).background(statusColor, Square))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        verb,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = if (failed) colors.red else colors.fg0,
                    )
                    if (entry.kind != ToolCallKind.OTHER && entry.name.isNotBlank() && entry.name.lowercase() != verb.lowercase()) {
                        Text(
                            entry.name,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.fg2,
                            fontFamily = MonoFamily,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    entry.exitCode?.takeIf { it != 0 }?.let { code ->
                        Box(
                            Modifier
                                .background(colors.errorBg, Square)
                                .border(BorderStroke(1.dp, colors.errorLine), Square)
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                        ) {
                            Text(
                                "exit $code",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.errorFg,
                                fontFamily = MonoFamily,
                            )
                        }
                    }
                    if (durationLabel != null) {
                        Text(
                            durationLabel,
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = TabularNumberFeature),
                            color = colors.fg2,
                            fontFamily = MonoFamily,
                        )
                    }
                    if (hasExpandableDetail) {
                        Icon(
                            if (outputExpanded) Icons.Outlined.KeyboardArrowDown else Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                            contentDescription = if (outputExpanded) "收起输出" else "展开输出",
                            tint = colors.fg2,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                if (summary.isNotBlank()) {
                    Text(
                        summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (failed) colors.errorFg else colors.fg1,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (entry.attachments.isNotEmpty()) {
            AttachmentImageStrip(
                attachments = entry.attachments,
                onPreviewImage = onPreviewImage,
                modifier = Modifier.fillMaxWidth().padding(start = 15.dp, top = 4.dp, bottom = 4.dp),
            )
        }

        if (outputExpanded && hasExpandableDetail) {
            Column(
                Modifier.fillMaxWidth().padding(start = 15.dp, top = 4.dp, bottom = 4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                entry.diff?.let { diff -> UnifiedDiffCard(diff) }
                entry.output?.takeIf { it.isNotBlank() }?.let { out ->
                    Surface(
                        shape = Square,
                        color = if (failed) colors.errorBg else colors.codeBg,
                        border = BorderStroke(1.dp, if (failed) colors.errorLine else colors.line),
                    ) {
                        Column {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .background(if (failed) colors.errorBg else colors.codeHeader)
                                    .padding(start = 10.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("输出", style = MaterialTheme.typography.labelSmall, color = if (failed) colors.errorFg else colors.fg2)
                                Row(
                                    Modifier
                                        .heightIn(min = 32.dp)
                                        .clickable { onCopy("工具输出", out) }
                                        .padding(horizontal = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(Icons.Outlined.ContentCopy, null, tint = colors.fg2, modifier = Modifier.size(13.dp))
                                    Text("复制", style = MaterialTheme.typography.labelSmall, color = colors.fg2)
                                }
                            }
                            HorizontalDivider(color = if (failed) colors.errorLine else colors.line)
                            Box(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 8.dp)) {
                                Text(
                                    out.take(4000),
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontFamily = MonoFamily,
                                        lineHeight = 20.sp,
                                    ),
                                    color = if (failed) colors.errorFg else colors.fg1,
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
private fun UnifiedDiffCard(diff: ToolDiff) {
    val colors = MuxTheme.colors
    val lines = remember(diff.oldText, diff.newText) {
        computeUnifiedDiffLines(diff.oldText, diff.newText, maxLines = 120)
    }
    Column(
        Modifier
            .fillMaxWidth()
            .border(BorderStroke(1.dp, colors.line), Square)
            .background(colors.bg1, Square),
    ) {
        diff.path?.let { path ->
            Text(
                path,
                style = MaterialTheme.typography.labelSmall,
                color = colors.fg1,
                fontFamily = MonoFamily,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.codeHeader)
                    .padding(horizontal = 9.dp, vertical = 5.dp),
            )
            HorizontalDivider(color = colors.line)
        }
        Column(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp)) {
            lines.forEach { line ->
                val (bg, fg, prefix) = when (line.op) {
                    DiffOp.ADD -> Triple(colors.greenBg, colors.green, "+")
                    DiffOp.DEL -> Triple(colors.errorBg, colors.errorFg, "-")
                    DiffOp.CONTEXT -> Triple(Color.Transparent, colors.fg2, " ")
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(bg)
                        .padding(horizontal = 8.dp, vertical = 1.dp),
                ) {
                    Text(
                        "${line.lineNum?.toString()?.padStart(3) ?: "   "} $prefix ${line.text}",
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = MonoFamily,
                            fontSize = 12.sp,
                            lineHeight = 19.sp,
                        ),
                        color = fg,
                    )
                }
            }
        }
    }
}

@Composable
private fun PlanCard(entry: TimelineEntry.Plan) {
    val colors = MuxTheme.colors
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = Square,
        color = colors.bg0,
        border = BorderStroke(1.dp, colors.line),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("执行计划", style = MaterialTheme.typography.labelMedium, color = colors.cobalt, fontWeight = FontWeight.SemiBold)
            entry.entries.forEach { item ->
                val (marker, color) = when (item.status) {
                    PlanEntryStatus.COMPLETED -> "[x]" to colors.green
                    PlanEntryStatus.IN_PROGRESS -> "[▸]" to colors.cobalt
                    PlanEntryStatus.PENDING -> "[ ]" to colors.fg2
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(marker, style = MaterialTheme.typography.bodySmall, color = color, fontFamily = MonoFamily)
                    Text(item.content, style = MaterialTheme.typography.bodySmall, color = colors.fg0)
                }
            }
        }
    }
}

@Composable
private fun NoticeCard(entry: TimelineEntry.Notice) {
    val colors = MuxTheme.colors
    val (bg, fg, border) = when (entry.level) {
        NoticeLevel.ERROR -> Triple(colors.errorBg, colors.errorFg, colors.errorLine)
        NoticeLevel.WARNING -> Triple(colors.warningBg, colors.warningFg, colors.warningLine)
        NoticeLevel.COMPACTION -> Triple(colors.bg2, colors.fg1, colors.controlLine)
        NoticeLevel.INFO -> Triple(colors.bg0, colors.fg1, colors.line)
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = Square,
        color = bg,
        border = BorderStroke(1.dp, border),
    ) {
        Text(
            entry.text,
            style = MaterialTheme.typography.bodySmall,
            color = fg,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
        )
    }
}

internal fun filterMobileSlashCommands(
    available: List<ChatSlashCommand>,
    query: String,
): List<ChatSlashCommand> {
    val builtins = buildList {
        if (available.none { it.name == "clear" }) {
            add(ChatSlashCommand(name = "clear", description = "清空当前上下文", kind = "command"))
        }
        if (available.none { it.name == "compact" }) {
            add(ChatSlashCommand(name = "compact", description = "压缩对话上下文", kind = "command"))
        }
        if (available.none { it.name == "abort" }) {
            add(ChatSlashCommand(name = "abort", description = "中止当前生成", kind = "builtin"))
        }
    }
    val combined = available + builtins
    val q = query.trim().lowercase()
    if (q.isEmpty()) return combined
    return combined
        .filter {
            it.name.lowercase().contains(q) ||
                it.description.orEmpty().lowercase().contains(q)
        }
        .sortedBy {
            when {
                it.name.lowercase() == q -> 0
                it.name.lowercase().startsWith(q) -> 1
                else -> 2
            }
        }
}

internal fun formatCompactTokens(tokens: Long): String = when {
    tokens >= 1_000_000 -> "${"%.1f".format(tokens / 1_000_000.0)}M"
    tokens >= 1_000 -> "${"%.1f".format(tokens / 1_000.0)}k"
    else -> tokens.toString()
}

internal fun formatMessageUsage(usage: MessageUsage): String {
    val parts = ArrayList<String>(4)
    val total = if (usage.totalTokens > 0) usage.totalTokens else usage.inputTokens + usage.outputTokens
    if (total > 0) {
        parts.add("${formatCompactTokens(usage.inputTokens)}↑ ${formatCompactTokens(usage.outputTokens)}↓")
    }
    usage.durationMs?.takeIf { it > 0 }?.let { ms ->
        parts.add(if (ms >= 1000) "${"%.1f".format(ms / 1000.0)}s" else "${ms}ms")
    }
    usage.costUsd?.takeIf { it > 0.0 }?.let { cost ->
        parts.add("$${"%.4f".format(cost)}")
    }
    return parts.joinToString(" · ")
}

private fun toolSummary(entry: TimelineEntry.ToolCall): String {
    entry.title?.takeIf { it.isNotBlank() }?.let { return it }
    val obj = entry.input as? JsonObject
    if (obj != null) {
        listOf(
            "CommandLine",
            "AbsolutePath",
            "TargetFile",
            "Query",
            "SearchPath",
            "path",
            "file_path",
            "filePath",
            "file",
            "command",
            "cmd",
            "pattern",
            "query",
            "url",
            "description",
        ).forEach { key ->
            val v = (obj[key] as? JsonPrimitive)?.content
            if (!v.isNullOrBlank()) return v
        }
        val questions = obj["questions"] as? JsonArray
        if (questions != null) {
            for (item in questions) {
                val q = ((item as? JsonObject)?.get("question") as? JsonPrimitive)?.content?.trim()
                if (!q.isNullOrBlank()) return q
            }
        }
    }
    return entry.locations.firstOrNull().orEmpty()
}
