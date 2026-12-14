package com.suixing.agent.ui.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import com.suixing.agent.ui.components.SuixingIconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.suixing.agent.R
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
@androidx.compose.runtime.Immutable
data class Attachment(
    val base64: String,
    val label: String,
    val preview: ImageBitmap? = null,
    /** 文件附件的落盘路径（图片为 null）。发送时拼进消息正文 —— 见 [withAttachment]。 */
    val filePath: String? = null,
)


/** What the next question carries along: an image for the model, or a file on disk. */
internal enum class AttachKind { IMAGE, FILE }

private val AttachmentChipShape = RoundedCornerShape(16.dp)
private val AttachmentPreviewClipShape = RoundedCornerShape(12.dp)
private val AttachmentThumbShape = RoundedCornerShape(8.dp)
private val ImageGridTileShape = RoundedCornerShape(10.dp)
private val ImageGridGap = 6.dp
private val ImageGridColumnArrangement = Arrangement.spacedBy(ImageGridGap)
private val ImageGridRowArrangement = Arrangement.spacedBy(ImageGridGap)
private val ImageGridFillWidthModifier = Modifier.fillMaxWidth()
private val ImageGridTileClipModifier = Modifier.aspectRatio(1f).clip(ImageGridTileShape)
private val ImagePreviewScrimColor = Color.Black.copy(alpha = 0.9f)
private val FullSizeModifier = Modifier.fillMaxSize()
private val ImagePreviewScrimModifier = FullSizeModifier
    .background(ImagePreviewScrimColor)
    .preferredFrameRate(FrameRateCategory.High)
private val ImageBlockSpacerModifier = Modifier.height(6.dp)
private val AttachmentChipInnerPaddingModifier = Modifier.padding(start = 8.dp, end = 4.dp, top = 5.dp, bottom = 5.dp)
private val AttachmentChipLabelModifier = Modifier.widthIn(max = 190.dp)
private val AttachmentChipPreviewLabelModifier = AttachmentChipLabelModifier.clearAndSetSemantics {}
private val AttachmentRemoveButtonModifier = Modifier.size(26.dp)
private val AttachmentRemoveIconModifier = Modifier.size(15.dp)
private val AttachmentThumbModifier = Modifier.size(26.dp).clip(AttachmentThumbShape)
private val AttachmentFileIconModifier = Modifier.size(18.dp)
private val AttachmentGapModifier = Modifier.width(8.dp)
private val ToolImageBlockBaseModifier = Modifier
    .fillMaxWidth()
    .heightIn(min = 240.dp, max = 240.dp)
    .clip(AttachmentPreviewClipShape)

