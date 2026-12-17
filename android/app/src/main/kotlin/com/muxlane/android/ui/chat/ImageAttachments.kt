package com.muxlane.android.ui.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.util.LruCache
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ZoomIn
import androidx.compose.material.icons.outlined.ZoomOutMap
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.muxlane.android.MonoFamily
import com.muxlane.android.MuxTheme
import com.muxlane.android.Square
import com.muxlane.android.TabularNumberFeature
import com.muxlane.android.ui.components.SquareStepIndicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import muxlane.chat.ChatAttachment
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

private val decodedBitmapCache = object : LruCache<Int, ImageBitmap>(24) {}

@Composable
internal fun rememberDecodedAttachmentBitmap(dataB64: String?): ImageBitmap? {
    val cacheKey = remember(dataB64) {
        if (dataB64.isNullOrBlank()) 0 else dataB64.hashCode() * 31 + dataB64.length
    }
    var bitmap by remember(dataB64) {
        mutableStateOf(if (cacheKey != 0) decodedBitmapCache.get(cacheKey) else null)
    }
    LaunchedEffect(dataB64, cacheKey) {
        if (dataB64.isNullOrBlank()) {
            bitmap = null
            return@LaunchedEffect
        }
        if (bitmap != null) return@LaunchedEffect
        val decoded = withContext(Dispatchers.Default) {
            runCatching {
                val bytes = Base64.decode(dataB64, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            }.getOrNull()
        }
        if (decoded != null) {
            decodedBitmapCache.put(cacheKey, decoded)
            bitmap = decoded
        }
    }
    return bitmap
}

internal suspend fun encodePickedImageAttachment(
    context: Context,
    uri: Uri,
    maxEdgePx: Int = 1600,
): ChatAttachment? = withContext(Dispatchers.IO) {
    runCatching {
        val resolver = context.contentResolver
        val displayName = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }?.takeIf { it.isNotBlank() } ?: "image_${System.currentTimeMillis()}.jpg"

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val srcMax = max(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (srcMax > 0 && srcMax / sample > maxEdgePx * 2) {
            sample *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
            ?: return@withContext null

        val scaled = if (max(raw.width, raw.height) > maxEdgePx) {
            val ratio = maxEdgePx.toFloat() / max(raw.width, raw.height).toFloat()
            val w = (raw.width * ratio).roundToInt().coerceAtLeast(1)
            val h = (raw.height * ratio).roundToInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(raw, w, h, true).also {
                if (it !== raw) raw.recycle()
            }
        } else {
            raw
        }

        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 86, out)
        scaled.recycle()
        val bytes = out.toByteArray()
        ChatAttachment(
            name = if (displayName.endsWith(".jpg", true) || displayName.endsWith(".jpeg", true)) displayName else "$displayName.jpg",
            mimeType = "image/jpeg",
            dataB64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
        )
    }.getOrNull()
}

@Composable
internal fun AttachmentImageStrip(
    attachments: List<ChatAttachment>,
    onPreviewImage: (ChatAttachment) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (attachments.isEmpty()) return
    val colors = MuxTheme.colors
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        attachments.forEach { att ->
            val hasB64 = !att.dataB64.isNullOrBlank()
            val bitmap = rememberDecodedAttachmentBitmap(att.dataB64)
            if (hasB64) {
                Surface(
                    shape = Square,
                    color = colors.bg1,
                    border = BorderStroke(1.dp, colors.line),
                    modifier = Modifier.clickable(enabled = bitmap != null) { onPreviewImage(att) },
                ) {
                    Column(Modifier.padding(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (bitmap != null) {
                            Image(
                                bitmap = bitmap,
                                contentDescription = att.name,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 84.dp, max = 240.dp)
                                    .background(colors.bg0, Square),
                            )
                        } else {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(100.dp)
                                    .background(colors.bg0, Square),
                                contentAlignment = Alignment.Center,
                            ) {
                                SquareStepIndicator(color = colors.cobalt)
                            }
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                att.name,
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.fg2,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Icon(Icons.Outlined.ZoomIn, null, tint = colors.cobalt, modifier = Modifier.size(13.dp))
                                Text("点击缩放查看", style = MaterialTheme.typography.labelSmall, color = colors.cobalt)
                            }
                        }
                    }
                }
            } else {
                Surface(
                    shape = Square,
                    color = colors.bg2,
                    border = BorderStroke(1.dp, colors.line),
                ) {
                    Text(
                        att.path ?: att.name,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.fg1,
                        fontFamily = MonoFamily,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun ImageLightboxDialog(
    attachment: ChatAttachment,
    onDismiss: () -> Unit,
) {
    val colors = MuxTheme.colors
    val bitmap = rememberDecodedAttachmentBitmap(attachment.dataB64)
    var scale by remember(attachment) { mutableFloatStateOf(1f) }
    var offset by remember(attachment) { mutableStateOf(Offset.Zero) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .background(Color(0xF2080A0E))
                .statusBarsPadding(),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(colors.bg1)
                    .padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        attachment.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.fg0,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "${attachment.mimeType} · ${(scale * 100).roundToInt()}% · 双击或双指缩放",
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = TabularNumberFeature),
                        color = colors.fg2,
                        fontFamily = MonoFamily,
                    )
                }
                if (scale > 1.02f) {
                    IconButton(
                        onClick = {
                            scale = 1f
                            offset = Offset.Zero
                        },
                        modifier = Modifier.size(44.dp),
                    ) {
                        Icon(Icons.Outlined.ZoomOutMap, contentDescription = "重置缩放", tint = colors.fg1)
                    }
                }
                IconButton(onClick = onDismiss, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Outlined.Close, contentDescription = "关闭大图", tint = colors.fg0)
                }
            }
            HorizontalDivider(color = colors.line)
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clipToBounds()
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (scale > 1.2f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                } else {
                                    scale = 2.5f
                                }
                            },
                        )
                    }
                    .pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val nextScale = (scale * zoom).coerceIn(1f, 4.5f)
                            scale = nextScale
                            offset = if (nextScale <= 1.02f) {
                                Offset.Zero
                            } else {
                                Offset(
                                    (offset.x + pan.x).coerceIn(-1200f, 1200f),
                                    (offset.y + pan.y).coerceIn(-1200f, 1200f),
                                )
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = attachment.name,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(12.dp)
                            .graphicsLayer(
                                scaleX = scale,
                                scaleY = scale,
                                translationX = offset.x,
                                translationY = offset.y,
                            ),
                    )
                } else {
                    SquareStepIndicator(color = Color.White)
                }
            }
        }
    }
}
