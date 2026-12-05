package com.suixing.agent.ui.extension

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.suixing.agent.R
import com.suixing.agent.ui.components.PageBackdropScaffold
import com.suixing.agent.ui.components.PageTopBarAction
import com.suixing.agent.ui.components.navBarPaddingExcludingIme
import kotlinx.coroutines.launch

/**
 * 记忆页：模型自己写下的长期备忘，写进去就进下一次请求的提示词。
 *
 * MCP 与技能原来和记忆挤在这一页的三个标签下；两者现在都归工具页
 * ([com.suixing.agent.ui.settings.ToolsScreen])，这一页只剩记忆，所以没有标签栏了。
 * 路由名与函数名仍叫 extension：它们是内部字符串，改名要动的地方比它留下的信息多。
 */
private val ExtensionSnackbarPaddingModifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)

@Composable
fun ExtensionScreen(onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val listState = rememberLazyListState()
    var memoryRefresh by remember { mutableIntStateOf(0) }
    var memoryNew by remember { mutableIntStateOf(0) }

    val onNotify = remember(scope, snackbar) {
        { text: String ->
            scope.launch { snackbar.showSnackbar(text) }
            Unit
        }
    }
    val onRefresh: () -> Unit = remember { { memoryRefresh++ } }
    val onNewMemory: () -> Unit = remember { { memoryNew++ } }
    val isScrolledProvider: () -> Boolean = remember(listState) { { listState.canScrollBackward } }

    PageBackdropScaffold(
        title = "记忆",
        onBack = onBack,
        isContentScrolledProvider = isScrolledProvider,
        actions = {
            PageTopBarAction(
                icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_rotate_cw),
                contentDescription = "刷新",
                onClick = onRefresh,
            )
            PageTopBarAction(
                icon = com.suixing.agent.ui.components.suixingIcon(R.drawable.ic_plus),
                contentDescription = "新增记忆",
                onClick = onNewMemory,
            )
        },
        snackbarHost = {
            SnackbarHost(
                hostState = snackbar,
                modifier = Modifier
                    .navBarPaddingExcludingIme()
                    .then(ExtensionSnackbarPaddingModifier),
            )
        },
    ) { contentModifier, topPadding ->
        MemorySection(
            refresh = memoryRefresh,
            newRequest = memoryNew,
            onNotify = onNotify,
            listModifier = contentModifier,
            topPadding = topPadding,
            listState = listState,
        )
    }
}
