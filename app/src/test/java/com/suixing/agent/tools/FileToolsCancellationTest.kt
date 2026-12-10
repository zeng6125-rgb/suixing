package com.suixing.agent.tools

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertThrows
import org.junit.Test

class FileToolsCancellationTest {
    private fun cancellingTools(): FileTools {
        val context = mockk<Context> {
            every { getExternalFilesDir(null) } throws CancellationException("stopped")
            every { filesDir } throws CancellationException("stopped")
        }
        return FileTools(context)
    }

    @Test fun `write_file deliver_file and list_dir rethrow CancellationException`() {
        val tools = cancellingTools()
        assertThrows(CancellationException::class.java) {
            runBlocking {
                tools.execute(
                    "write_file",
                    buildJsonObject {
                        put("path", JsonPrimitive("note.txt"))
                        put("content", JsonPrimitive("hi"))
                    },
                )
            }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                tools.execute(
                    "deliver_file",
                    buildJsonObject { put("path", JsonPrimitive("note.txt")) },
                )
            }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                tools.execute(
                    "list_dir",
                    buildJsonObject { put("path", JsonPrimitive("~")) },
                )
            }
        }
    }
}
