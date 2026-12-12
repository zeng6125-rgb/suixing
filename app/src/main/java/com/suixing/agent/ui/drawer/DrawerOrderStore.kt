package com.suixing.agent.ui.drawer

import com.suixing.agent.core.decodeCoreValue
import android.content.Context
import androidx.compose.runtime.Immutable
import com.suixing.agent.data.Conversation
import com.suixing.agent.data.NativeConfigStores
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 抽屉里两张手动顺序表。
 *
 * 为什么存在一个单独文件里、而不是 Conversation 上的一个字段：这是**查看偏好**，不是会话数据。
 * 放进会话记录里会让每份聊天都背上一个空字段，也会跟着导出一起走；放在 `filesDir/drawer-order`
 * （**无扩展名**）还有一个实际好处 —— `ChatRepository.load()` 只读 `chats/` 下 `ext == "json"`
 * 的文件，这个文件天然不会被它当成会话去解析。
 *
 * 置顶区与普通区各一张表，都只存 id：
 *  · `pinned` —— 置顶会话之间的先后（置顶区只看它；表外的置顶会话按 updatedAt 兜底追加）；
 *  · `normal` —— 普通区的手动基线（表外的会话按 updatedAt 排在最前，于是新消息自然冒回顶部）。
 *
 * 两张表都可能残留已删除的 id：读出来先剔一次，写盘时再剔一次。不剔的话列表里会空一格，
 * 表现就是「拖了但顺序看着没生效」。
 */
@Immutable
internal data class DrawerOrder(
    val pinned: List<String> = emptyList(),
    val normal: List<String> = emptyList(),
) {
    /** 去掉已经不存在的会话 id。 */
    fun prunedTo(known: Set<String>): DrawerOrder = DrawerOrder(
        pinned = pinned.filter { it in known },
        normal = normal.filter { it in known },
    )
}

/** 抽屉里分出来的两段（都已剔除归档会话）。 */
@Immutable
internal data class DrawerSections(
    val pinned: List<Conversation>,
    val normal: List<Conversation>,
)

/**
 * 按 [DrawerOrder] 把会话分成置顶区与普通区。
 *
 * 规则（用户原话：「置顶的就是最上面的呀……普通会话也能拖动啊，但是怎么拖都不能越过置顶，
 * 新会话照常出现在普通会话上面」）：
 *  · 置顶区永远在最前：顺序 = `pinned` 表序，表外的按 updatedAt 追加；
 *  · 普通区 = 表外的（新会话、刚收到新消息的）按 updatedAt 在前，其后按 `normal` 表序；
 *  · 只看展示顺序，不改任何会话数据（仓库那份列表仍是时间序）。
 */
internal fun drawerSections(
    conversations: List<Conversation>,
    order: DrawerOrder,
): DrawerSections {
    if (order.pinned.isEmpty() && order.normal.isEmpty()) {
        val pinned = ArrayList<Conversation>()
        val normal = ArrayList<Conversation>()
        var newestFirst = true
        var lastUpdatedAt = Long.MAX_VALUE
        for (conversation in conversations) {
            if (conversation.archived) continue
            if (conversation.updatedAt > lastUpdatedAt) newestFirst = false
            lastUpdatedAt = conversation.updatedAt
            if (conversation.pinned) pinned.add(conversation) else normal.add(conversation)
        }
        // ChatRepository already publishes newest-first. Other callers can provide an unsorted list.
        if (!newestFirst) {
            pinned.sortByDescending { it.updatedAt }
            normal.sortByDescending { it.updatedAt }
        }
        return DrawerSections(pinned, normal)
    }
    NativeDrawerOrder.sections(conversations, order)?.let { return it }
    val pinnedIds = order.pinned.toHashSet()
    val normalIds = order.normal.toHashSet()
    val byId = HashMap<String, Conversation>(conversations.size)
    val unlistedPinned = ArrayList<Conversation>()
    val normal = ArrayList<Conversation>()
    // One pass builds the index and both fallback sections, without temporary filtered lists.
    for (conversation in conversations) {
        if (conversation.archived) continue
        byId[conversation.id] = conversation
        if (conversation.pinned) {
            if (conversation.id !in pinnedIds) unlistedPinned.add(conversation)
        } else if (conversation.id !in normalIds) {
            normal.add(conversation)
        }
    }
    // Stable sorting keeps the previous tie order, and never mutates the repository's list.
    unlistedPinned.sortByDescending { it.updatedAt }
    normal.sortByDescending { it.updatedAt }
    val pinned = ArrayList<Conversation>(order.pinned.size + unlistedPinned.size)
    for (id in order.pinned) {
        val conversation = byId[id] ?: continue
        if (conversation.pinned) pinned.add(conversation)
    }
    pinned.addAll(unlistedPinned)
    for (id in order.normal) {
        val conversation = byId[id] ?: continue
        if (!conversation.pinned) normal.add(conversation)
    }
    return DrawerSections(pinned = pinned, normal = normal)
}

