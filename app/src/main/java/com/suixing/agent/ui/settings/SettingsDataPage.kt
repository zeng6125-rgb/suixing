package com.suixing.agent.ui.settings

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.preferredFrameRate

private val DataListFrameRateModifier = Modifier.preferredFrameRate(FrameRateCategory.High)

@Composable
internal fun DataSettingsPage(onBack: () -> Unit, onOpen: (String) -> Unit) {
    val openNow = rememberUpdatedState(onOpen)
    val memoryRows = remember {
        listOf(
            SettingsGroupRow("用户记忆", "模型自己写下的长期备忘") {
                openNow.value("extension")
            },
            SettingsGroupRow("用户画像", "模型自己维护的长期自述：称呼、偏好与习惯，也可手改") {
                openNow.value("profile")
            },
        )
    }
    val assistantFileRows = remember {
        listOf(
            SettingsGroupRow("助手设置", "每个助手的名字、提示词、模型与工具") {
                openNow.value("assistants")
            },
            // 会话记录本身的管理：打开 / 导出 / 删除。与下面那行区分开——那行是
            // agent 读写的工作区文件，不是聊天记录。
            SettingsGroupRow("会话管理", "打开、导出或删除聊天记录（不是工作区文件）") {
                openNow.value(SettingsPage.CHATS.route)
            },
            SettingsGroupRow("工作区文件", "agent 在会话里读写的工作区文件，与聊天记录无关") {
                openNow.value("files")
            },
            SettingsGroupRow("存储空间分析", "查看附件暂存区、对话记录与缓存占用并按项清理") {
                openNow.value(SettingsPage.STORAGE.route)
            },
        )
    }
    SettingsListScaffold(
        title = SettingsPage.DATA.title,
        onBack = onBack,
    ) { listModifier, listPadding, listState ->
        LazyColumn(
            state = listState,
            modifier = listModifier.then(DataListFrameRateModifier),
            contentPadding = listPadding,
            cacheWindow = com.suixing.agent.ui.components.DefaultListCacheWindow,
        ) {
            item(key = "data-memory", contentType = "settings-group") {
                SettingsGroup(
                    title = "记忆",
                    rows = memoryRows,
                )
            }
            item(key = "data-assistant-files", contentType = "settings-group") {
                SettingsGroup(
                    title = "助手与文件",
                    rows = assistantFileRows,
                )
            }
        }
    }
}
