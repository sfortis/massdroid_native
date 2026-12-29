package net.asksakis.massdroidv2.data.ai

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Base64
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class AiMixSettingsStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val storedKey = stringPreferencesKey("api_key_encrypted")

    private val dataStore: DataStore<Preferences> by lazy {
        PreferenceDataStoreFactory.create(scope = scope) { folder.newFile("ai_mix.preferences_pb").also { it.delete() } }
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private val sharedKey: SecretKey by lazy { newAesKey() }

    private fun newAesKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    /** The production cipher with a key held in memory in place of the Android Keystore. */
    private fun store(key: SecretKey = newAesKey()) = AiMixSettingsStore(dataStore, AesGcmCipher(key = { key }))

    @Test
    fun `nothing stored reads as the OpenAI preset, disabled, with no key`() = runBlocking {
        val store = store()
        assertEquals(
            AiMixSettings(
                enabled = false,
                preset = AiProviderPreset.OPENAI,
                baseUrl = "https://api.openai.com/v1",
                modelId = "gpt-6.2-astra",
                effort = AiReasoningEffort.LOW,
                hasApiKey = false,
            ),
            store.settings.first(),
        )
        assertNull(store.apiKey())
    }

    @Test
    fun `key round trip`() = runBlocking {
        val store = store()
        assertEquals(AiKeyResult.STORED, store.setApiKey("  sk-test-value  "))
        assertEquals("sk-test-value", store.apiKey())
        assertTrue(store.settings.first().hasApiKey)
    }

    @Test
    fun `the key is not stored in the clear and each write differs`() = runBlocking {
        val store = store()
        store.setApiKey("sk-test-value")
        val first = dataStore.data.first()[storedKey]!!
        assertFalse(first.contains("sk-test-value"))
        assertFalse(String(Base64.getDecoder().decode(first), Charsets.ISO_8859_1).contains("sk-test-value"))
        store.setApiKey("sk-test-value")
        assertNotEquals(first, dataStore.data.first()[storedKey])
    }

    @Test
    fun `a blank key removes the stored one`() = runBlocking {
        val store = store()
        store.setApiKey("sk-test-value")
        assertEquals(AiKeyResult.REMOVED, store.setApiKey("   "))
        assertNull(store.apiKey())
        assertFalse(store.settings.first().hasApiKey)
    }

    @Test
    fun `a key encrypted with a lost key reads as not set and is removed`() = runBlocking {
        store(newAesKey()).setApiKey("sk-test-value")
        val restored = store(newAesKey())
        assertTrue(restored.settings.first().hasApiKey)
        assertNull(restored.apiKey())
        assertFalse(restored.settings.first().hasApiKey)
        assertNull(dataStore.data.first()[storedKey])
    }

    @Test
    fun `a damaged stored value reads as not set`() = runBlocking {
        val store = store()
        for (damaged in listOf("not base64 !!", "", Base64.getEncoder().encodeToString(ByteArray(5)))) {
            dataStore.edit { it[storedKey] = damaged }
            assertNull(damaged, store.apiKey())
            assertFalse(store.settings.first().hasApiKey)
        }
    }

    @Test
    fun `a tampered ciphertext reads as not set`() = runBlocking {
        val store = store()
        store.setApiKey("sk-test-value")
        val blob = Base64.getDecoder().decode(dataStore.data.first()[storedKey]!!)
        blob[blob.size - 1] = (blob[blob.size - 1].toInt() xor 1).toByte()
        dataStore.edit { it[storedKey] = Base64.getEncoder().encodeToString(blob) }
        assertNull(store.apiKey())
    }

    @Test
    fun `a cipher that cannot encrypt stores nothing`() = runBlocking {
        val broken = object : SecretCipher {
            override fun encrypt(plain: ByteArray): ByteArray? = null
            override fun decrypt(blob: ByteArray): Decrypted = Decrypted.Unavailable
        }
        val store = AiMixSettingsStore(dataStore, broken)
        assertEquals(AiKeyResult.NOT_ENCRYPTED, store.setApiKey("sk-test-value"))
        assertFalse(store.settings.first().hasApiKey)
    }

    @Test
    fun `a key that cannot be sent as a header is refused and nothing changes`() = runBlocking {
        val store = store()
        store.setApiKey("sk-good")
        store.setEnabled(true)
        for (bad in listOf("sk-te\u200Bst", "sk-κλειδί", "sk test", "sk\u00A0test")) {
            assertEquals(bad, AiKeyResult.INVALID, store.setApiKey(bad))
        }
        assertEquals("sk-good", store.apiKey())
        assertTrue(store.settings.first().enabled)
    }

    @Test
    fun `a key store that fails for now keeps the stored key`() = runBlocking {
        val real = AesGcmCipher(key = { sharedKey })
        var failing = true
        val flaky = object : SecretCipher {
            override fun encrypt(plain: ByteArray): ByteArray? = real.encrypt(plain)
            override fun decrypt(blob: ByteArray): Decrypted = if (failing) Decrypted.Unavailable else real.decrypt(blob)
        }
        val store = AiMixSettingsStore(dataStore, flaky)
        store.setApiKey("sk-test-value")
        store.setEnabled(true)

        assertNull(store.apiKey())
        assertTrue("the blob is kept", store.settings.first().hasApiKey)
        assertTrue("and the engine stays on", store.settings.first().enabled)

        failing = false
        assertEquals("sk-test-value", store.apiKey())
    }

    @Test
    fun `an address on another server removes the key, another path keeps it`() = runBlocking {
        val store = store()
        store.setPreset(AiProviderPreset.CUSTOM)
        store.setApiKey("sk-first")
        store.setBaseUrl("https://one.example/v1")
        assertEquals("a key stored before any address is kept", "sk-first", store.apiKey())

        store.setBaseUrl("https://one.example/api/v1")
        assertEquals("sk-first", store.apiKey())

        val otherServers = listOf("https://two.example/api/v1", "http://two.example/api/v1", "http://two.example:8080/api/v1", "nonsense")
        for (address in otherServers) {
            store.setApiKey("sk-again")
            store.setBaseUrl(address)
            assertNull(address, store.apiKey())
            assertFalse(address, store.settings.first().hasApiKey)
            store.setBaseUrl("https://one.example/v1")
        }
    }

    @Test
    fun `the engine is turned on only for the revision that was tested`() = runBlocking {
        val store = store()
        store.setApiKey("sk-first")
        val tested = store.revision()

        store.setApiKey("sk-second")
        val settings = store.settings.first()
        assertFalse("the key was replaced during the test", store.enableIfUnchanged(tested, settings))
        assertFalse(store.settings.first().enabled)

        assertTrue(store.enableIfUnchanged(store.revision(), store.settings.first()))
        assertTrue(store.settings.first().enabled)
    }

    @Test
    fun `every change to the connection changes the revision, a repeated value does not`() = runBlocking {
        val store = store()
        val changes: List<suspend () -> Unit> = listOf(
            { store.setPreset(AiProviderPreset.CUSTOM) },
            { store.setBaseUrl("https://one.example/v1") },
            { store.setModelId("model") },
            { store.setReasoningEffort(AiReasoningEffort.HIGH) },
            { store.setApiKey("sk-test") },
            { store.setApiKey("") },
        )
        for ((index, change) in changes.withIndex()) {
            val before = store.revision()
            change()
            assertNotEquals("change $index", before, store.revision())
            val after = store.revision()
            if (index != 4) change()
            assertEquals("repeat $index", after, store.revision())
        }
    }

    @Test
    fun `fields round trip`() = runBlocking {
        val store = store()
        store.setPreset(AiProviderPreset.CUSTOM)
        store.setBaseUrl(" http://192.168.1.10:11434/v1 ")
        store.setModelId(" llama3 ")
        store.setReasoningEffort(AiReasoningEffort.HIGH)
        store.setEnabled(true)
        assertEquals(
            AiMixSettings(true, AiProviderPreset.CUSTOM, "http://192.168.1.10:11434/v1", "llama3", AiReasoningEffort.HIGH, false),
            store.settings.first(),
        )
    }

    @Test
    fun `switching the preset resets address, effort, model, key and the enabled flag`() = runBlocking {
        val store = store()
        store.setModelId("gpt-x")
        store.setApiKey("sk-openai")
        store.setEnabled(true)

        store.setPreset(AiProviderPreset.OPENROUTER)
        assertEquals(
            AiMixSettings(false, AiProviderPreset.OPENROUTER, "https://openrouter.ai/api/v1", "openai/gpt-6.2-astra", AiReasoningEffort.LOW, false),
            store.settings.first(),
        )
        assertNull(store.apiKey())

        store.setPreset(AiProviderPreset.CUSTOM)
        val custom = store.settings.first()
        assertEquals("", custom.baseUrl)
        assertEquals(AiReasoningEffort.PROVIDER_DEFAULT, custom.effort)
    }

    @Test
    fun `any change to the connection turns the engine off`() = runBlocking {
        val store = store()
        val changes: List<suspend () -> Unit> = listOf(
            { store.setBaseUrl("https://other.example/v1") },
            { store.setModelId("another-model") },
            { store.setReasoningEffort(AiReasoningEffort.HIGH) },
            { store.setApiKey("sk-new") },
            { store.setApiKey("") },
        )
        for ((index, change) in changes.withIndex()) {
            store.setEnabled(true)
            change()
            assertFalse("change $index", store.settings.first().enabled)
        }
    }

    @Test
    fun `writing the value that is already stored keeps the engine on`() = runBlocking {
        val store = store()
        store.setBaseUrl("https://api.example/v1")
        store.setModelId("model")
        store.setReasoningEffort(AiReasoningEffort.MEDIUM)
        store.setEnabled(true)
        store.setBaseUrl(" https://api.example/v1 ")
        store.setModelId("model")
        store.setReasoningEffort(AiReasoningEffort.MEDIUM)
        store.setApiKey("  ")
        assertTrue(store.settings.first().enabled)
    }

    @Test
    fun `a key that cannot be decrypted turns the engine off`() = runBlocking {
        val first = store(newAesKey())
        first.setApiKey("sk-test-value")
        first.setEnabled(true)
        val restored = store(newAesKey())
        assertNull(restored.apiKey())
        assertFalse(restored.settings.first().enabled)
    }

    @Test
    fun `choosing the current preset again changes nothing`() = runBlocking {
        val store = store()
        store.setPreset(AiProviderPreset.OPENROUTER)
        store.setModelId("vendor/model")
        store.setApiKey("sk-or")
        store.setEnabled(true)
        store.setPreset(AiProviderPreset.OPENROUTER)
        val settings = store.settings.first()
        assertEquals("vendor/model", settings.modelId)
        assertTrue(settings.enabled)
        assertEquals("sk-or", store.apiKey())
    }

    @Test
    fun `enabling stores the tested configuration, so a later change of a preset default cannot change it`() = runBlocking {
        val store = store()
        val tested = store.settings.first()
        assertEquals("the test runs against the preset's defaults", AiProviderPreset.OPENAI.defaultModelId, tested.modelId)
        assertNull("nothing is stored before the test passes", dataStore.data.first()[stringPreferencesKey("model_id")])

        assertTrue(store.enableIfUnchanged(store.revision(), tested))

        val prefs = dataStore.data.first()
        assertEquals(tested.preset.storedId, prefs[stringPreferencesKey("preset")])
        assertEquals(tested.baseUrl, prefs[stringPreferencesKey("base_url")])
        assertEquals(tested.modelId, prefs[stringPreferencesKey("model_id")])
        assertEquals(tested.effort.storedId, prefs[stringPreferencesKey("reasoning_effort")])
        assertEquals(tested.copy(enabled = true), store.settings.first())
    }

    @Test
    fun `a connection is given out only for the settings it was asked for`() = runBlocking {
        val store = store()
        store.setApiKey("sk-openai")
        store.setEnabled(true)
        val atStart = store.settings.first()
        assertEquals("sk-openai", store.connectionFor(atStart)?.apiKey)

        store.setPreset(AiProviderPreset.OPENROUTER)
        store.setApiKey("sk-or")
        assertNull("the new key must not go with the old address", store.connectionFor(atStart))
        val now = store.connection()
        assertEquals(AiProviderPreset.OPENROUTER.defaultBaseUrl, now.baseUrl)
        assertEquals("sk-or", now.apiKey)
    }

    @Test
    fun `turning the engine off ends the connection of a running mix`() = runBlocking {
        val store = store()
        store.setApiKey("sk-openai")
        store.setEnabled(true)
        val atStart = store.settings.first()
        store.setEnabled(false)
        assertNull(store.connectionFor(atStart))
    }

    @Test
    fun `a key is not stored for a provider chosen while it was being encrypted`() = runBlocking {
        val key = newAesKey()
        val real = AesGcmCipher(key = { key })
        val switching = object : SecretCipher by real {
            override fun encrypt(plain: ByteArray): ByteArray? {
                runBlocking { store(key).setPreset(AiProviderPreset.OPENROUTER) }
                return real.encrypt(plain)
            }
        }
        val store = AiMixSettingsStore(dataStore, switching)
        assertEquals(AiKeyResult.SERVER_CHANGED, store.setApiKey("sk-openai"))
        assertNull(store.apiKey())
        assertFalse(store.settings.first().hasApiKey)
    }

    @Test
    fun `a configuration other than the tested one is not enabled`() = runBlocking {
        val store = store()
        val current = store.settings.first()
        val revision = store.revision()
        val others = listOf(
            current.copy(modelId = "another-model"),
            current.copy(baseUrl = "https://elsewhere.example/v1"),
            current.copy(effort = AiReasoningEffort.HIGH),
            current.copy(preset = AiProviderPreset.OPENROUTER),
        )
        for (other in others) {
            assertFalse("$other", store.enableIfUnchanged(revision, other))
            assertFalse(store.settings.first().enabled)
        }
        assertNull("a refused enable stores nothing", dataStore.data.first()[stringPreferencesKey("model_id")])
    }

    @Test
    fun `a preset switch goes to that preset's default model and turns the engine off`() = runBlocking {
        val store = store()
        store.setPreset(AiProviderPreset.OPENROUTER)
        assertEquals(AiProviderPreset.OPENROUTER.defaultModelId, store.settings.first().modelId)

        store.setEnabled(true)
        store.setPreset(AiProviderPreset.OPENAI)
        assertEquals(AiProviderPreset.OPENAI.defaultModelId, store.settings.first().modelId)
        assertFalse(store.settings.first().enabled)

        store.setEnabled(true)
        store.setModelId("another-model")
        assertEquals("another-model", store.settings.first().modelId)
        assertFalse(store.settings.first().enabled)
    }

    @Test
    fun `recent requests are kept newest first, each once, at most five, and do not turn the engine off`() = runBlocking {
        val store = store()
        store.setEnabled(true)
        for (i in 1..6) store.addRecentRequest("request $i")
        store.addRecentRequest("  REQUEST 3 ")
        store.addRecentRequest("   ")

        assertEquals(listOf("REQUEST 3", "request 6", "request 5", "request 4", "request 2"), store.recentRequests.first())
        assertTrue("the requests are not part of the connection", store.settings.first().enabled)

        store.clearRecentRequests()
        assertEquals(emptyList<String>(), store.recentRequests.first())
        assertTrue(store.settings.first().enabled)
    }

    @Test
    fun `an address with a user name or a password is not stored`() = runBlocking {
        val store = store()
        assertTrue(store.setBaseUrl("https://one.example/v1"))

        assertEquals(false, store.setBaseUrl("https://user:secret@two.example/v1"))
        assertEquals(false, store.setBaseUrl("https://user@two.example/v1"))

        assertEquals("https://one.example/v1", store.settings.first().baseUrl)
    }

    @Test
    fun `web search is off until allowed, leaves the engine on, and ends with the provider`() = runBlocking {
        val store = store()
        assertFalse(store.settings.first().webSearch)
        store.setEnabled(true)
        val before = store.settings.first()
        store.setWebSearch(true)
        assertTrue(store.settings.first().webSearch)
        assertTrue(store.settings.first().enabled)
        assertTrue("a running mix goes on", store.connectionFor(before) != null)

        store.setPreset(AiProviderPreset.OPENROUTER)
        assertFalse(store.settings.first().webSearch)
    }

    @Test
    fun `a custom server has no web search`() = runBlocking {
        val store = store()
        store.setPreset(AiProviderPreset.CUSTOM)
        store.setWebSearch(true)
        assertFalse(store.settings.first().webSearch)
    }
}