/** The chip above the pill: a thumbnail, the name, and a way out of it. */
@Composable
internal fun AttachmentChip(attachment: Attachment, onRemove: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val border = remember(scheme.outlineVariant) {
        BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.6f))
    }
    // The same inset the queue rows and the board above use: the strip and the rows under it are
    // one column of things belonging to the field. 多附件后内缩交给外面那一排 Row（每张 chip 自带
    // 会在一排里叠出参差的间距）。
    Row {
        Surface(
            shape = AttachmentChipShape,
            color = scheme.surfaceContainerHigh,
            border = border,
        ) {
            Row(
                modifier = AttachmentChipInnerPaddingModifier,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val preview = attachment.preview
                var full by remember { mutableStateOf(false) }
                val closeFull = remember { { full = false } }
                // The picture and its name are one tap target; 移除 stays its own button beside
                // them. Making the whole chip clickable would put "preview" and "delete" on the
                // same 26dp of glass, which is how a user deletes what they meant to look at.
                val useMiuix = com.suixing.agent.ui.theme.LocalUseMiuix.current
                val fallbackIndication = remember(useMiuix) { if (useMiuix) null else ripple() }
                val previewIndication = fallbackIndication ?: LocalIndication.current
                val previewClickModifier = if (preview != null) {
                    val previewLabel = "预览图片：" + attachment.label
                    remember(previewIndication, previewLabel) {
                        Modifier
                            .clip(AttachmentPreviewClipShape)
                            .semantics { contentDescription = previewLabel }
                            .clickable(
                                interactionSource = null,
                                indication = previewIndication,
                                role = Role.Button,
                                onClickLabel = previewLabel,
                                onClick = { full = true },
                            )
                    }
                } else {
                    Modifier
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = previewClickModifier,
                ) {
                if (preview != null) {
                    Image(
                        bitmap = preview,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = AttachmentThumbModifier,
                    )
                } else {
                    Icon(
                        imageVector = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_file),
                        contentDescription = null,
                        tint = scheme.onSurfaceVariant,
                        modifier = AttachmentFileIconModifier,
                    )
                }
                Spacer(AttachmentGapModifier)
                Text(
                    text = attachment.label,
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = if (preview != null) AttachmentChipPreviewLabelModifier else AttachmentChipLabelModifier,
                )
                }
                if (full && preview != null) {
                    val cachedPayload = remember(attachment.base64) { ImagePayloadCache.peek(attachment.base64) }
                    val payload by produceState<ByteArray?>(cachedPayload?.bytes, attachment.base64) {
                        if (value != null) return@produceState
                        value = withContext(Dispatchers.Default) {
                            runCatching {
                                val bytes = Base64.decode(attachment.base64, Base64.DEFAULT)
                                ImagePayloadCache.put(attachment.base64, DecodedImagePayload(bytes, imageCacheKey(bytes)))
                                bytes
                            }.getOrNull()
                        }
                    }
                    ImagePreviewBytes(
                        bytes = payload,
                        contentDescription = attachment.label,
                        // 与对话里那张图片预览同一形态（Dialog + 系统遮罩）：用户要的是
                        // 「图1 那个效果」，附件与队列两处都跟它对齐。
                        keepKeyboard = false,
                        onDismiss = closeFull,
                    )
                }
                SuixingIconButton(
                    onClick = onRemove,
                    modifier = AttachmentRemoveButtonModifier,
                    interactionSource = remember { MutableInteractionSource() },
                ) {
                    Icon(
                        imageVector = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_x),
                        contentDescription = "移除附件：" + attachment.label,
                        tint = scheme.onSurfaceVariant,
                        modifier = AttachmentRemoveIconModifier,
                    )
                }
            }
        }
    }
}

/**
 * The draft's `attachmentUri` for a picture taken back out of the queue by 「修改」.
 *
 * A marker, not a uri: the picture lives in the view model's attachment cache and nowhere else, so
 * this exists only to make the composer re-read that cache (its `remember` is keyed on the draft's
 * uri and name). After a restart the cache is empty and the chip is simply absent, which is the
 * honest outcome — the alternative is a draft pointing at a uri that cannot be read.
 */
internal const val QUEUED_ATTACHMENT_URI = "queued://steer-image"

/** What the restored picture is called in the composer's chip. */
internal const val QUEUED_IMAGE_LABEL = "图片"

/** Target width of a queue row's thumbnail, in pixels: the row draws it at 24dp. */
internal const val THUMB_PX = 96

/**
 * Target width for a picture opened from a queue row, in pixels.
 *
 * Larger than any phone's screen is tall, so nothing is lost on the way in, while still leaving the
 * decoder a bound: a 12-megapixel photo decoded at full size is ~48 MB and an OOM on a cheap device.
 */
internal const val FULL_PREVIEW_PX = 2160

/**
 * How many board rows are drawn above the queue — the same three as the queue, for the same
 * reason: this stack sits over the field the user is typing into, and a long plan must not
 * push that field off the screen. The tally covers the items that do not fit.
 */

internal const val ATTACHMENT_MAX_WIDTH = 2048
private const val ATTACHMENT_JPEG_QUALITY = 86

internal fun attachmentSampleSize(width: Int, height: Int, maxEdge: Int = ATTACHMENT_MAX_WIDTH): Int {
    val longest = maxOf(width, height)
    if (longest <= 0 || maxEdge <= 0) return 1
    var scale = 1
    while (longest / (scale * 2) >= maxEdge) {
        scale *= 2
    }
    return scale
}

internal fun readAttachment(context: Context, uri: Uri, kind: AttachKind): Attachment? = when (kind) {
    AttachKind.IMAGE -> decodeImage(context, uri)
    AttachKind.FILE -> importFile(context, uri)
}

