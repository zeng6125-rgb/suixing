package com.suixing.agent.ui.assistant

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import com.suixing.agent.ui.components.SuixingButton
import androidx.compose.material3.Icon
import com.suixing.agent.ui.components.SuixingIconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.suixing.agent.R
import com.suixing.agent.data.AvatarCropRect
import com.suixing.agent.data.avatarCropRect
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 换头像的中间一步：先框，再存。
 *
 * 选完图直接存下来意味着**框在哪由我们猜**——头像画在圆里，一张合影或一张风景照被居中切开时，
 * 人脸常常正好在边上。所以这里给一个圆框：拖动移动、双指缩放，点「确定」才把框里的方形交给
 * [com.suixing.agent.data.AssistantAvatarStore.saveCropped]；「取消」什么都不写，头像保持原样。
 *
 * 屏幕上画的是**整张图**：框内是原亮度，框外压暗（一整屏的黑减掉一个圆洞）。只画框内那一块的话，
 * 用户看不到自己在整张图的哪个位置——「框外的起码也要显示一点」。
 *
 * 图片以 [source] 传进来（已经按 `AVATAR_CROP_WORK_PX` 采样过），这一层只负责手势与框，把框换算
 * 成源图像素的那一步是 [avatarCropRect]，纯函数、有单测。
 */
private val CropBackgroundColor = Color(0xFF0B0C0D)
private val CropScrimColor = Color.Black.copy(alpha = 0.55f)
private val CropRingColor = Color.White.copy(alpha = 0.9f)
private val CropHintColor = Color.White.copy(alpha = 0.85f)
private val CropCancelBgColor = Color.White.copy(alpha = 0.16f)
private val CropFullSizeModifier = Modifier.fillMaxSize()
private val CropRingModifier = Modifier.border(2.dp, CropRingColor, CircleShape)
private val CropButtonModifier = Modifier.height(48.dp)
private val CropScrimModifier = Modifier
    .fillMaxSize()
    .drawWithCache {
        val framePx = minOf(size.width * 0.78f, size.height * 0.5f, 320.dp.toPx())
        val scrim = Path().apply {
            fillType = PathFillType.EvenOdd
            addRect(Rect(Offset.Zero, size))
            addOval(Rect(center = Offset(size.width / 2f, size.height / 2f), radius = framePx / 2f))
        }
        onDrawBehind { drawPath(scrim, CropScrimColor) }
    }

private class AvatarCropMetrics {
    var framePx: Float = 0f
    var baseScale: Float = 1f
}

