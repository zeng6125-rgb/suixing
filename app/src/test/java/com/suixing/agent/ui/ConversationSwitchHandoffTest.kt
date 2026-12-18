package com.suixing.agent.ui

import androidx.compose.ui.geometry.Size
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationSwitchHandoffTest {
    @Test fun `ordinary home frames draw directly without recording or posting callbacks`() {
        val handoff = ConversationSwitchHandoff()
        var content = 0
        var recordings = 0
        val posted = ArrayList<() -> Unit>()
        repeat(120) {
            handoff.draw(content = { content++ }, record = { recordings++ }, post = { posted.add(it) })
        }
        assertEquals(120, content)
        assertEquals(0, recordings)
        assertTrue(posted.isEmpty())
    }

    @Test fun `capture records one frame and resumes after the posted drawing callback`() = runBlocking {
        val handoff = ConversationSwitchHandoff()
        var content = 0
        var recordings = 0
        val posted = ArrayList<() -> Unit>()
        val captured = launch(start = CoroutineStart.UNDISPATCHED) { handoff.awaitDraw(capture = true) }
        try {
            repeat(2) {
                handoff.draw(content = { content++ }, record = { recordings++ }, post = { posted.add(it) })
            }
            assertEquals(1, recordings)
            assertEquals(1, content)
            assertEquals(1, posted.size)
            assertFalse(captured.isCompleted)
            posted.single().invoke()
            withTimeout(5_000) { captured.join() }

            handoff.draw(content = { content++ }, record = { recordings++ }, post = { posted.add(it) })
            assertEquals(1, recordings)
            assertEquals(2, content)
        } finally {
            captured.cancelAndJoin()
        }
    }

    @Test fun `target drawing acknowledgment uses the direct content path`() = runBlocking {
        val handoff = ConversationSwitchHandoff()
        var content = 0
        var recordings = 0
        val posted = ArrayList<() -> Unit>()
        val drawn = launch(start = CoroutineStart.UNDISPATCHED) { handoff.awaitDraw() }
        try {
            handoff.draw(content = { content++ }, record = { recordings++ }, post = { posted.add(it) })
            assertEquals(1, content)
            assertEquals(0, recordings)
            assertEquals(1, posted.size)
            assertFalse(drawn.isCompleted)
            posted.single().invoke()
            withTimeout(5_000) { drawn.join() }
        } finally {
            drawn.cancelAndJoin()
        }
    }

    @Test fun `the switch draws the target once for both acknowledgment and closing`() = runBlocking {
        val intents = ConversationSwitchIntents()
        val token = intents.begin()
        val handoff = ConversationSwitchHandoff()
        val cache = DrawerFreezeCache()
        val size = Size(400f, 800f)
        var targetDraws = 0
        val posted = ArrayList<() -> Unit>()
        val prepare = launch(start = CoroutineStart.UNDISPATCHED) { handoff.awaitDraw(closeToken = token) }
        try {
            repeat(2) {
                handoff.draw(
                    content = { targetDraws++ },
                    record = { error("the source has already been captured") },
                    post = { posted.add(it) },
                    drawForClose = { closing ->
                        if (!cache.isPreparedFor(size, closing)) {
                            targetDraws++
                            cache.record(size, closing)
                        }
                        true
                    },
                )
            }
            assertFalse(prepare.isCompleted)
            posted.single().invoke()
            withTimeout(5_000) { prepare.join() }
            repeat(30) {
                if (!cache.takeForFreeze(size, intents)) {
                    targetDraws++
                    cache.record(size)
                }
            }
            assertEquals(1, targetDraws)
        } finally {
            prepare.cancelAndJoin()
        }
    }

    @Test fun `the drawer cannot reuse a resized or superseded target frame`() {
        val cache = DrawerFreezeCache()
        val intents = ConversationSwitchIntents()
        val size = Size(400f, 800f)
        cache.record(size, intents.begin())
        assertFalse(cache.takeForFreeze(Size(410f, 800f), intents))
        val current = intents.begin()
        assertFalse(cache.takeForFreeze(size, intents))
        cache.record(size, current)
        assertTrue(cache.takeForFreeze(size, intents))
        assertTrue(cache.clear())
        assertFalse(cache.takeForFreeze(size, intents))
    }

    @Test fun `a live target can acknowledge the draw when freezing is unavailable`() = runBlocking {
        val handoff = ConversationSwitchHandoff()
        val posted = ArrayList<() -> Unit>()
        var draws = 0
        val target = launch(start = CoroutineStart.UNDISPATCHED) { handoff.awaitDraw(closeToken = 1) }
        try {
            handoff.draw(
                content = { draws++ },
                record = { error("a target never takes a source screenshot") },
                post = { posted.add(it) },
                drawForClose = { false },
            )
            assertEquals(1, draws)
            posted.single().invoke()
            withTimeout(5_000) { target.join() }
        } finally {
            target.cancelAndJoin()
        }
    }

    @Test fun `a cancelled draw and its late callback cannot release the latest capture`() = runBlocking {
        val handoff = ConversationSwitchHandoff()
        var recordings = 0
        val posted = ArrayList<() -> Unit>()
        val old = launch(start = CoroutineStart.UNDISPATCHED) { handoff.awaitDraw() }
        handoff.draw(content = {}, record = { recordings++ }, post = { posted.add(it) })
        old.cancel()
        val latest = launch(start = CoroutineStart.UNDISPATCHED) { handoff.awaitDraw(capture = true) }
        try {
            old.join()
            assertEquals(1, posted.size)
            posted.removeAt(0).invoke()
            assertFalse(latest.isCompleted)
            handoff.draw(content = {}, record = { recordings++ }, post = { posted.add(it) })
            assertEquals(1, recordings)
            assertFalse(latest.isCompleted)
            posted.single().invoke()
            withTimeout(5_000) { latest.join() }
        } finally {
            old.cancelAndJoin()
            latest.cancelAndJoin()
        }
    }

    @Test fun `closing does not start until the target has rendered`() = runBlocking {
        val handoff = ConversationSwitchHandoff()
        val rendered = CompletableDeferred<Unit>()
        var closing = false
        val switch = launch(start = CoroutineStart.UNDISPATCHED) {
            handoff.close(prepare = {
                rendered.await()
                true
            }) { closing = true }
        }
        try {
            assertFalse("target layout must finish before any closing movement", closing)
            rendered.complete(Unit)
            switch.join()
            assertTrue(closing)
        } finally {
            switch.cancelAndJoin()
        }
    }

    @Test fun `a superseded target cannot close the drawer`() = runBlocking {
        val handoff = ConversationSwitchHandoff()
        var closing = false
        handoff.close(prepare = { false }) { closing = true }
        assertFalse("an obsolete target must leave the newer drawer action in control", closing)
    }

    @Test fun `cancelling target preparation leaves the drawer in place`() = runBlocking {
        val rendered = CompletableDeferred<Unit>()
        var closing = false
        val switch = launch(start = CoroutineStart.UNDISPATCHED) {
            ConversationSwitchHandoff().close(prepare = {
                rendered.await()
                true
            }) { closing = true }
        }
        switch.cancelAndJoin()
        rendered.complete(Unit)
        assertFalse(closing)
    }

    @Test fun `a newer navigation during rendering rejects the old close`() = runBlocking {
        val intents = ConversationSwitchIntents()
        val token = intents.begin()
        val rendered = CompletableDeferred<Unit>()
        var closing = false
        val switch = launch(start = CoroutineStart.UNDISPATCHED) {
            ConversationSwitchHandoff().close(prepare = {
                rendered.await()
                intents.isCurrent(token)
            }) { closing = true }
        }
        intents.invalidate()
        val latest = intents.begin()
        rendered.complete(Unit)
        switch.join()
        intents.finish(token)
        assertFalse(closing)
        assertTrue(intents.busy.value)
        intents.finish(latest)
        assertFalse(intents.busy.value)
    }

    @Test fun `the latest switch remains busy until its close finishes`() = runBlocking {
        val intents = ConversationSwitchIntents()
        val token = intents.begin()
        val closed = CompletableDeferred<Unit>()
        val switch = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                ConversationSwitchHandoff().close(prepare = { true }) { closed.await() }
            } finally {
                intents.finish(token)
            }
        }
        assertTrue(intents.busy.value)
        closed.complete(Unit)
        switch.join()
        assertFalse(intents.busy.value)
    }

    @Test fun `drawer freeze cache reports recorded frame state across record and clear`() {
        val cache = DrawerFreezeCache()
        assertFalse(cache.hasFrame())
        cache.record(Size(1080f, 2400f))
        assertTrue(cache.hasFrame())
        assertTrue(cache.clear())
        assertFalse(cache.hasFrame())
    }

    @Test fun `markStale blocks freeze reuse while keeping clear true for GPU release`() {
        val cache = DrawerFreezeCache()
        val intents = ConversationSwitchIntents()
        val size = Size(1080f, 2400f)
        cache.record(size)
        assertTrue(cache.hasFrame())
        cache.markStale()
        assertFalse(cache.hasFrame())
        assertFalse(cache.takeForFreeze(size, intents))
        assertTrue(cache.clear())
        assertFalse(cache.clear())
    }

    @Test fun `parallel cold switch starts drawer close immediately and wakes reveal before subpixel tail ends`() = runBlocking {
        val handoff = ConversationSwitchHandoff()
        val steps = ArrayList<String>()
        val drawerNearSettled = CompletableDeferred<Boolean>()
        val drawerSubpixelTailDone = CompletableDeferred<Unit>()
        val targetRevealed = CompletableDeferred<Unit>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            handoff.closeParallel(
                startLoad = { steps.add("load") },
                closeDrawer = {
                    steps.add("close-start")
                    drawerSubpixelTailDone.await()
                    steps.add("close-tail-end")
                },
                awaitDrawerNearSettled = {
                    steps.add("wait-near-settled")
                    drawerNearSettled.await()
                },
                awaitReveal = {
                    steps.add("reveal-start")
                    targetRevealed.await()
                    steps.add("reveal-end")
                },
            )
        }
        try {
            assertEquals(listOf("load", "close-start", "wait-near-settled"), steps)
            // Waking at near-settled must start reveal even while closeDrawer is still in its subpixel tail.
            drawerNearSettled.complete(true)
            targetRevealed.complete(Unit)
            drawerSubpixelTailDone.complete(Unit)
            withTimeout(5_000) { job.join() }
            assertEquals(
                listOf("load", "close-start", "wait-near-settled", "reveal-start", "reveal-end", "close-tail-end"),
                steps,
            )
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test fun `parallel cold switch skips reveal if superseded before drawer settles`() = runBlocking {
        val handoff = ConversationSwitchHandoff()
        val steps = ArrayList<String>()
        handoff.closeParallel(
            startLoad = { steps.add("load") },
            closeDrawer = { steps.add("close") },
            awaitDrawerNearSettled = { false },
            awaitReveal = { steps.add("reveal") },
        )
        assertEquals(listOf("load", "close"), steps)
    }

    @Test fun `budgeted switch closes prepared when target finishes inside budget`() = runBlocking {
        val handoff = ConversationSwitchHandoff()
        val steps = ArrayList<String>()
        handoff.closeWithBudget(
            budgetMs = 200L,
            start = {
                steps.add("start")
                true
            },
            awaitReady = {
                steps.add("ready")
                true
            },
            closePrepared = { steps.add("close-prepared") },
            closeDeferred = { steps.add("close-deferred") },
            awaitReveal = { steps.add("reveal") },
        )
        assertEquals(listOf("start", "ready", "close-prepared"), steps)
    }

    @Test fun `budgeted switch falls back to deferred close and reveal when budget expires`() = runBlocking {
        val handoff = ConversationSwitchHandoff()
        val neverReady = CompletableDeferred<Boolean>()
        val steps = ArrayList<String>()
        handoff.closeWithBudget(
            budgetMs = 20L,
            start = {
                steps.add("start")
                true
            },
            awaitReady = {
                steps.add("await-ready")
                neverReady.await()
            },
            closePrepared = { steps.add("close-prepared") },
            closeDeferred = { steps.add("close-deferred") },
            awaitReveal = { steps.add("reveal") },
        )
        assertEquals(listOf("start", "await-ready", "close-deferred", "reveal"), steps)
    }

    @Test fun `budgeted switch aborts without closing when superseded`() = runBlocking {
        val handoff = ConversationSwitchHandoff()
        val steps = ArrayList<String>()
        handoff.closeWithBudget(
            budgetMs = 200L,
            start = {
                steps.add("start")
                true
            },
            awaitReady = {
                steps.add("superseded")
                false
            },
            closePrepared = { steps.add("close-prepared") },
            closeDeferred = { steps.add("close-deferred") },
            awaitReveal = { steps.add("reveal") },
        )
        assertEquals(listOf("start", "superseded"), steps)
    }
}