internal fun decodeImage(context: Context, uri: Uri, labelOverride: String? = null): Attachment? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null

    val scale = attachmentSampleSize(bounds.outWidth, bounds.outHeight, ATTACHMENT_MAX_WIDTH)
    val options = BitmapFactory.Options().apply { inSampleSize = scale }
    val decoded = context.contentResolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it, null, options)
    } ?: return@runCatching null
    val oriented = applyExifOrientation(context, uri, decoded)
    try {
        bitmapAttachment(oriented, labelOverride ?: displayName(context, uri) ?: "图片")
    } finally {
        if (oriented !== decoded && !decoded.isRecycled) decoded.recycle()
    }
}.getOrNull()

private fun applyExifOrientation(context: Context, uri: Uri, bitmap: Bitmap): Bitmap {
    val orientation = runCatching {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }
    }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
    val matrix = Matrix()
    when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> {
            matrix.postRotate(90f)
            matrix.postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_TRANSVERSE -> {
            matrix.postRotate(270f)
            matrix.postScale(-1f, 1f)
        }
        else -> return bitmap
    }
    return runCatching {
        Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }.getOrDefault(bitmap)
}

/** Camera and gallery both land here: sharp JPEG up to [ATTACHMENT_MAX_WIDTH] on the longest edge. */
internal fun bitmapAttachment(bitmap: Bitmap, label: String = "照片"): Attachment {
    val longest = maxOf(bitmap.width, bitmap.height)
    val scaled = if (longest > ATTACHMENT_MAX_WIDTH) {
        val ratio = ATTACHMENT_MAX_WIDTH.toFloat() / longest
        Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * ratio).toInt().coerceAtLeast(1),
            (bitmap.height * ratio).toInt().coerceAtLeast(1),
            true,
        )
    } else {
        bitmap
    }
    val bytes = java.io.ByteArrayOutputStream()
    scaled.compress(Bitmap.CompressFormat.JPEG, ATTACHMENT_JPEG_QUALITY, bytes)
    val jpegBytes = bytes.toByteArray()
    val thumbnailScale = minOf(1f, 160f / maxOf(scaled.width, scaled.height))
    val thumbnail = if (thumbnailScale < 1f) Bitmap.createScaledBitmap(
        scaled,
        (scaled.width * thumbnailScale).toInt().coerceAtLeast(1),
        (scaled.height * thumbnailScale).toInt().coerceAtLeast(1),
        true,
    ) else scaled
    if (scaled !== bitmap && scaled !== thumbnail && !scaled.isRecycled) {
        scaled.recycle()
    }
    val encoded = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
    // Seed the shared byte cache with the already-compressed JPEG so subsequent previews and
    // chat bubble rendering skip redundant Base64.decode() + SHA-256 hashing on frame 1.
    ImagePayloadCache.put(encoded, DecodedImagePayload(jpegBytes, imageCacheKey(jpegBytes)))
    return Attachment(
        base64 = encoded,
        label = label,
        preview = thumbnail.asImageBitmap(),
    )
}

/**
 * Decodes stored base64 back into a bitmap, off the main thread.
 *
 * Used by the queue row's 24dp thumbnail and by 「修改」, which puts the picture back into the
 * composer: both hold bytes, not a uri, so neither can go through [readAttachment]. Downsampled to
 * about [target] pixels wide, because the callers draw it small and the full JPEG would cost
 * megabytes per row. Null when the bytes are not an image, which every caller treats as "no
 * picture" rather than as an error worth showing.
 */
internal suspend fun decodeAttachment(base64: String, target: Int = 512): Bitmap? =
    withContext(Dispatchers.IO) {
        runCatching {
            val bytes = ImagePayloadCache.peek(base64)?.bytes ?: Base64.decode(base64, Base64.DEFAULT).also { raw ->
                ImagePayloadCache.put(base64, DecodedImagePayload(raw, imageCacheKey(raw)))
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0) return@runCatching null
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= target) sample *= 2
            BitmapFactory.decodeByteArray(
                bytes,
                0,
                bytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample },
            )
        }.getOrNull()
    }