@Composable
fun AvatarCropper(
    source: Bitmap,
    onCancel: () -> Unit,
    onConfirm: (AvatarCropRect) -> Unit,
) {
    val metrics = remember(source) { AvatarCropMetrics() }
    val imageBitmap = remember(source) { source.asImageBitmap() }
    var zoom by remember(source) { mutableFloatStateOf(1f) }
    var offset by remember(source) { mutableStateOf(Offset.Zero) }
    val minSourceSide = min(source.width, source.height).coerceAtLeast(1).toFloat()

    // 结构路（0.8.105）：裁剪页**不再是 Dialog 窗口**，而是主窗口里的全屏一层（画在编辑页之上、
    // 盖住顶栏）。Dialog 窗口在这台设备上的状态栏/手势条行为修了四轮都不对；主窗口的沉浸是真机
    // 验证过正确的。BACK 由 BackHandler 收（＝取消）。
    Box(CropFullSizeModifier) {
        BackHandler { onCancel() }
        // 完全不透明的底色：这一层就是整页，后面那份编辑页不该透过来（用户看到的「画了两份」
        // 有一半是半透明底导致的透视）。0xF2 → 0xFF。
        Surface(CropFullSizeModifier, color = CropBackgroundColor) {
            Box(CropFullSizeModifier) {
                // Single-pass custom Layout avoids BoxWithConstraints subcomposition while keeping
                // container-relative crop geometry; zoom/offset are read strictly in graphicsLayer
                // and gesture/confirm callbacks so pinch/pan causes zero recompositions.
                Layout(
                    modifier = CropFullSizeModifier,
                    content = {
                        // 1) 整张图，居中、可平移缩放。由自定义 Layout 直接以放大后的精确像素尺寸测量，
                        //    不受父容器尺寸夹住，且 zoom/offset 仅在绘制层 graphicsLayer 读取。
                        Image(
                            bitmap = imageBitmap,
                            contentDescription = null,
                            contentScale = ContentScale.FillBounds,
                            modifier = Modifier.graphicsLayer {
                                scaleX = zoom
                                scaleY = zoom
                                translationX = offset.x
                                translationY = offset.y
                            },
                        )
                        // 2) 压暗：一整屏的黑用 EvenOdd 洞挖出中心圆，缓存为单 Path 避免拖拽/缩放帧重复布尔求差。
                        Spacer(CropScrimModifier)
                        // 3) 圈线：框要有边界，而它不能遮住框里的图。
                        Box(CropRingModifier)
                        // 4) 手势铺满整屏：手指落在圆框外面也能拖，这比只让框内可拖友好得多。
                        Box(
                            modifier = Modifier.pointerInput(source, metrics) {
                                detectTransformGestures { _, pan, gestureZoom, _ ->
                                    val framePx = metrics.framePx
                                    if (framePx <= 0f) return@detectTransformGestures
                                    val nextZoom = (zoom * gestureZoom).coerceIn(1f, 4f)
                                    val displayScale = metrics.baseScale * nextZoom
                                    val maxX = ((source.width * displayScale - framePx) / 2f).coerceAtLeast(0f)
                                    val maxY = ((source.height * displayScale - framePx) / 2f).coerceAtLeast(0f)
                                    val nextOffset = offset + pan
                                    zoom = nextZoom
                                    offset = Offset(
                                        nextOffset.x.coerceIn(-maxX, maxX),
                                        nextOffset.y.coerceIn(-maxY, maxY),
                                    )
                                }
                            },
                        )
                    },
                ) { measurables, constraints ->
                    val width = constraints.maxWidth
                    val height = constraints.maxHeight
                    val framePx = minOf(width * 0.78f, height * 0.5f, 320.dp.toPx()).coerceAtLeast(0f)
                    // 1× 的定义就是「刚好盖住方框」：短边贴住框，另一轴溢出。初始画面没有黑边。
                    val baseScale = framePx / minSourceSide
                    metrics.framePx = framePx
                    metrics.baseScale = baseScale

                    val imageWidthPx = (source.width * baseScale).roundToInt().coerceAtLeast(0)
                    val imageHeightPx = (source.height * baseScale).roundToInt().coerceAtLeast(0)
                    val frameSizePx = framePx.roundToInt().coerceAtLeast(0)
                    val fullConstraints = Constraints.fixed(width, height)

                    val imagePlaceable = measurables[0].measure(Constraints.fixed(imageWidthPx, imageHeightPx))
                    val scrimPlaceable = measurables[1].measure(fullConstraints)
                    val ringPlaceable = measurables[2].measure(Constraints.fixed(frameSizePx, frameSizePx))
                    val gesturePlaceable = measurables[3].measure(fullConstraints)

                    layout(width, height) {
                        imagePlaceable.placeRelative(
                            (width - imagePlaceable.width) / 2,
                            (height - imagePlaceable.height) / 2,
                        )
                        scrimPlaceable.placeRelative(0, 0)
                        ringPlaceable.placeRelative(
                            (width - ringPlaceable.width) / 2,
                            (height - ringPlaceable.height) / 2,
                        )
                        gesturePlaceable.placeRelative(0, 0)
                    }
                }
                // 5) 顶部：左上角一个返回键（与「取消」同一个动作），中间一句提示。
                //    inset 用 dialogSystemBarPad()：这个对话框窗口不一定会把系统栏 inset 送进来
                //    （见它的注释），报 0 时退回平台自己的状态栏高度，否则返回键会压在状态栏上。
                Row(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(top = dialogSystemBarPad())
                        .padding(start = 4.dp, top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SuixingIconButton(onClick = onCancel) {
                        Icon(
                            imageVector = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_arrow_left),
                            contentDescription = "取消裁剪",
                            tint = Color.White,
                        )
                    }
                }
                Text(
                    text = "拖动移动 · 双指缩放",
                    style = MaterialTheme.typography.bodyMedium,
                    color = CropHintColor,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = dialogSystemBarPad())
                        .padding(top = 16.dp),
                )
                // 6) 底部按钮：绝对定位在屏幕底部（不是放在会被内容挤走的 Column 里），并让开手势条。
                //    同样是 dialogSystemBarPad(bottom)：窗口不给 inset 时退回平台的手势条高度，
                //    否则这一行会被手势条盖掉一半（截图里那半截绿色按钮）。
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        // 安全区 + 额外的 16dp：只靠 navigationBarsPadding 时，手势条机型上按钮会贴
                        // 到屏幕最下缘（截图里只露出一截绿色）。inset 拿不到时 dialogSystemBarPad
                        // 退回平台的手势条高度。
                        .padding(bottom = dialogSystemBarPad(bottom = true) + 16.dp)
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 18.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // 取消要有背景、两个按钮都要够高（用户：「按钮能不能画高一点？取消怎么没有
                    // 背景？」）。黑底上的裸 TextButton 读起来像一行字而不是按钮；给取消一个半透
                    // 明白底胶囊，与确定同高（48dp），两个才是一对。
                    SuixingButton(
                        onClick = onCancel,
                        shape = MaterialTheme.shapes.medium,
                        containerColor = CropCancelBgColor,
                        contentColor = Color.White,
                        modifier = CropButtonModifier,
                    ) {
                        Text("取消")
                    }
                    SuixingButton(
                        onClick = {
                            val framePx = metrics.framePx
                            if (framePx <= 0f) return@SuixingButton
                            onConfirm(
                                avatarCropRect(
                                    imageWidth = source.width,
                                    imageHeight = source.height,
                                    framePx = framePx,
                                    scale = metrics.baseScale * zoom,
                                    offsetXPx = offset.x,
                                    offsetYPx = offset.y,
                                ),
                            )
                        },
                        shape = MaterialTheme.shapes.medium,
                        modifier = CropButtonModifier,
                    ) {
                        Text("确定")
                    }
                }
            }
        }
    }
}
