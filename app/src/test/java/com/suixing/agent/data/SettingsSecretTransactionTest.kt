package com.suixing.agent.data

import org.junit.Assert.*
import org.junit.Test

class SettingsSecretTransactionTest {
    @Test fun migrationDetectsStandaloneSearchAndCustomHeaderSecrets() {
        assertTrue(hasPlainSecret("""{"searchApiKey":"search-only"}"""))
        assertTrue(hasPlainSecret("""{"requestHeaders":{"Authorization":"Bearer private"}}"""))
        assertFalse(hasPlainSecret("""{"searchApiKey":"enc1:already","requestHeaders":{"X-Key":"enc1:safe"}}"""))
    }

    @Test fun failedFieldAbortsInsteadOfReplacingCredentialsOrMixingProviders() {
        val previous = SecretBox.crypto
        try {
            SecretBox.crypto = object : SecretBox.Crypto {
                override fun encrypt(plain: String): String? = null
                override fun decrypt(stored: String): String = stored
            }
            val old = AppSettings(apiKey = "enc1:old")
            var persisted = old
            try {
                persisted = old.copy(searchApiKey = "new-secret").encryptedForStorage()
                fail("Encryption failure must abort the update")
            } catch (_: IllegalStateException) { }
            assertSame(old, persisted)
            assertEquals("enc1:old", persisted.apiKey)
        } finally {
            SecretBox.crypto = previous
        }
    }

    @Test fun encryptedForStorageAndDecryptedReuseUnchangedValuesAndKeepOrder() {
        val previous = SecretBox.crypto
        try {
            SecretBox.crypto = object : SecretBox.Crypto {
                override fun encrypt(plain: String): String = "enc1:$plain"
                override fun decrypt(stored: String): String = stored.removePrefix("enc1:")
            }
            val encrypted = AppSettings(
                apiKey = "enc1:top",
                providers = listOf(
                    ProviderConfig(id = "p1", apiKey = "enc1:k1"),
                    ProviderConfig(id = "p2", apiKey = ""),
                ),
                requestHeaders = emptyMap(),
            )
            assertSame(encrypted, encrypted.encryptedForStorage())

            val partial = encrypted.copy(
                providers = listOf(
                    ProviderConfig(id = "p1", apiKey = "enc1:k1"),
                    ProviderConfig(id = "p2", apiKey = "plain-k2"),
                ),
                requestHeaders = linkedMapOf("X-First" to "enc1:v1", "X-Second" to "plain-v2", "X-Third" to "enc1:v3"),
            )
            val saved = partial.encryptedForStorage()
            assertEquals(listOf("enc1:k1", "enc1:plain-k2"), saved.providers.map { it.apiKey })
            assertEquals(listOf("X-First", "X-Second", "X-Third"), saved.requestHeaders.keys.toList())
            assertEquals("enc1:plain-v2", saved.requestHeaders["X-Second"])

            val decrypted = saved.decrypted()
            assertEquals(listOf("k1", "plain-k2"), decrypted.providers.map { it.apiKey })
            assertEquals("v1", decrypted.requestHeaders["X-First"])
            assertEquals("plain-v2", decrypted.requestHeaders["X-Second"])
            assertSame(decrypted, decrypted.decrypted())
        } finally {
            SecretBox.crypto = previous
        }
    }
}