/**
 * A picked file is copied into the app's own folder, because the agent reads absolute
 * paths and a `content://` handle means nothing to it. The path goes into the question.
 */
internal fun importFile(context: Context, uri: Uri): Attachment? = runCatching {
    val name = displayName(context, uri) ?: "文件"
    val inbox = File(context.getExternalFilesDir(null) ?: context.filesDir, "inbox").apply { mkdirs() }
    val target = File(inbox, name)
    context.contentResolver.openInputStream(uri)?.use { input ->
        target.outputStream().use { output -> input.copyTo(output) }
    } ?: return@runCatching null
    Attachment(base64 = "", label = target.absolutePath, filePath = target.absolutePath)
}.getOrNull()

internal fun displayName(context: Context, uri: Uri): String? {
    if (uri.scheme == "file") return uri.lastPathSegment
    return runCatching {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
        }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
}

/**
 * The one full-screen picture viewer: a bubble's screenshot, the attachment chip above the field and
 * a queued line's thumbnail all open this.
 *
 * Shared rather than copied because it is not merely a Dialog: the black scrim, the pinch-and-pan
 * transform and tap-anywhere-to-close are the behaviour the user already knows from the transcript,
 * and a second implementation would drift from it. A `Dialog` and not a focusable overlay, so it
 * cannot take the keyboard away from the field — the same rule the composer's own cards follow.
 */
/**
 * 全屏预览 [bytes]：只在**用户点击**时解码一次（不在滚动路径上）。
 *
 * Coil 负责列表里的缩略显示；全屏要看原图，这里就地解一张交给既有的
 * [ImagePreviewDialog]（黑色遮罩 + 双指缩放 + 点哪关哪，行为不变）。
 */
@Composable
internal fun ImagePreviewBytes(
    bytes: ByteArray?,
    contentDescription: String,
    keepKeyboard: Boolean = false,
    onDismiss: () -> Unit,
) {
    var bitmap by remember(bytes) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(bytes) {
        bitmap = withContext(Dispatchers.Default) {
            // 降采样再解（审计 D-3）：这里原来直接全尺寸 `decodeByteArray`。当前入口写进来的图
            // 已被 [bitmapAttachment] 压到 1280 宽，但历史消息里的 base64 可能是更早版本或别的
            // 来源写下的更大图。只在超过 [PREVIEW_MAX_WIDTH] 时采样 ⇒ 1280 及以下与改动前逐像素
            // 相同（预览观感不变），大图不再按原尺寸进堆。
            bytes?.let { runCatching { decodePreviewBytes(it)?.asImageBitmap() }.getOrNull() }
        }
    }
    bitmap?.let { ImagePreviewDialog(it, contentDescription, keepKeyboard, onDismiss) }
}

/** 全屏预览解图的最长边上限：再大在这个缩放级别也看不出差别，却要付平方级的内存。 */
private const val PREVIEW_MAX_WIDTH = 2048

/**
 * 预览解图的降采样倍数：解出来的最长边**不超过** [PREVIEW_MAX_WIDTH]（2 的幂采样，与
 * [decodeAttachment] 同一套做法）。0 边界（解不出尺寸）按 1 处理。
 *
 * 纯函数、无 Android 依赖，单测见 `ImagePreviewSampleTest`。
 */
internal fun previewSampleSize(width: Int, height: Int): Int {
    val longest = maxOf(width, height)
    if (longest <= 0) return 1
    var sample = 1
    while (longest / sample > PREVIEW_MAX_WIDTH) sample *= 2
    return sample
}

/** 预览用解码：先读边界再按 [previewSampleSize] 采样，避免整张大图进堆。 */
internal fun decodePreviewBytes(bytes: ByteArray): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    return BitmapFactory.decodeByteArray(
        bytes,
        0,
        bytes.size,
        BitmapFactory.Options().apply { inSampleSize = previewSampleSize(bounds.outWidth, bounds.outHeight) },
    )
}

