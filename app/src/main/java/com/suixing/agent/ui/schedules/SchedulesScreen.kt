package com.suixing.agent.ui.schedules

import android.widget.Toast
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import com.suixing.agent.ui.components.SuixingTextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.suixing.agent.ui.components.CircleIconAction
import com.suixing.agent.R
import com.suixing.agent.core.Core
import com.suixing.agent.data.Schedule
import com.suixing.agent.service.SchedulerService
import com.suixing.agent.tools.describeSchedule
import com.suixing.agent.tools.formatScheduleMoment
import com.suixing.agent.ui.components.SettingsStyle
import com.suixing.agent.ui.components.SettingsSwitch
import com.suixing.agent.ui.components.EmptyState
import com.suixing.agent.ui.components.PageBackdropScaffold
import com.suixing.agent.ui.components.SuixingCard
import com.suixing.agent.ui.components.navBarContentPadding
import com.suixing.agent.ui.components.SuixingDialog
import kotlinx.coroutines.CancellationException

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 定时任务：到点自己跑的那些提醒。
 *
 * 这是 [com.suixing.agent.data.ScheduleStore] 的第一张脸。在此之前提醒只能由JAgent用
 * `schedule_create` 建，用户既看不见也管不了（设置页里只有一行工具名）。这里只做三件事：
 * 看、暂停/恢复、删；**新建仍然交给JAgent**，因为一条提醒的核心是「到点做什么」那句 prompt，
 * 在对话框里说一句比在表单里填三段自然（空态里就写着怎么开口）。
 *
 * 每次改动都整表写回并重新上闹钟：系统里始终只留最近的那一个 alarm（见
 * [SchedulerService.arm]），少上一次就等于这条提醒不存在——包括「删掉最近的那条」这种改动，
 * 也必须让下一个顶上。
 */
