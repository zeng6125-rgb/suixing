package com.suixing.agent.ui.chat

import com.suixing.agent.data.ContextCheckpoint

/**
 * 把上下文压缩记录**挂到它该出现的那一行**上（行 id → 该行下面要画的记录）。
 *
 * 抽成纯函数有两个原因：这段逻辑在流式期每次发布都会跑；而它的正确性肉眼很难验 —— 挂错一行
 * 就是「压缩记录时有时无、跑几轮就消失」。
 *
 * 定位规则（**与改前的内联实现逐条等价**，包括下面这些容易写错的边角）：
 * 1. **锚点优先**（[ContextCheckpoint.anchorId]），空串才回落到 [ContextCheckpoint.toMessageId]。
 *    锚点非空但**没命中**时**不再回退**到 `toMessageId`（改前就是直接当孤儿处理）。
 * 2. **消息 id 优先于轮次 id**：一行既有最新消息 id，也有它各轮次的 id。同一个字符串既像某行的
 *    消息 id、又像另一行的旧轮次 id 时，按**消息 id** 归属。旧实现是"两张表 + 先查消息表"，
 *    合并成一张表会把这条优先级弄反（对抗评审给出过反例）。
 * 3. **重复 id 取最后一次出现**（`associateBy` / `HashMap` 覆盖语义）：历史转录里存在重复
 *    message id，仓库明确按"两次独立出现"处理，不合并。
 * 4. 锚点落在当前页窗口之外 ⇒ 挂到**本页最旧一行**顶上，并排在该行已有记录之后。
 * 5. 两个不同行最终落到同一个 `message.id`（重复 id）时，后者覆盖前者 —— 与改前
 *    `groupBy().mapKeys{}` 的覆盖语义一致（那本身是个既有缺陷，本轮不顺手改，避免多出卡片）。
 *
 * @return 保持 [checkpoints] 原顺序；同一行下多条按输入顺序排列。
 */
internal fun placeCheckpoints(
    rows: List<ChatRow>,
    checkpoints: List<ContextCheckpoint>,
): Map<String, List<ContextCheckpoint>> {
    if (rows.isEmpty() || checkpoints.isEmpty()) return emptyMap()

    // 单条压缩记录快路径：一次倒序扫描直接命中 messageId 或回落 roundId/最旧行，零中间表分配。
    if (checkpoints.size == 1) {
        val checkpoint = checkpoints[0]
        val anchor = checkpoint.anchorId.ifEmpty { checkpoint.toMessageId }
        var roundOwnerIndex = -1
        for (index in rows.lastIndex downTo 0) {
            val row = rows[index]
            if (row.message.id == anchor) return mapOf(row.message.id to checkpoints)
            if (roundOwnerIndex < 0) {
                val rounds = row.rounds
                for (roundIndex in rounds.indices) {
                    if (rounds[roundIndex].id == anchor) {
                        roundOwnerIndex = index
                        break
                    }
                }
            }
        }
        val targetIndex = if (roundOwnerIndex >= 0) roundOwnerIndex else 0
        return mapOf(rows[targetIndex].message.id to checkpoints)
    }

    // 两张表、而不是一张：查出处的优先级是「消息 id 先、轮次 id 后」，合并会颠倒它。
    val tableCap = ((rows.size * 4 + 2) / 3).coerceAtLeast(4)
    val messageOwner = HashMap<String, Int>(tableCap)
    val roundOwner = HashMap<String, Int>(tableCap)
    for (index in rows.indices) {
        val row = rows[index]
        messageOwner[row.message.id] = index
        val rounds = row.rounds
        for (roundIndex in rounds.indices) {
            roundOwner[rounds[roundIndex].id] = index
        }
    }

    // 先按**行下标**分组，再翻成 message id 作键：这样重复 message id 的"后者覆盖"与改前一致。
    val groupCap = ((checkpoints.size * 4 + 2) / 3).coerceAtLeast(4)
    val byIndex = LinkedHashMap<Int, ArrayList<ContextCheckpoint>>(groupCap)
    var orphans: ArrayList<ContextCheckpoint>? = null
    for (index in checkpoints.indices) {
        val checkpoint = checkpoints[index]
        val anchor = checkpoint.anchorId.ifEmpty { checkpoint.toMessageId }
        val ownerIndex = messageOwner[anchor] ?: roundOwner[anchor]
        if (ownerIndex == null) {
            val target = orphans ?: ArrayList<ContextCheckpoint>(2).also { orphans = it }
            target.add(checkpoint)
        } else {
            val list = byIndex[ownerIndex]
            if (list == null) {
                byIndex[ownerIndex] = ArrayList<ContextCheckpoint>(2).apply { add(checkpoint) }
            } else {
                list.add(checkpoint)
            }
        }
    }

    val placedCap = (((byIndex.size + 1) * 4 + 2) / 3).coerceAtLeast(4)
    val placed = LinkedHashMap<String, ArrayList<ContextCheckpoint>>(placedCap)
    // 追加而不是赋值（issue #56 R8）：两行同 id 时赋值会让后者的记录覆盖前者，
    // 压缩卡静默消失。原地 addAll 复用已有 ArrayList，消除重复拷贝。
    for ((index, list) in byIndex) {
        val key = rows[index].message.id
        val existing = placed[key]
        if (existing == null) placed[key] = list else existing.addAll(list)
    }
    if (orphans != null) {
        val top = rows[0].message.id
        val existing = placed[top]
        if (existing == null) placed[top] = orphans else existing.addAll(orphans)
    }
    return placed
}
