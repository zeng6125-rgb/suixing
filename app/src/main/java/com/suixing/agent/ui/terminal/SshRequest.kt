package com.suixing.agent.ui.terminal

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** One cancellable connection or test, owned by the screen that started it. */
internal class SshRequest(private val scope: CoroutineScope) {
    var target by mutableStateOf<String?>(null)
        private set
    private var job: Job? = null

    fun start(id: String, action: suspend () -> Unit) {
        if (target != null) return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            target = id
            job = coroutineContext.job
            try {
                action()
            } finally {
                job = null
                target = null
            }
        }
    }

    fun cancel() { job?.cancel() }
}
