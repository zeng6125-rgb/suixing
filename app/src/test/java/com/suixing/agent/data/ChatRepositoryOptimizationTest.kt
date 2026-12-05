package com.suixing.agent.data

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ChatRepositoryOptimizationTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val chatsDir: File get() = File(folder.root, "chats")
    private val storeDir: File get() = File(chatsDir, STORE_DIR)

    private fun repository(): ChatRepository {
        val context = mockk<Context>()
        every { context.filesDir } returns folder.root
        return ChatRepository(context)
    }

    private fun awaitNextMilli(previous: Long) {
        while (System.currentTimeMillis() <= previous) {
            Thread.sleep(2)
        }
    }

    private fun userMessage(id: String, text: String = id) =
        StoredMessage(id = id, role = Roles.USER, text = text)

    private fun assistantMessage(id: String, text: String = id) =
        StoredMessage(id = id, role = Roles.ASSISTANT, text = text)

    @Test
    fun `hasLiveDraft probes disk directly without creating chats dir`() {
        val repository = repository()
        assertFalse(repository.hasLiveDraft(""))
        assertFalse(repository.hasLiveDraft("c1"))
        assertFalse("Probing a missing draft must not create chats/", chatsDir.exists())

        assertTrue(chatsDir.mkdirs())
        val live = File(chatsDir, "c1.live.json")
        live.writeText("{}")
        assertTrue(repository.hasLiveDraft("c1"))

        assertTrue(live.delete())
        assertFalse(repository.hasLiveDraft("c1"))
    }

    @Test
    fun `readLastOpened handles missing blank and valid markers cleanly`() = runBlocking {
        val repository = repository()
        assertNull(repository.readLastOpened())
        assertFalse("Missing last-opened marker must not create chats/", chatsDir.exists())

        assertTrue(chatsDir.mkdirs())
        val marker = File(chatsDir, "last-opened")
        marker.writeText("   \n ")
        assertNull(repository.readLastOpened())
        assertFalse("Blank last-opened marker should be removed", marker.exists())

        repository.saveLastOpened("c1")
        assertEquals("c1", repository.readLastOpened())
    }

    @Test
    fun `load quarantines corrupt metas preserves corrupt logs and prunes stale generations`() = runBlocking {
        val repository = repository()
        assertEquals(
            ChatRepository.SaveResult.Written,
            repository.save(
                Conversation(
                    id = "c1",
                    title = "First",
                    messages = listOf(userMessage("m1"), assistantMessage("m2")),
                ),
            ),
        )
        val firstSavedAt = repository.conversations.value.single().updatedAt
        awaitNextMilli(firstSavedAt)
        assertEquals(
            ChatRepository.SaveResult.Written,
            repository.save(
                Conversation(
                    id = "c2",
                    title = "Second",
                    messages = listOf(userMessage("m3")),
                ),
            ),
        )

        File(storeDir, "c1.99$LOG_SUFFIX").writeText("{}\n")
        File(storeDir, "broken$META_SUFFIX").writeText("{not-json")
        File(storeDir, "broken.0$LOG_SUFFIX").writeText("keep\n")
        File(chatsDir, "legacy.json").writeText("{}")

        val reloaded = repository()
        reloaded.load()

        assertEquals(listOf("c2", "c1"), reloaded.conversations.value.map { it.id })
        assertTrue(reloaded.conversations.value.all { it.messages.isEmpty() })
        assertFalse("Stale generation log should be deleted", File(storeDir, "c1.99$LOG_SUFFIX").exists())
        assertTrue("Active generation log must remain", File(storeDir, "c1.0$LOG_SUFFIX").isFile)
        assertFalse("Corrupt meta should move out of store/", File(storeDir, "broken$META_SUFFIX").exists())
        assertTrue("Corrupt meta should be quarantined", File(chatsDir, "broken$META_SUFFIX.corrupt").isFile)
        assertTrue("Corrupt chat log must never be pruned", File(storeDir, "broken.0$LOG_SUFFIX").isFile)
    }

    @Test
    fun `save and updateMeta maintain sorted index and preserve flags`() = runBlocking {
        val repository = repository()
        val initial = listOf(userMessage("m1"), assistantMessage("m2"))
        repository.save(Conversation(id = "c1", title = "One", messages = initial))
        val t1 = repository.conversations.value.first { it.id == "c1" }.updatedAt
        awaitNextMilli(t1)
        repository.save(Conversation(id = "c2", title = "Two", messages = listOf(userMessage("m3"))))

        assertEquals(listOf("c2", "c1"), repository.conversations.value.map { it.id })

        repository.setPinned("c1", true)
        repository.setArchived("c1", true)
        val beforeMiss = repository.conversations.value
        assertNull(repository.updateMeta(id = "missing", title = "Noop"))
        assertSame(beforeMiss, repository.conversations.value)

        assertEquals(listOf("c2", "c1"), repository.conversations.value.map { it.id })
        val c1MetaOnly = repository.conversations.value.last()
        assertTrue(c1MetaOnly.pinned)
        assertTrue(c1MetaOnly.archived)

        val t2 = repository.conversations.value.first { it.id == "c2" }.updatedAt
        awaitNextMilli(t2)
        repository.save(
            Conversation(
                id = "c1",
                title = "One Updated",
                messages = initial + listOf(userMessage("m4"), assistantMessage("m5")),
            ),
        )

        assertEquals(listOf("c1", "c2"), repository.conversations.value.map { it.id })
        val updatedC1 = repository.conversations.value.first()
        assertEquals("One Updated", updatedC1.title)
        assertTrue(updatedC1.pinned)
        assertTrue(updatedC1.archived)
        assertEquals(4, updatedC1.messageCount)
    }

    @Test
    fun `readTailWindow and readEarlier slice multi-chunk logs with preamble accurately`() = runBlocking {
        val writer = repository()
        val largeBody = "x".repeat(120_000)
        val messages = listOf(
            assistantMessage("pre", "preamble"),
            userMessage("u1"),
            assistantMessage("a1"),
            userMessage("u2"),
            assistantMessage("a2", largeBody),
            userMessage("u3"),
            assistantMessage("a3", largeBody),
            userMessage("u4"),
            assistantMessage("a4", largeBody),
        )
        assertEquals(
            ChatRepository.SaveResult.Written,
            writer.save(Conversation(id = "big", title = "Big", messages = messages)),
        )

        val reader = repository()
        val tail = reader.readTailWindow("big", turns = 2)!!
        assertEquals(listOf("u3", "a3", "u4", "a4"), tail.first.messages.map { it.id })
        assertTrue(tail.second > 0L)

        val earlier = reader.readEarlier("big", endOffset = tail.second, turns = 3, expectGen = tail.third)!!
        assertTrue(earlier.atStart)
        assertEquals(0L, earlier.startOffset)
        assertEquals(listOf("pre", "u1", "a1", "u2", "a2"), earlier.messages.map { it.id })
    }
}