@Composable
fun SchedulesScreen(onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    var schedules by remember { mutableStateOf<List<Schedule>>(emptyList()) }
    // 空态要等读完再画，否则冷启动那一帧会先说「还没有定时任务」再冒出列表。
    var loaded by remember { mutableStateOf(false) }
    val screenActive = remember { AtomicBoolean(true) }
    DisposableEffect(Unit) {
        onDispose { screenActive.set(false) }
    }
    // 待确认的删除：点垃圾桶只记下目标，真正写回要等用户在弹窗里再点一次。id 是随机 UUID，
    // 删掉就再也重建不出同一条，而垃圾桶紧贴开关——单击即删的代价不对等。
    var pendingDelete by remember { mutableStateOf<Schedule?>(null) }
    LaunchedEffect(Unit) {
        schedules = withContext(Dispatchers.IO) { Core.schedules.read() }
        loaded = true
    }
    // Mutate the latest stored board under the shared writer lock, then arm from the same
    // commit. A toggle based on this page's old list therefore cannot erase a reminder the
    // agent created in the meantime.
    val apply: ((List<Schedule>) -> List<Schedule>) -> Unit = remember(context, screenActive) {
        { mutate ->
            schedules = mutate(schedules) // optimistic local view
            Core.appScope.launch(Dispatchers.IO) {
                try {
                    val stored = Core.scheduleWriter.mutate(mutate)
                    withContext(Dispatchers.Main.immediate) {
                        if (screenActive.get()) schedules = stored
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    val persisted = try { Core.schedules.read() } catch (_: Exception) { null }
                    withContext(Dispatchers.Main.immediate) {
                        if (!screenActive.get()) return@withContext
                        if (persisted != null) schedules = persisted
                        Toast.makeText(
                            context,
                            "保存定时任务失败：${failure.message ?: "未知错误"}",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }
        }
    }
    val listState = rememberLazyListState()
    val isContentScrolled = remember(listState) { { listState.canScrollBackward } }
    val bottomPadding = navBarContentPadding(12.dp).calculateBottomPadding()
    PageBackdropScaffold(
        title = "定时任务",
        onBack = onBack,
        isContentScrolledProvider = isContentScrolled,
    ) { contentModifier, topPadding ->
        val listPadding = remember(topPadding, bottomPadding) {
            PaddingValues(start = 16.dp, top = topPadding, end = 16.dp, bottom = bottomPadding)
        }
        LazyColumn(
            state = listState,
            modifier = contentModifier.then(ScheduleListFrameRateModifier),
            contentPadding = listPadding,
            verticalArrangement = ScheduleListSpacing,
            cacheWindow = com.suixing.agent.ui.components.DefaultListCacheWindow,
        ) {
            if (loaded && schedules.isEmpty()) {
                item(key = "empty", contentType = "schedule-empty") {
                    val emptyModifier = remember(this) {
                        ScheduleEmptyModifier.animateItem(
                            fadeInSpec = ScheduleFadeInSpec,
                            placementSpec = SchedulePlacementSpec,
                            fadeOutSpec = ScheduleFadeOutSpec,
                        )
                    }
                    EmptyState(
                        title = "还没有定时任务",
                        subtitle = "让JAgent帮你建就行，例如「每天早上八点提醒我把今天的待办念一遍」——" +
                            "到点它会在一个新会话里执行，并发一条通知。",
                        modifier = emptyModifier,
                    )
                }
            }
            items(
                schedules,
                key = { it.id },
                contentType = { "schedule-row" },
            ) { schedule ->
                val onToggle = remember(schedule.id, apply) {
                    { on: Boolean ->
                        apply { list -> list.map { if (it.id == schedule.id) it.copy(enabled = on) else it } }
                    }
                }
                val onDelete = remember(schedule) { { pendingDelete = schedule } }
                val rowModifier = remember(this) {
                    Modifier.animateItem(
                        fadeInSpec = ScheduleFadeInSpec,
                        placementSpec = SchedulePlacementSpec,
                        fadeOutSpec = ScheduleFadeOutSpec,
                    )
                }
                ScheduleRow(
                    schedule = schedule,
                    onToggle = onToggle,
                    onDelete = onDelete,
                    modifier = rowModifier,
                )
            }
        }
    }
    pendingDelete?.let { target ->
        SuixingDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除定时任务") },
            text = { Text("确定要删除「${target.title}」吗？删除后无法恢复。") },
            confirmButton = { scope ->
                SuixingTextButton(onClick = {
                    scope.closeThen {
                        pendingDelete = null
                        apply { list -> list.filterNot { it.id == target.id } }
                    }
                }) { Text("删除") }
            },
            dismissButton = { scope ->
                SuixingTextButton(onClick = { scope.closeThen { pendingDelete = null } }) { Text("取消") }
            },
        )
    }
}

/**
 * One reminder: what it is called, when it fires next, and the two things the user can do
 * about it. The prompt itself is deliberately not shown — it is a sentence meant for the
 * model, and two lines of it per row would push the timing off the row it belongs to.
 */
private val ScheduleListFrameRateModifier = Modifier.preferredFrameRate(FrameRateCategory.High)
private val ScheduleListSpacing = Arrangement.spacedBy(10.dp)
private val ScheduleEmptyModifier = Modifier.padding(top = 56.dp)
private val ScheduleActionGapModifier = Modifier.width(8.dp)
private val ScheduleRowFillWidthModifier = Modifier.fillMaxWidth()
private val ScheduleRowPadding = PaddingValues(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp)
private val SchedulePlacementSpec = spring<IntOffset>(
    dampingRatio = 0.88f,
    stiffness = 560f,
    visibilityThreshold = IntOffset.VisibilityThreshold,
)
private val ScheduleFadeInSpec = tween<Float>(180)
private val ScheduleFadeOutSpec = tween<Float>(120)

@Composable
private fun ScheduleRow(
    schedule: Schedule,
    onToggle: (Boolean) -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    // 这一行要做两轮日期格式化（describeSchedule + formatScheduleMoment）。Schedule 是数据类，
    // 整条当 key 最省事也最稳：文案只由它的字段决定，字段没变就不必重算。文案本身完全不变。
    val line = remember(schedule) { scheduleLine(schedule) }
    SuixingCard(
        modifier = modifier,
        contentPadding = ScheduleRowPadding,
    ) {
        Row(
            modifier = ScheduleRowFillWidthModifier,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = schedule.title,
                    style = MaterialTheme.typography.bodyMedium,
                    // A paused reminder is still listed, but it stops competing with the live
                    // ones for the eye: the title is the loudest thing on the row.
                    color = if (schedule.enabled) scheme.onSurface else scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(SettingsStyle.SubtitleSpacerModifier)
                Text(
                    text = line,
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(ScheduleActionGapModifier)
            // 已过期的不给开关：这类行是 one-shot 错过了触发时间，下一次 arm 一定会把它重新
            // 关掉——用户打开又被关掉，看起来就是开关失灵。要恢复只能重新建一条。
            if (schedule.missedAt <= 0L) {
                SettingsSwitch(checked = schedule.enabled, onCheckedChange = onToggle)
            }
            RowAction(icon = R.drawable.ic_trash, label = "删除", onClick = onDelete)
        }
    }
}

/**
 * 时机 · 下一次。
 *
 * 暂停的那条不写「下一次」：`nextAt` 是上次上闹钟时算的，暂停之后它就不再有意义，照抄会
 * 让用户以为它还排着队。
 *
 * 过期（[Schedule.missedAt] > 0）不能只说「已暂停」：那是用户自己关的，这是手机没开机错过了
 * 触发时间，两者能做的事不一样——前者再打开就行，后者只能重建，所以要把「怎么办」一起说出来。
 */
private fun scheduleLine(schedule: Schedule): String {
    val timing = describeSchedule(schedule)
    if (schedule.missedAt > 0L) return "$timing · 已过期（错过了触发时间，需要的话重新建一条）"
    if (!schedule.enabled) return "$timing · 已暂停"
    val next = schedule.nextAt.takeIf { it > 0L }?.let { formatScheduleMoment(it) }
    return if (next == null) "$timing · 不会触发" else "$timing · 下一次 $next"
}

/**
 * One icon action of a row.
 *
 * 画出来 40dp，但触区补到 48dp：删本身有二次确认，误触不会丢数据，代价是弹一个本来不想看的
 * 确认框、打断手上的操作——而它紧贴开关，这种误触很容易发生，所以盒子不跟着行高缩。
 * 视觉尺寸仍与聊天页插话条那三个按钮一致。[label] 是读屏名字，也是搜索用的锚点。
 */
@Composable
private fun RowAction(icon: Int, label: String, onClick: () -> Unit) =
    CircleIconAction(com.suixing.agent.ui.components.suixingIconPainter(icon), label, onClick)
