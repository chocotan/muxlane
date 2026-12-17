package com.muxlane.android.ui.workspace

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.NotificationsActive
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.muxlane.android.MonoFamily
import com.muxlane.android.MuxTheme
import com.muxlane.android.R
import com.muxlane.android.Square
import com.muxlane.android.TabularNumberFeature
import com.muxlane.android.ui.chat.parseApprovalPrompt
import muxlane.chat.ApprovalReply
import muxlane.chat.PendingApproval
import muxlane.protocol.Snapshot

@Composable
internal fun ApprovalsInboxCard(
    approvals: List<PendingApproval>,
    snapshot: Snapshot?,
    onOpenAgent: (String) -> Unit,
    onApprove: (PendingApproval, ApprovalReply) -> Unit,
) {
    val colors = MuxTheme.colors
    val haptic = LocalHapticFeedback.current
    Surface(
        shape = Square,
        color = colors.bg1,
        border = BorderStroke(1.dp, colors.controlLine),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Box(Modifier.fillMaxWidth().height(2.dp).background(colors.cobalt))
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(Icons.Outlined.NotificationsActive, null, tint = colors.cobalt, modifier = Modifier.size(16.dp))
                    Text(
                        stringResource(R.string.needs_you),
                        style = MaterialTheme.typography.labelLarge,
                        color = colors.fg0,
                    )
                    Box(
                        Modifier
                            .background(colors.accentBg, Square)
                            .border(BorderStroke(1.dp, colors.accentBorder), Square)
                            .padding(horizontal = 6.dp, vertical = 1.dp),
                    ) {
                        Text(
                            approvals.size.toString(),
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = TabularNumberFeature),
                            color = colors.cobalt,
                            fontFamily = MonoFamily,
                        )
                    }
                }
                approvals.take(3).forEach { approval ->
                    val agentName = snapshot?.agents?.find { it.id == approval.agent }?.title ?: approval.agent
                    val parsed = parseApprovalPrompt(approval)
                    Surface(shape = Square, color = colors.bg0, border = BorderStroke(1.dp, colors.line)) {
                        Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Box(
                                    Modifier
                                        .background(if (parsed.isQuestion) colors.accentBg else colors.warningBg, Square)
                                        .border(
                                            BorderStroke(
                                                1.dp,
                                                if (parsed.isQuestion) colors.accentBorder else colors.warningLine,
                                            ),
                                            Square,
                                        )
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                ) {
                                    Text(
                                        parsed.badge,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (parsed.isQuestion) colors.cobalt else colors.warningFg,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                                Text(
                                    "$agentName · ${parsed.questionTitle}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.fg0,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (parsed.isQuestion || parsed.useListLayout) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = { onOpenAgent(approval.agent) },
                                        shape = Square,
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = colors.accent,
                                            contentColor = colors.onAccent,
                                        ),
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                        modifier = Modifier.heightIn(min = 40.dp),
                                    ) { Text("前往回答", fontSize = 13.sp) }
                                    OutlinedButton(
                                        onClick = {
                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                            onApprove(approval, ApprovalReply.Cancel)
                                        },
                                        shape = Square,
                                        border = BorderStroke(1.dp, colors.controlLine),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                        modifier = Modifier.heightIn(min = 40.dp),
                                    ) { Text("取消", color = colors.fg1, fontSize = 13.sp) }
                                }
                            } else {
                                val allowOption = approval.options.firstOrNull {
                                    val k = it.kind.orEmpty().lowercase()
                                    "reject" !in k && "deny" !in k
                                }
                                val denyOption = approval.options.firstOrNull {
                                    val k = it.kind.orEmpty().lowercase()
                                    "reject" in k || "deny" in k
                                }
                                val allowReply = allowOption?.let { ApprovalReply.SelectedOption(it.optionId) } ?: ApprovalReply.Confirm(true)
                                val denyReply = denyOption?.let { ApprovalReply.SelectedOption(it.optionId) } ?: ApprovalReply.Confirm(false)
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Button(
                                        onClick = {
                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                            onApprove(approval, allowReply)
                                        },
                                        shape = Square,
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = colors.accent,
                                            contentColor = colors.onAccent,
                                        ),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                        modifier = Modifier.heightIn(min = 40.dp),
                                    ) { Text(allowOption?.label ?: stringResource(R.string.approve_allow), fontSize = 13.sp) }
                                    OutlinedButton(
                                        onClick = {
                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                            onApprove(approval, denyReply)
                                        },
                                        shape = Square,
                                        border = BorderStroke(1.dp, colors.red),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                        modifier = Modifier.heightIn(min = 40.dp),
                                    ) { Text(denyOption?.label ?: stringResource(R.string.approve_deny), color = colors.red, fontSize = 13.sp) }
                                    Spacer(Modifier.weight(1f))
                                    TextButton(
                                        onClick = { onOpenAgent(approval.agent) },
                                        shape = Square,
                                        modifier = Modifier.heightIn(min = 40.dp),
                                    ) { Text("查看", fontSize = 13.sp, color = colors.cobalt) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
