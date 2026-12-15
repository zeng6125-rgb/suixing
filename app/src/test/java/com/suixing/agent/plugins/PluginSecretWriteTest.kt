package com.suixing.agent.plugins

import com.suixing.agent.data.SecretBox
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Entire env.json must survive a partial failure to encrypt (#58). */
class PluginSecretWriteTest {
    @get:Rule val folder = TemporaryFolder()

    @Before fun setupCrypto() {
        SecretBox.crypto = SecretBox.IdentityCrypto
    }

    @After fun restoreCrypto() {
        SecretBox.crypto = SecretBox.KeystoreCrypto
    }

    @Test fun `editing several env vars is atomic when one cannot encrypt`() = runBlocking {
        val root = folder.newFolder("plugins")
        File(root, "test-plugin").mkdirs()
        val store = PluginStore(root)
        store.setEnvValues("test-plugin", mapOf("OLD" to "old-secret", "OTHER" to "old-value"))
        val file = File(root, "test-plugin/env.json")
        val before = file.readBytes()

        SecretBox.crypto = object : SecretBox.Crypto {
            override fun encrypt(plain: String): String? =
                if (plain == "cannot-encrypt") null else plain
            override fun decrypt(stored: String): String = stored
        }
        val result = runCatching {
            store.setEnvValues("test-plugin", mapOf(
                "OLD" to "new-secret",
                "OTHER" to "cannot-encrypt",
            ))
        }
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        assertTrue(before.contentEquals(file.readBytes()))
        assertFalse(File(root, "test-plugin/env.json.tmp").exists())

        SecretBox.crypto = SecretBox.IdentityCrypto
        assertEquals("old-secret", store.env("test-plugin")["OLD"])
        assertEquals("old-value", store.env("test-plugin")["OTHER"])
    }

    @Test fun `env retries after a temporary decryption failure without a file change`() = runBlocking {
        val root = folder.newFolder("plugins-retry")
        File(root, "p1").mkdirs()
        val store = PluginStore(root)
        var calls = 0
        SecretBox.crypto = object : SecretBox.Crypto {
            override fun encrypt(plain: String) = "enc1:$plain"
            override fun decrypt(stored: String) = if (++calls == 1) "" else stored.removePrefix("enc1:")
        }
        store.setEnvValues("p1", mapOf("VALUE" to "ready"))
        assertEquals("", store.env("p1")["VALUE"])
        assertEquals("ready", store.env("p1")["VALUE"])
    }

    @Test fun `env and SecretBox cache decrypted secrets and invalidate on update or uninstall`() = runBlocking {
        val root = folder.newFolder("plugins-cache")
        File(root, "p1").mkdirs()
        val store = PluginStore(root)
        var decryptCalls = 0
        SecretBox.crypto = object : SecretBox.Crypto {
            override fun encrypt(plain: String): String = "enc1:$plain"
            override fun decrypt(stored: String): String {
                decryptCalls++
                return stored.removePrefix("enc1:")
            }
        }

        store.setEnvValues("p1", mapOf("TOKEN" to "v1", "PLAIN" to "v2"))
        assertEquals(0, decryptCalls)

        val first = store.env("p1")
        assertEquals(mapOf("TOKEN" to "v1", "PLAIN" to "v2"), first)
        assertEquals(2, decryptCalls)

        // Repeated reads hit cache without invoking crypto.decrypt again.
        assertEquals(first, store.env("p1"))
        assertEquals("v1", SecretBox.decrypt("enc1:v1"))
        assertEquals(2, decryptCalls)

        // Updating env invalidates PluginStore cache and decrypts only the new ciphertext.
        store.setEnvValues("p1", mapOf("TOKEN" to "v3"))
        val updated = store.env("p1")
        assertEquals(mapOf("TOKEN" to "v3", "PLAIN" to "v2"), updated)
        assertEquals(3, decryptCalls)

        // Uninstalling clears cached env for that plugin.
        store.uninstall("p1", wipe = true)
        assertTrue(store.env("p1").isEmpty())
    }
}