/**
 * `filesDir/drawer-order` 的读写。
 *
 * 读失败就当没有（退回时间序），写失败由 [save] 返回 `false`：一个排序偏好不值得让用户看见
 * 一条报错，更不能因为它写不进去就不显示会话列表。
 */
internal class DrawerOrderStore(context: Context) {

    private val file = File(context.filesDir, "drawer-order")

    /**
     * 单写者（issue #66 P0-1）：并发保存时**最新顺序说了算**，旧快照不会后到覆盖。
     * 队列本身在 `OrderWriteQueue`，这里只把"真正写盘"这一步交给它。
     */
    private val writer = OrderWriteQueue { order -> persist(order) }

    suspend fun load(): DrawerOrder = withContext(Dispatchers.IO) {
        // Prefer a valid main file, then recover from a leftover atomic-write temp file. A
        // corrupt main must not hide a complete temp snapshot from the previous interrupted write.
        readOrder(file) ?: readOrder(tempFile) ?: DrawerOrder()
    }

    /** 提交一次保存：走单写者队列，过期内容会被合并掉。 */
    suspend fun save(order: DrawerOrder): Boolean = try {
        writer.enqueue(order)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    /** 真正写盘（在队列的锁内调用）。 */
    private suspend fun persist(order: DrawerOrder) = withContext(Dispatchers.IO) {
        val bytes = NativeConfigStores.encodeDrawerOrder(order.pinned, order.normal)
        // 公共原子写（issue #69 P1-B）：中途被杀不会留下半行 JSON。Failures bubble up so
        // LatestWriteQueue does not advance its written revision on a failed replacement.
        if (bytes != null) {
            com.suixing.agent.core.AtomicFiles.writeBytes(file, bytes)
        } else {
            val payload = json.encodeToString(
                DrawerOrderDto.serializer(),
                DrawerOrderDto(pinned = order.pinned, normal = order.normal),
            )
            com.suixing.agent.core.AtomicFiles.writeText(file, payload)
        }
    }

    private fun readOrder(source: File): DrawerOrder? {
        when (val native = NativeConfigStores.readDrawerOrder(source)) {
            is NativeConfigStores.ReadResult.Loaded -> return native.value
            NativeConfigStores.ReadResult.Missing -> return null
            NativeConfigStores.ReadResult.Fallback -> Unit
        }
        if (!source.isFile) return null
        return try {
            // **不用 org.json**：它在 JVM 单测里是 Android 桩（方法一律 not mocked），
            // kotlinx.serialization keeps the actual file format testable on the JVM.
            val dto = json.decodeCoreValue(DrawerOrderDto.serializer(), source.readText())
            DrawerOrder(pinned = dto.pinned, normal = dto.normal)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    private val tempFile: File get() = File(file.parentFile, "${file.name}.tmp")

    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class DrawerOrderDto(
        val pinned: List<String> = emptyList(),
        val normal: List<String> = emptyList(),
    )
}
