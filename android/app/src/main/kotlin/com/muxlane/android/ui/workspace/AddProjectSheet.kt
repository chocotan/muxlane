package com.muxlane.android.ui.workspace

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Label
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.muxlane.android.MonoFamily
import com.muxlane.android.MuxTheme
import com.muxlane.android.R
import com.muxlane.android.Square
import com.muxlane.android.UiState
import com.muxlane.android.ui.components.ErrorPanel
import com.muxlane.android.ui.components.MuxSheetFrame
import com.muxlane.android.ui.components.SquareStepIndicator

@Composable
internal fun AddProjectSheet(
    state: UiState,
    onAdd: (path: String, name: String?, createIfMissing: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MuxTheme.colors
    var path by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var createIfMissing by remember { mutableStateOf(false) }
    val canSubmit = path.trim().isNotEmpty() && !state.addingProject

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = colors.cobalt,
        unfocusedBorderColor = colors.controlLine,
        focusedLabelColor = colors.cobalt,
        unfocusedLabelColor = colors.fg2,
        cursorColor = colors.cobalt,
        focusedTextColor = colors.fg0,
        unfocusedTextColor = colors.fg0,
    )

    MuxSheetFrame(
        onDismiss = onDismiss,
        title = stringResource(R.string.add_project),
        subtitle = state.pairing?.machineName ?: state.pairing?.hostId,
        footer = {
            Button(
                onClick = { onAdd(path, name, createIfMissing) },
                enabled = canSubmit,
                shape = Square,
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.accent,
                    contentColor = colors.onAccent,
                    disabledContainerColor = colors.bg2,
                    disabledContentColor = colors.fg2,
                ),
                modifier = Modifier.fillMaxWidth().height(48.dp),
            ) {
                if (state.addingProject) {
                    SquareStepIndicator(color = colors.onAccent)
                    Spacer(Modifier.width(8.dp))
                    Text("正在添加…")
                } else {
                    Text("添加到工作区", style = MaterialTheme.typography.labelLarge)
                }
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(
                value = path,
                onValueChange = { path = it },
                label = { Text("远端目录路径 *") },
                placeholder = { Text("~/workspace/my-repo", color = colors.fg2, fontFamily = MonoFamily) },
                supportingText = { Text("支持绝对路径或以 ~/ 开头的路径", color = colors.fg2) },
                leadingIcon = { Icon(Icons.Outlined.CreateNewFolder, null, tint = colors.fg2) },
                textStyle = TextStyle(fontFamily = MonoFamily, fontSize = 14.sp, color = colors.fg0),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                singleLine = true,
                shape = Square,
                colors = fieldColors,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("显示名称（可选）") },
                placeholder = { Text("默认取目录名", color = colors.fg2) },
                leadingIcon = { Icon(Icons.AutoMirrored.Outlined.Label, null, tint = colors.fg2) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (canSubmit) onAdd(path, name, createIfMissing) }),
                singleLine = true,
                shape = Square,
                colors = fieldColors,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .background(colors.bg0, Square)
                    .border(BorderStroke(1.dp, colors.line), Square)
                    .clickable { createIfMissing = !createIfMissing }
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(
                    checked = createIfMissing,
                    onCheckedChange = { createIfMissing = it },
                    colors = CheckboxDefaults.colors(
                        checkedColor = colors.cobalt,
                        uncheckedColor = colors.controlLine,
                        checkmarkColor = colors.onAccent,
                    ),
                )
                Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                    Text("目录不存在时自动创建", style = MaterialTheme.typography.bodySmall, color = colors.fg0)
                    Text("自动在远端主机上 mkdir -p 该目录", style = MaterialTheme.typography.labelSmall, color = colors.fg2)
                }
            }
            ErrorPanel(state.addProjectError)
        }
    }
}