@Composable
internal fun ImagePreviewDialog(
    bitmap: ImageBitmap,
    contentDescription: String,
    /**
     * Draw it without taking window focus, for the two callers that sit right above the field the
     * user is typing in — the attachment chip and the queued rows. A focusable window takes the
     * keyboard away, and the composer would jump under the user's hands for a tap meant to look at a
     * picture. The transcript's own screenshots keep the ordinary dialog.
     */
    keepKeyboard: Boolean = false,
    onDismiss: () -> Unit,
) {
    ImagePreviewFrame(keepKeyboard = keepKeyboard, onDismiss = onDismiss) { modifier ->
        Image(bitmap = bitmap, contentDescription = contentDescription, modifier = modifier)
    }
}

private val ImagePreviewPopupProperties = PopupProperties(focusable = false)

@Composable
internal fun ImagePreviewFrame(
    keepKeyboard: Boolean = false,
    onDismiss: () -> Unit,
    image: @Composable (Modifier) -> Unit,
) {
    // Reading a shot needs the whole screen and a pinch.
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val transformable = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 4f)
        offset = if (scale > 1f) offset + pan else Offset.Zero
    }
    val scrimModifier = remember(onDismiss) {
        ImagePreviewScrimModifier.clickable(
            interactionSource = null,
            indication = null,
            onClick = onDismiss,
        )
    }
    val imageModifier = remember(transformable) {
        FullSizeModifier
            .transformable(transformable)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                val currentOffset = offset
                translationX = currentOffset.x
                translationY = currentOffset.y
            }
    }
    val viewer: @Composable () -> Unit = {
        // 手势返回也要关（用户：「预览图片的时候，手势返回为什么不会关闭图片」）。keepKeyboard 那条
        BackHandler(onBack = onDismiss)
        Box(
            scrimModifier,
            contentAlignment = Alignment.Center,
        ) {
            image(imageModifier)
        }
    }
    if (keepKeyboard) {
        // Focus-less, like the composer's own cards: it cannot see BACK, which is why the scrim
        // above closes on a tap anywhere — the same trade the model sheet makes.
        Popup(properties = ImagePreviewPopupProperties) { viewer() }
    } else {
        Dialog(onDismissRequest = onDismiss) { viewer() }
    }
}

@Composable
internal fun ImageBlock(base64: String) {
    // **图片加载换 Coil 3**（issue #44 第 10 项）：原来这里是手写的 64 行 ——
    // BitmapFactory 手动降采样 + 容量 4 的 LRU（滚出 4 张就丢，滚回来重新解码一张 1080p）。
    // Coil 3 覆盖同样的事并且更强：内存 + 磁盘双缓存、按目标尺寸自动采样、生命周期感知、
    // 解码在它自己的 Dispatcher 上 ⇒ 组合期零阻塞。
    var full by remember { mutableStateOf(false) }
    val context = LocalContext.current
    // 图片是内存里的 base64（不是 URL），解码成字节交给 Coil 当 data：
    // 先查 O(1) 进程级字节缓存，滚动复入视口首帧即命中，不重解 Base64 也不闪灰框。
    val cached = remember(base64) { ImagePayloadCache.peek(base64) }
    val decoded by produceState<DecodedImagePayload?>(cached, base64) {
        if (value != null) return@produceState
        value = withContext(Dispatchers.Default) {
            runCatching {
                val bytes = Base64.decode(base64, Base64.DEFAULT)
                DecodedImagePayload(bytes, imageCacheKey(bytes)).also {
                    ImagePayloadCache.put(base64, it)
                }
            }.getOrNull()
        }
    }
    val bytes = decoded?.bytes
    // **必须包成 ByteBuffer**：Coil 3 的 fetcher 里没有 `ByteArray` 这一种 data 类型
    // （只有 ByteBuffer / File / Uri / String 等）。直接传 ByteArray 编译不报错、
    // 运行时静默不出图 —— 这个坑换成 ByteBuffer 才绕过去。
    // Coil 3.6.3's ByteBufferFetcher reads a slice, leaving this model's position unchanged.
    val request = remember(context, decoded) {
        ImageRequest.Builder(context)
            .data(bytes?.let { java.nio.ByteBuffer.wrap(it).asReadOnlyBuffer() })
            .memoryCacheKey(decoded?.cacheKey)
            .crossfade(false)
            .build()
    }
    val openFull = remember { { full = true } }
    val closeFull = remember { { full = false } }
    val imageIndication = if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        LocalIndication.current
    } else {
        remember { ripple() }
    }
    val surfaceBg = MaterialTheme.colorScheme.surfaceContainerHigh
    val imageModifier = remember(surfaceBg, imageIndication, openFull) {
        ToolImageBlockBaseModifier
            .background(surfaceBg)
            .clickable(
                interactionSource = null,
                indication = imageIndication,
                onClick = openFull,
            )
    }
    Spacer(ImageBlockSpacerModifier)
    // **固定占位高度**（滚动跳变根因之一，与替换前一致）：截图几乎都是竖长图，Fit 后顶满
    // 240dp 上限。等 Coil 解码期间保持这个高度，行高不变 ⇒ 整列不会被顶一下。
    AsyncImage(
        model = request,
        contentDescription = "工具截图",
        contentScale = ContentScale.Fit,
        modifier = imageModifier,
    )
    if (full) {
        // 全屏预览仍用手上这份字节，走同一个对话框（Coil 重新解码一次比传 bitmap 更省事，
        // 而全屏只发生在一次点击里，不在滚动路径上）。
        ImagePreviewBytes(bytes, contentDescription = "工具截图", onDismiss = closeFull)
    }
}

