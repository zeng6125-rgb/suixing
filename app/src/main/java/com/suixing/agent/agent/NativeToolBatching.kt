package com.suixing.agent.agent

import com.suixing.agent.core.NativeCore

internal object NativeToolBatchingJni {
    external fun nativeIsParallelizable(toolName: String): Int
    external fun nativeBatchGroupSizes(toolNames: Array<String>, parallel: Int): IntArray?
}

internal object NativeToolBatching {
    fun isParallelizable(toolName: String): Boolean? {
        if (!NativeCore.available) return null
        val status = try {
            NativeToolBatchingJni.nativeIsParallelizable(toolName)
        } catch (_: UnsatisfiedLinkError) {
            return null
        }
        return when (status) {
            0 -> false
            1 -> true
            else -> null
        }
    }

    fun batchGroups(names: List<String>, parallel: Int): List<List<Int>>? {
        if (!NativeCore.available) return null
        if (names.isEmpty()) return emptyList()
        if (names.size == 1) return listOf(listOf(0))
        val sizes = try {
            NativeToolBatchingJni.nativeBatchGroupSizes(names.toTypedArray(), parallel)
        } catch (_: UnsatisfiedLinkError) {
            return null
        } ?: return null
        val groups = ArrayList<List<Int>>(sizes.size)
        var index = 0
        for (size in sizes) {
            if (size <= 0 || index + size > names.size) return null
            val group = ArrayList<Int>(size)
            repeat(size) { group.add(index++) }
            groups.add(group)
        }
        return if (index == names.size) groups else null
    }
}
