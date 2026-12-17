package com.muxlane.android.ui.onboarding

import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.Security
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
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.muxlane.android.MonoFamily
import com.muxlane.android.MuxTheme
import com.muxlane.android.MuxlaneViewModel
import com.muxlane.android.QrScanActivity
import com.muxlane.android.R
import com.muxlane.android.Square
import com.muxlane.android.ToastLevel
import com.muxlane.android.UiState
import com.muxlane.android.parsePairLink
import com.muxlane.android.ui.components.ErrorPanel
import com.muxlane.android.ui.components.SquareStepIndicator

@Composable
internal fun PairOnboardingScreen(
    model: MuxlaneViewModel,
    state: UiState,
) {
    val colors = MuxTheme.colors
    val context = LocalContext.current
    val scan = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val text = result.data?.getStringExtra(QrScanActivity.EXTRA_TEXT)
        if (!text.isNullOrBlank()) {
            applyPairText(model, text)
            model.showToast("已识别配对信息", ToastLevel.SUCCESS)
        }
    }
    val canPair = state.relayUrl.isNotBlank() && state.hostId.isNotBlank() && !state.connecting
    BackHandler(state.pairings.isNotEmpty()) { model.cancelAddMachine() }

    Column(
        Modifier
            .fillMaxSize()
            .background(colors.bg0)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (state.pairings.isNotEmpty()) {
                IconButton(onClick = model::cancelAddMachine, modifier = Modifier.size(48.dp)) {
                    Icon(
                        Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = stringResource(R.string.back),
                        tint = colors.fg0,
                    )
                }
                Spacer(Modifier.width(4.dp))
            }
            Box(
                Modifier
                    .size(40.dp)
                    .background(colors.accent, Square),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "M",
                    color = colors.onAccent,
                    fontFamily = MonoFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 18.sp,
                )
            }
            Spacer(Modifier.width(12.dp))
            Column {
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge, color = colors.fg0)
                Text("Pi RPC · ACP · CLI 远程移动工作台", style = MaterialTheme.typography.labelSmall, color = colors.fg2)
            }
        }

        Spacer(Modifier.height(24.dp))

        Column(
            Modifier
                .fillMaxWidth()
                .widthIn(max = 540.dp)
                .align(Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    stringResource(R.string.connect_workspace),
                    style = MaterialTheme.typography.headlineSmall,
                    color = colors.fg0,
                )
                Text(
                    "在桌面端打开 Muxlane 配对二维码，扫码或粘贴链接即可建立端到端加密通道。",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.fg2,
                )
            }

            // Fast pairing actions card
            Surface(
                shape = Square,
                color = colors.bg1,
                border = BorderStroke(1.dp, colors.controlLine),
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = { scan.launch(QrScanActivity.intent(context)) },
                        shape = Square,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.accent,
                            contentColor = colors.onAccent,
                        ),
                        contentPadding = PaddingValues(vertical = 12.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Outlined.QrCodeScanner, null, modifier = Modifier.size(19.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.scan_qr), style = MaterialTheme.typography.labelLarge)
                    }
                    OutlinedButton(
                        onClick = {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val text = clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                            if (text.isBlank()) {
                                model.showToast("剪贴板为空", ToastLevel.INFO)
                            } else {
                                applyPairText(model, text)
                                model.showToast("已从剪贴板填入", ToastLevel.INFO)
                            }
                        },
                        shape = Square,
                        border = BorderStroke(1.dp, colors.controlLine),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Outlined.ContentPaste, null, tint = colors.fg1, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.paste_pairing), color = colors.fg0)
                    }
                }
            }

            // Manual configuration card
            Surface(
                shape = Square,
                color = colors.bg1,
                border = BorderStroke(1.dp, colors.line),
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("手动配对参数", style = MaterialTheme.typography.labelLarge, color = colors.fg0)
                        Row(
                            Modifier
                                .background(colors.accentBg, Square)
                                .border(BorderStroke(1.dp, colors.accentBorder), Square)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(Icons.Outlined.Lock, null, tint = colors.cobalt, modifier = Modifier.size(11.dp))
                            Text("E2EE + 局域网优先", style = MaterialTheme.typography.labelSmall, color = colors.cobalt)
                        }
                    }

                    val fieldColors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = colors.cobalt,
                        unfocusedBorderColor = colors.controlLine,
                        focusedLabelColor = colors.cobalt,
                        unfocusedLabelColor = colors.fg2,
                        cursorColor = colors.cobalt,
                        focusedTextColor = colors.fg0,
                        unfocusedTextColor = colors.fg0,
                    )

                    OutlinedTextField(
                        value = state.relayUrl,
                        onValueChange = model::setRelay,
                        label = { Text(stringResource(R.string.relay_label)) },
                        placeholder = { Text("wss://relay.example.com", color = colors.fg2, fontFamily = MonoFamily) },
                        supportingText = { Text("支持 wss:// / ws:// / https:// 中继地址", color = colors.fg2) },
                        leadingIcon = { Icon(Icons.Outlined.Dns, null, tint = colors.fg2) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                        singleLine = true,
                        shape = Square,
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    OutlinedTextField(
                        value = state.hostId,
                        onValueChange = model::setHostId,
                        label = { Text(stringResource(R.string.pair_code)) },
                        placeholder = { Text("machine_xxxxxxxx", color = colors.fg2, fontFamily = MonoFamily) },
                        supportingText = { Text("来自桌面端设置页的机器标识", color = colors.fg2) },
                        leadingIcon = { Icon(Icons.Outlined.Security, null, tint = colors.fg2) },
                        textStyle = TextStyle(fontFamily = MonoFamily, fontSize = 15.sp, color = colors.fg0),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { if (canPair) model.pair() }),
                        singleLine = true,
                        shape = Square,
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    ErrorPanel(state.error, onDismiss = model::dismissError)

                    HorizontalDivider(color = colors.line)

                    Button(
                        onClick = model::pair,
                        enabled = canPair,
                        shape = Square,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.accent,
                            contentColor = colors.onAccent,
                            disabledContainerColor = colors.bg2,
                            disabledContentColor = colors.fg2,
                        ),
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                    ) {
                        if (state.connecting) {
                            SquareStepIndicator(color = colors.onAccent)
                            Spacer(Modifier.width(10.dp))
                            Text("正在配对…")
                        } else {
                            Text(stringResource(R.string.pair_secure), style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
    }
}

internal fun applyPairText(model: MuxlaneViewModel, text: String) {
    val value = text.trim()
    parsePairLink(value)?.let { (relay, hostId) ->
        model.setRelay(relay)
        model.setHostId(hostId)
        return
    }
    Regex("""wss?://\S+""").find(value)?.value?.trimEnd(',', ';')?.let(model::setRelay)
    Regex("""machine_[A-Za-z0-9]+""").find(value)?.value?.let(model::setHostId)
}