/** Column count for a bubble image gallery: 1 for single, 2 for 2 or 4, 3 for 3 or 5+. */
internal fun imageGridColumns(count: Int): Int = when {
    count <= 1 -> 1
    count == 2 || count == 4 -> 2
    else -> 3
}

/** Multi-image grid for message bubbles and tool outputs; delegates single images to [ImageBlock]. */
@Composable
internal fun ImageBlocksGrid(images: List<String>) {
    if (images.isEmpty()) return
    if (images.size == 1) {
        ImageBlock(images[0])
        return
    }
    val columns = imageGridColumns(images.size)
    val rowCount = (images.size + columns - 1) / columns
    Spacer(ImageBlockSpacerModifier)
    Column(
        modifier = ImageGridFillWidthModifier,
        verticalArrangement = ImageGridColumnArrangement,
    ) {
        for (row in 0 until rowCount) {
            Row(
                modifier = ImageGridFillWidthModifier,
                horizontalArrangement = ImageGridRowArrangement,
            ) {
                for (col in 0 until columns) {
                    val index = row * columns + col
                    if (index < images.size) {
                        ImageGridTile(
                            base64 = images[index],
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun ImageGridTile(
    base64: String,
    modifier: Modifier = Modifier,
) {
    var full by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val cached = remember(base64) { ImagePayloadCache.peek(base64) }
    val decoded by produceState<DecodedImagePayload?>(cached, base64) {
        if (value != null) return@produceState
        value = withContext(Dispatchers.Default) {
            runCatching {
                val bytes = Base64.decode(base64, Base64.DEFAULT)
                DecodedImagePayload(bytes, imageCacheKey(bytes)).also {
                    ImagePayloadCache.put(base64, it)
                }
            }.getOrNull()
        }
    }
    val bytes = decoded?.bytes
    val request = remember(context, decoded) {
        ImageRequest.Builder(context)
            .data(bytes?.let { java.nio.ByteBuffer.wrap(it).asReadOnlyBuffer() })
            .memoryCacheKey(decoded?.cacheKey)
            .crossfade(false)
            .build()
    }
    val openFull = remember { { full = true } }
    val closeFull = remember { { full = false } }
    val imageIndication = if (com.suixing.agent.ui.theme.LocalUseMiuix.current) {
        LocalIndication.current
    } else {
        remember { ripple() }
    }
    val surfaceBg = MaterialTheme.colorScheme.surfaceContainerHigh
    val tileStyleModifier = remember(surfaceBg, imageIndication, openFull) {
        ImageGridTileClipModifier
            .background(surfaceBg)
            .clickable(
                interactionSource = null,
                indication = imageIndication,
                onClick = openFull,
            )
    }
    AsyncImage(
        model = request,
        contentDescription = "图片缩略图",
        contentScale = ContentScale.Crop,
        modifier = modifier.then(tileStyleModifier),
    )
    if (full) {
        ImagePreviewBytes(bytes, contentDescription = "图片", onDismiss = closeFull)
    }
}
