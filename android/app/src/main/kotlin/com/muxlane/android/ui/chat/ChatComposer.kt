package com.muxlane.android.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.muxlane.android.MonoFamily
import com.muxlane.android.MuxMotion
import com.muxlane.android.MuxTheme
import com.muxlane.android.R
import com.muxlane.android.Square
import com.muxlane.android.TabularNumberFeature
import muxlane.chat.ApprovalReply
import muxlane.chat.BackgroundJob
import muxlane.chat.ChatAttachment
import muxlane.chat.ChatSlashCommand
import muxlane.chat.PendingApproval
import muxlane.chat.QueuedMessage
import muxlane.chat.SessionGoal
import muxlane.chat.SessionStats
import muxlane.chat.SessionSubagent
import muxlane.chat.SessionTask
import muxlane.chat.StreamingBehavior

@Composable
internal fun InlineApprovalBanner(
    approval: PendingApproval,
    queueTotal: Int,
    onReply: (ApprovalReply) -> Unit,
) {
    val colors = MuxTheme.colors
    val haptic = LocalHapticFeedback.current
    var replyText by remember(approval.id) { mutableStateOf(approval.prefill.orEmpty()) }
    val parsed = remember(approval) { parseApprovalPrompt(approval) }
    val selectedIndices = remember(parsed.isMultiSelectInput, replyText) {
        if (!parsed.isMultiSelectInput) {
            emptySet()
        } else {
            val tokens = replyText.trim().split(Regex("[,\\s]+")).filter { it.isNotEmpty() }
            if (tokens.all { tok -> tok.all { it.isDigit() } }) tokens.toSet() else emptySet()
        }
    }
    val accentColor = if (parsed.isQuestion) colors.cobalt else colors.yellow
    val badgeBg = if (parsed.isQuestion) colors.accentBg else colors.warningBg
    val badgeBorder = if (parsed.isQuestion) colors.accentBorder else colors.warningLine
    val badgeFg = if (parsed.isQuestion) colors.cobalt else colors.warningFg
    val showTextInput = parsed.isInputOnly || approval.prefill != null
    val showConfirmFallback = !parsed.isInputOnly && parsed.options.isEmpty()

    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        shape = Square,
        color = colors.bg1,
        border = BorderStroke(1.dp, colors.controlLine),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Box(Modifier.fillMaxWidth().height(2.dp).background(accentColor))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.bg2)
                    .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .background(badgeBg, Square)
                        .border(BorderStroke(1.dp, badgeBorder), Square)
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                ) {
                    Text(
                        parsed.badge,
                        style = MaterialTheme.typography.labelSmall,
                        color = badgeFg,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (queueTotal > 1) {
                    Box(
                        modifier = Modifier
                            .background(colors.bg1, Square)
                            .border(BorderStroke(1.dp, colors.line), Square)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(
                            "1/$queueTotal",
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = TabularNumberFeature),
                            color = colors.fg2,
                            fontFamily = MonoFamily,
                        )
                    }
                }
                approval.toolName?.takeIf { it.isNotBlank() }?.let { tool ->
                    Box(
                        modifier = Modifier
                            .background(colors.bg1, Square)
                            .border(BorderStroke(1.dp, colors.line), Square)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(
                            tool,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.fg2,
                            fontFamily = MonoFamily,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                Box(
                    modifier = Modifier
                        .heightIn(min = 36.dp)
                        .background(colors.bg1, Square)
                        .border(BorderStroke(1.dp, colors.controlLine), Square)
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onReply(ApprovalReply.Cancel)
                        }
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Icon(Icons.Outlined.Close, contentDescription = "取消", tint = colors.fg2, modifier = Modifier.size(14.dp))
                        Text("取消", style = MaterialTheme.typography.labelSmall, color = colors.fg1)
                    }
                }
            }
            HorizontalDivider(color = colors.line)

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 340.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = parsed.questionTitle,
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.fg0,
                )

                approval.message?.takeIf { it.isNotBlank() }?.let { msg ->
                    Text(msg, style = MaterialTheme.typography.bodySmall, color = colors.fg1)
                }

                approval.commandOrInput?.takeIf { it.isNotBlank() }?.let { cmd ->
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .background(colors.codeBg, Square)
                            .border(BorderStroke(1.dp, colors.line), Square)
                            .padding(9.dp),
                    ) {
                        Text(
                            cmd,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.fg0,
                            fontFamily = MonoFamily,
                            maxLines = 6,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                parsed.previews.forEach { preview ->
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(colors.codeBg, Square)
                            .border(BorderStroke(1.dp, colors.line), Square),
                    ) {
                        Text(
                            preview.title,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.fg2,
                            fontFamily = MonoFamily,
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(colors.codeHeader)
                                .padding(horizontal = 9.dp, vertical = 5.dp),
                        )
                        HorizontalDivider(color = colors.line)
                        Text(
                            preview.body,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.fg0,
                            fontFamily = MonoFamily,
                            modifier = Modifier.padding(9.dp),
                        )
                    }
                }

                if (parsed.options.isNotEmpty() && parsed.useListLayout) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(colors.bg0, Square)
                            .border(BorderStroke(1.dp, colors.controlLine), Square),
                    ) {
                        parsed.options.forEachIndexed { idx, opt ->
                            if (idx > 0) HorizontalDivider(color = colors.line)
                            PromptOptionRow(
                                option = opt,
                                selected = false,
                                interactive = true,
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onReply(ApprovalReply.SelectedOption(opt.optionId))
                                },
                            )
                        }
                    }
                }

                if (parsed.embeddedOptions.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(colors.bg0, Square)
                            .border(BorderStroke(1.dp, colors.controlLine), Square),
                    ) {
                        parsed.embeddedOptions.forEachIndexed { idx, opt ->
                            if (idx > 0) HorizontalDivider(color = colors.line)
                            val indexToken = opt.indexLabel.orEmpty()
                            val checked = parsed.isMultiSelectInput && indexToken.isNotEmpty() && indexToken in selectedIndices
                            PromptOptionRow(
                                option = opt,
                                selected = checked,
                                interactive = parsed.isMultiSelectInput,
                                onClick = {
                                    if (parsed.isMultiSelectInput && indexToken.isNotEmpty()) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        replyText = toggleMultiSelectNumber(replyText, indexToken)
                                    }
                                },
                            )
                        }
                    }
                }

                if (parsed.options.isNotEmpty() && !parsed.useListLayout) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        parsed.options.forEach { opt ->
                            if (opt.isReject) {
                                OutlinedButton(
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onReply(ApprovalReply.SelectedOption(opt.optionId))
                                    },
                                    shape = Square,
                                    border = BorderStroke(1.dp, colors.red),
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                    modifier = Modifier.heightIn(min = 44.dp),
                                ) { Text(opt.headline, color = colors.red, style = MaterialTheme.typography.labelLarge) }
                            } else {
                                Button(
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onReply(ApprovalReply.SelectedOption(opt.optionId))
                                    },
                                    shape = Square,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = colors.accent,
                                        contentColor = colors.onAccent,
                                    ),
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                    modifier = Modifier.heightIn(min = 44.dp),
                                ) { Text(opt.headline, style = MaterialTheme.typography.labelLarge) }
                            }
                        }
                    }
                }

                if (showConfirmFallback) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onReply(ApprovalReply.Confirm(true))
                            },
                            shape = Square,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.accent,
                                contentColor = colors.onAccent,
                            ),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                            modifier = Modifier.heightIn(min = 44.dp),
                        ) { Text(stringResource(R.string.approve_allow), style = MaterialTheme.typography.labelLarge) }
                        OutlinedButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onReply(ApprovalReply.Confirm(false))
                            },
                            shape = Square,
                            border = BorderStroke(1.dp, colors.red),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                            modifier = Modifier.heightIn(min = 44.dp),
                        ) { Text(stringResource(R.string.approve_deny), color = colors.red, style = MaterialTheme.typography.labelLarge) }
                    }
                }

                parsed.hint?.let { hintText ->
                    Text(hintText, style = MaterialTheme.typography.labelSmall, color = colors.fg2)
                }

                if (showTextInput) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicTextField(
                            value = replyText,
                            onValueChange = { replyText = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodySmall.copy(color = colors.fg0),
                            cursorBrush = SolidColor(colors.cobalt),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 44.dp)
                                .background(colors.bg0, Square)
                                .border(BorderStroke(1.dp, colors.controlLine), Square)
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            decorationBox = { inner ->
                                if (replyText.isEmpty()) {
                                    Text(
                                        if (parsed.isMultiSelectInput) {
                                            "输入选项序号（如 1,3）或自定义内容…"
                                        } else {
                                            stringResource(R.string.approve_reply_hint)
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.fg2,
                                    )
                                }
                                inner()
                            },
                        )
                        Button(
                            onClick = {
                                if (replyText.isNotBlank()) {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    onReply(ApprovalReply.Text(replyText.trim()))
                                }
                            },
                            enabled = replyText.isNotBlank(),
                            shape = Square,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.accent,
                                contentColor = colors.onAccent,
                            ),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                            modifier = Modifier.height(44.dp),
                        ) {
                            Text(stringResource(R.string.approve_reply), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PromptOptionRow(
    option: ParsedPromptOption,
    selected: Boolean,
    interactive: Boolean,
    onClick: () -> Unit,
) {
    val colors = MuxTheme.colors
    val rowBg = when {
        selected -> colors.accentBg
        option.isCustom -> colors.bg2.copy(alpha = 0.65f)
        else -> colors.bg1
    }
    val badgeBg = when {
        selected -> colors.cobalt
        option.isReject -> colors.errorBg
        option.isCustom -> colors.bg2
        else -> colors.bg0
    }
    val badgeBorder = when {
        selected -> colors.cobalt
        option.isReject -> colors.errorLine
        else -> colors.controlLine
    }
    val badgeFg = when {
        selected -> colors.onAccent
        option.isReject -> colors.red
        option.isCustom -> colors.fg2
        else -> colors.fg1
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .background(rowBg)
            .then(if (interactive) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (option.indexLabel != null || option.isCustom || selected) {
            Box(
                modifier = Modifier
                    .padding(top = 1.dp)
                    .size(22.dp)
                    .background(badgeBg, Square)
                    .border(BorderStroke(1.dp, badgeBorder), Square),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    selected -> Icon(Icons.Outlined.Check, null, tint = badgeFg, modifier = Modifier.size(13.dp))
                    option.isCustom -> Icon(Icons.Outlined.Edit, null, tint = badgeFg, modifier = Modifier.size(12.dp))
                    else -> Text(
                        option.indexLabel.orEmpty(),
                        style = MaterialTheme.typography.labelSmall,
                        color = badgeFg,
                        fontFamily = MonoFamily,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = option.headline,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = when {
                    option.isReject -> colors.red
                    option.isCustom -> colors.fg1
                    else -> colors.fg0
                },
            )
            option.description?.takeIf { it.isNotBlank() }?.let { desc ->
                Text(
                    text = desc,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.fg2,
                )
            }
        }
        if (interactive && !selected) {
            Icon(
                Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = null,
                tint = colors.fg2,
                modifier = Modifier.padding(top = 2.dp).size(18.dp),
            )
        }
    }
}

@Composable
internal fun SessionDockStrip(
    goal: SessionGoal?,
    tasks: List<SessionTask>,
    subagents: List<SessionSubagent>,
    backgroundJobs: List<BackgroundJob>,
) {
    val hasContent = goal != null || tasks.isNotEmpty()
    if (!hasContent) return
    val colors = MuxTheme.colors
    val reducedMotion = MuxTheme.reducedMotion
    var expanded by remember { mutableStateOf(false) }
    val doneTasks = tasks.count { it.status == "completed" }
    val progressFraction = if (tasks.isNotEmpty()) (doneTasks.toFloat() / tasks.size.toFloat()).coerceIn(0f, 1f) else 0f

    val summary = buildList {
        if (goal != null) {
            val rounds = if (goal.maxRounds > 0) " ${goal.rounds}/${goal.maxRounds}" else ""
            add("目标: ${goal.objective.take(26)}$rounds")
        }
        if (tasks.isNotEmpty()) add("任务 $doneTasks/${tasks.size}")
    }.joinToString(" · ")

    Column(Modifier.fillMaxWidth().background(colors.bg0)) {
        HorizontalDivider(color = colors.line)
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 40.dp)
                .clickable { expanded = !expanded }
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                if (expanded) Icons.Outlined.KeyboardArrowDown else Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = if (expanded) "收起任务栏" else "展开任务栏",
                tint = colors.cobalt,
                modifier = Modifier.size(16.dp),
            )
            Text(
                summary,
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = TabularNumberFeature),
                color = colors.fg1,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (tasks.isNotEmpty()) {
                // Square linear progress bar (strict 0dp corners)
                Box(
                    Modifier
                        .width(48.dp)
                        .height(5.dp)
                        .background(colors.bg3, Square),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(progressFraction)
                            .height(5.dp)
                            .background(if (doneTasks == tasks.size) colors.green else colors.cobalt, Square),
                    )
                }
            }
        }
        AnimatedVisibility(
            visible = expanded,
            enter = if (reducedMotion) fadeIn(tween(1)) else expandVertically(tween(MuxMotion.fastMs)) + fadeIn(tween(MuxMotion.fastMs)),
            exit = if (reducedMotion) fadeOut(tween(1)) else shrinkVertically(tween(MuxMotion.exitMs)) + fadeOut(tween(MuxMotion.exitMs)),
        ) {
            Column(Modifier.fillMaxWidth()) {
                HorizontalDivider(color = colors.line)
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(colors.bg1)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    goal?.let { g ->
                        val rounds = if (g.maxRounds > 0) " (${g.rounds}/${g.maxRounds})" else ""
                        Text(
                            "目标 [${g.status}]$rounds · ${g.objective}",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.fg0,
                        )
                    }
                    tasks.take(12).forEach { t ->
                        val (mark, color) = when (t.status) {
                            "completed" -> "[x]" to colors.green
                            "in_progress" -> "[▸]" to colors.cobalt
                            else -> "[ ]" to colors.fg2
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(mark, style = MaterialTheme.typography.labelSmall, color = color, fontFamily = MonoFamily)
                            Text(
                                t.activeForm?.takeIf { t.status == "in_progress" && it.isNotBlank() } ?: t.subject,
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.fg1,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    subagents.take(6).forEach { s ->
                        val color = when (s.status) {
                            "completed" -> colors.green
                            "error" -> colors.red
                            "running", "queued" -> colors.cobalt
                            else -> colors.fg2
                        }
                        Text(
                            "子代理 ${s.agent} [${s.status}] · ${s.description}",
                            style = MaterialTheme.typography.bodySmall,
                            color = color,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    backgroundJobs.take(6).forEach { j ->
                        val color = when (j.status) {
                            "completed" -> colors.green
                            "failed" -> colors.red
                            "running" -> colors.cobalt
                            else -> colors.fg2
                        }
                        Text(
                            "后台 ${j.name} [${j.status}] · ${j.description}",
                            style = MaterialTheme.typography.bodySmall,
                            color = color,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun QueuedMessagesStrip(
    messages: List<QueuedMessage>,
    onDelete: (String) -> Unit,
) {
    val colors = MuxTheme.colors
    Column(Modifier.fillMaxWidth().background(colors.bg0)) {
        HorizontalDivider(color = colors.line)
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text("待发送队列 (${messages.size})", style = MaterialTheme.typography.labelSmall, color = colors.fg2)
            messages.forEach { msg ->
                val isSteer = msg.behavior == StreamingBehavior.STEER
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 40.dp)
                        .background(colors.bg1, Square)
                        .border(BorderStroke(1.dp, colors.line), Square)
                        .padding(start = 10.dp, end = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        if (isSteer) "插队" else "排队",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isSteer) colors.cobalt else colors.fg2,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        msg.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.fg0,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { onDelete(msg.id) }, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Outlined.Close, contentDescription = "删除排队消息", tint = colors.fg2, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
    }
}

@Composable
internal fun SlashQuickMenu(
    commands: List<ChatSlashCommand>,
    onPick: (ChatSlashCommand) -> Unit,
) {
    val colors = MuxTheme.colors
    Column(Modifier.fillMaxWidth().background(colors.bg0)) {
        HorizontalDivider(color = colors.line)
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            commands.take(8).forEach { cmd ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 42.dp)
                        .background(colors.bg1, Square)
                        .border(BorderStroke(1.dp, colors.line), Square)
                        .clickable { onPick(cmd) }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "/${cmd.name}",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.fg0,
                        fontFamily = MonoFamily,
                    )
                    val desc = cmd.description
                    if (!desc.isNullOrBlank()) {
                        Text(
                            desc,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.fg2,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    Text(
                        cmd.kind.uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (cmd.kind == "skill") colors.cobalt else colors.fg2,
                        fontFamily = MonoFamily,
                    )
                }
            }
        }
    }
}

@Composable
internal fun PendingAttachmentsStrip(
    attachments: List<ChatAttachment>,
    onRemove: (Int) -> Unit,
) {
    if (attachments.isEmpty()) return
    val colors = MuxTheme.colors
    Column(Modifier.fillMaxWidth().background(colors.bg0)) {
        HorizontalDivider(color = colors.line)
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            attachments.forEachIndexed { idx, att ->
                val bmp = rememberDecodedAttachmentBitmap(att.dataB64)
                Box(
                    Modifier
                        .size(64.dp)
                        .background(colors.bg1, Square)
                        .border(BorderStroke(1.dp, colors.controlLine), Square),
                ) {
                    if (bmp != null) {
                        Image(
                            bitmap = bmp,
                            contentDescription = att.name,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.matchParentSize(),
                        )
                    }
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .size(22.dp)
                            .background(colors.accent.copy(alpha = 0.85f), Square)
                            .clickable { onRemove(idx) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Outlined.Close, contentDescription = "移除图片", tint = colors.onAccent, modifier = Modifier.size(14.dp))
                    }
                }
            }
        }
    }
}

@Composable
internal fun ChatComposerBar(
    draft: TextFieldValue,
    onDraftChange: (TextFieldValue) -> Unit,
    hasPendingAttachments: Boolean,
    inputEnabled: Boolean,
    isStreaming: Boolean,
    steerWhenStreaming: Boolean,
    onToggleSteerMode: () -> Unit,
    contextUsed: Long?,
    contextWindow: Long?,
    costUsd: Double?,
    stats: SessionStats?,
    slashOpen: Boolean,
    onToggleSlash: () -> Unit,
    onPickImage: () -> Unit,
    onSend: (Boolean) -> Unit,
    onAbort: () -> Unit,
) {
    val colors = MuxTheme.colors
    val haptic = LocalHapticFeedback.current
    val canSend = inputEnabled && (draft.text.isNotBlank() || hasPendingAttachments)

    Surface(color = colors.bg1, contentColor = colors.fg0) {
        Column(Modifier.fillMaxWidth()) {
            HorizontalDivider(color = colors.line)
            val hasFooterInfo = contextUsed != null || costUsd != null || (stats != null && stats.turns > 0) || isStreaming
            if (hasFooterInfo) {
                val ctxFraction = if (contextUsed != null && contextWindow != null && contextWindow > 0) {
                    (contextUsed.toFloat() / contextWindow.toFloat()).coerceIn(0f, 1f)
                } else {
                    null
                }
                if (ctxFraction != null) {
                    Box(Modifier.fillMaxWidth().height(2.dp).background(colors.bg2)) {
                        Box(
                            Modifier
                                .fillMaxWidth(ctxFraction)
                                .height(2.dp)
                                .background(if (ctxFraction > 0.82f) colors.yellow else colors.cobalt),
                        )
                    }
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val leftText = buildList {
                        when {
                            contextUsed != null && contextWindow != null && contextWindow > 0 ->
                                add("CTX ${formatCompactTokens(contextUsed)}/${formatCompactTokens(contextWindow)}")
                            contextUsed != null -> add("CTX ${formatCompactTokens(contextUsed)}")
                        }
                        if (stats != null && stats.turns > 0) add("${stats.turns}T")
                        costUsd?.takeIf { it > 0.0 }?.let { add("$${"%.4f".format(it)}") }
                    }.joinToString(" · ")
                    Text(
                        leftText,
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = TabularNumberFeature),
                        color = colors.fg2,
                        fontFamily = MonoFamily,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (isStreaming && inputEnabled) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier
                                    .background(if (steerWhenStreaming) colors.accentBg else colors.bg2, Square)
                                    .border(BorderStroke(1.dp, if (steerWhenStreaming) colors.cobalt else colors.controlLine), Square)
                                    .clickable(onClick = onToggleSteerMode)
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                            ) {
                                Text(
                                    if (steerWhenStreaming) "插队" else "排队",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (steerWhenStreaming) colors.cobalt else colors.fg1,
                                )
                            }
                            if (draft.text.isNotBlank() || hasPendingAttachments) {
                                Box(
                                    Modifier
                                        .background(colors.errorBg, Square)
                                        .border(BorderStroke(1.dp, colors.errorLine), Square)
                                        .clickable {
                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                            onAbort()
                                        }
                                        .padding(horizontal = 8.dp, vertical = 3.dp),
                                ) {
                                    Text(
                                        stringResource(R.string.chat_abort),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.red,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    Modifier
                        .size(44.dp)
                        .background(if (slashOpen) colors.accent else colors.bg0, Square)
                        .border(BorderStroke(1.dp, if (slashOpen) colors.accent else colors.controlLine), Square)
                        .clickable(enabled = inputEnabled, onClick = onToggleSlash),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "/",
                        style = MaterialTheme.typography.titleMedium,
                        color = if (slashOpen) colors.onAccent else if (inputEnabled) colors.fg0 else colors.fg2,
                        fontFamily = MonoFamily,
                    )
                }
                Box(
                    Modifier
                        .size(44.dp)
                        .background(colors.bg0, Square)
                        .border(BorderStroke(1.dp, colors.controlLine), Square)
                        .clickable(enabled = inputEnabled, onClick = onPickImage),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Outlined.AddPhotoAlternate,
                        contentDescription = "添加图片附件",
                        tint = if (inputEnabled) colors.fg1 else colors.fg2,
                        modifier = Modifier.size(20.dp),
                    )
                }
                BasicTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    enabled = inputEnabled,
                    maxLines = 5,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = if (inputEnabled) colors.fg0 else colors.fg2),
                    cursorBrush = SolidColor(colors.cobalt),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 44.dp)
                        .background(colors.bg0, Square)
                        .border(BorderStroke(1.dp, colors.controlLine), Square)
                        .padding(horizontal = 10.dp, vertical = 10.dp),
                    decorationBox = { inner ->
                        if (draft.text.isEmpty()) {
                            Text(
                                if (inputEnabled) stringResource(R.string.chat_input_hint) else "当前会话只读",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.fg2,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        inner()
                    },
                )
                if (isStreaming && !canSend && inputEnabled) {
                    OutlinedButton(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onAbort()
                        },
                        shape = Square,
                        border = BorderStroke(1.dp, colors.red),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier.height(44.dp),
                    ) {
                        Icon(Icons.Outlined.Stop, null, tint = colors.red, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(3.dp))
                        Text(stringResource(R.string.chat_abort), color = colors.red, style = MaterialTheme.typography.labelMedium)
                    }
                } else {
                    Button(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSend(if (isStreaming) steerWhenStreaming else false)
                        },
                        enabled = canSend,
                        shape = Square,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.accent,
                            contentColor = colors.onAccent,
                            disabledContainerColor = colors.bg2,
                            disabledContentColor = colors.fg2,
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier.height(44.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Outlined.Send, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(
                            when {
                                !isStreaming -> stringResource(R.string.chat_send)
                                steerWhenStreaming -> stringResource(R.string.chat_steer)
                                else -> "排队"
                            },
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
        }
    }
}
