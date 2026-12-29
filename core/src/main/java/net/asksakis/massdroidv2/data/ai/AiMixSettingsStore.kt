package net.asksakis.massdroidv2.data.ai

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.IOException
import java.util.Base64

/** The AI Smart Mix section as stored. [hasApiKey] says only that a key is stored, never its value. */
data class AiMixSettings(
    val enabled: Boolean,
    val preset: AiProviderPreset,
    val baseUrl: String,
    val modelId: String,
    val effort: AiReasoningEffort,
    val hasApiKey: Boolean,
    /** Whether the model may search the web for a described mix. Always false for a preset without web search. */
    val webSearch: Boolean = false,
)

/** What [AiMixSettingsStore.setApiKey] did. */
enum class AiKeyResult {
    STORED,

    /** The key was blank, so the stored one, if any, was removed. */
    REMOVED,

    /** The key holds a character that cannot be sent (see [isSendableApiKey]). Nothing changed. */
    INVALID,

    /** The device could not encrypt the key. Nothing changed. */
    NOT_ENCRYPTED,

    /** The provider or the address changed while the key was being encrypted. The key was not stored. */
    SERVER_CHANGED,
}

/**
 * Storage of the AI Smart Mix section. It has its own DataStore file, which the backup rules do
 * not include, so nothing here is restored onto another device: after a restore the section is
 * empty and the engine is off.
 *
 * [AiMixSettings.enabled] means "the connection test passed with exactly this configuration". Any
 * change to the provider, the address, the model, the reasoning effort or the key therefore turns
 * the engine off, and the settings screen turns it on again after a new test. Every such change
 * also counts up [revision], which is how the screen knows that the configuration it tested is
 * still the stored one, a replaced key included.
 *
 * The API key is stored encrypted with a key from the Android Keystore. Its value is given out
 * only by [connection] and [connectionFor], together with the address it belongs to; no flow carries it and nothing logs it. A stored key that can never be
 * decrypted again reads as "not set" and is removed. The key belongs to the server it was entered
 * for: switching the provider or changing the server of the address removes it.
 */
class AiMixSettingsStore(
    private val dataStore: DataStore<Preferences>,
    private val cipher: SecretCipher,
    /** The Keystore calls block, so they run here and not on the caller's thread. */
    private val cryptoDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    val settings: Flow<AiMixSettings> = dataStore.data
        .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
        .map(::toSettings)
        .distinctUntilChanged()

    /**
     * The last requests of described mixes that built a mix, newest first, at most
     * [MAX_RECENT_REQUESTS]. They are offered for reuse and never leave the device except as
     * the request of a new mix. They are not part of the connection, so a change to them does
     * not turn the engine off.
     */
    val recentRequests: Flow<List<String>> = dataStore.data
        .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
        .map { decodeRequests(it[KEY_RECENT_REQUESTS]) }
        .distinctUntilChanged()

    /** Puts [request] first in [recentRequests]. The same text, case ignored, is kept once. */
    suspend fun addRecentRequest(request: String) {
        val text = request.trim()
        if (text.isEmpty()) return
        dataStore.edit { prefs ->
            val kept = decodeRequests(prefs[KEY_RECENT_REQUESTS]).filterNot { it.equals(text, ignoreCase = true) }
            prefs[KEY_RECENT_REQUESTS] = Json.encodeToString(REQUESTS, (listOf(text) + kept).take(MAX_RECENT_REQUESTS))
        }
    }

    /** Forgets the recent requests, for the "reset recommendations" controls. */
    suspend fun clearRecentRequests() {
        dataStore.edit { it.remove(KEY_RECENT_REQUESTS) }
    }

    private fun decodeRequests(stored: String?): List<String> =
        if (stored == null) emptyList() else try {
            Json.decodeFromString(REQUESTS, stored)
        } catch (_: SerializationException) {
            emptyList()
        }

    suspend fun setEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_ENABLED] = enabled }
    }

    /** A number that changes with every change to the connection. See [enableIfUnchanged]. */
    suspend fun revision(): Int = dataStore.data.first()[KEY_REVISION] ?: 0

    /**
     * Turns the engine on if the connection is still the one that was tested, and says whether
     * it did. [revision] and [tested] are the revision and the settings read before the test.
     * The check and the write are one edit, so a change that lands while a connection test runs
     * cannot be enabled untested.
     *
     * The tested provider, address, model and effort are stored with the flag. A value that was
     * never stored reads as the preset's default, and a later release may change that default;
     * storing it keeps "on" bound to the configuration that passed the test.
     */
    suspend fun enableIfUnchanged(revision: Int, tested: AiMixSettings): Boolean {
        var enabled = false
        dataStore.edit { prefs ->
            val current = toSettings(prefs)
            enabled = (prefs[KEY_REVISION] ?: 0) == revision &&
                current.preset == tested.preset && current.baseUrl == tested.baseUrl &&
                current.modelId == tested.modelId && current.effort == tested.effort
            if (enabled) {
                prefs[KEY_PRESET] = tested.preset.storedId
                prefs[KEY_BASE_URL] = tested.baseUrl
                prefs[KEY_MODEL] = tested.modelId
                prefs[KEY_EFFORT] = tested.effort.storedId
                prefs[KEY_ENABLED] = true
            }
        }
        return enabled
    }

    /**
     * Switches the provider. The address and the reasoning effort go to the new preset's
     * defaults, and the model, the key, web search and the enabled flag are cleared: a model id
     * belongs to one provider, a key must not be sent to a provider it was not entered for, and
     * searches have a price of their own at each.
     */
    suspend fun setPreset(preset: AiProviderPreset) {
        dataStore.edit { prefs ->
            if (AiProviderPreset.fromStored(prefs[KEY_PRESET]) == preset && prefs[KEY_PRESET] != null) return@edit
            prefs[KEY_PRESET] = preset.storedId
            prefs[KEY_BASE_URL] = preset.defaultBaseUrl.orEmpty()
            prefs[KEY_EFFORT] = preset.defaultEffort.storedId
            prefs.remove(KEY_MODEL)
            prefs.remove(KEY_WEB_SEARCH)
            prefs.remove(KEY_API_KEY)
            prefs.connectionChanged()
        }
    }

    /**
     * Sets the address. When it names another server than the stored one (scheme, host or port),
     * the stored key is removed, so a key is never sent to a server it was not entered for. A
     * key stored while no usable address was set is kept, because it was bound to none yet.
     *
     * An address that carries a user name or a password is not stored, and false is returned:
     * the address is kept in plain text and shown on screen, and no request is sent to such an
     * address anyway (see [resolveAiEndpoint]).
     */
    suspend fun setBaseUrl(baseUrl: String): Boolean {
        val value = baseUrl.trim()
        if (hasAiUserInfo(value)) return false
        dataStore.edit { prefs ->
            val old = prefs[KEY_BASE_URL] ?: AiProviderPreset.fromStored(prefs[KEY_PRESET]).defaultBaseUrl.orEmpty()
            if (old == value) return@edit
            prefs[KEY_BASE_URL] = value
            if (sameAiServer(old, old) && !sameAiServer(old, value)) prefs.remove(KEY_API_KEY)
            prefs.connectionChanged()
        }
        return true
    }

    suspend fun setModelId(modelId: String) = setField(KEY_MODEL, modelId.trim())

    suspend fun setReasoningEffort(effort: AiReasoningEffort) = setField(KEY_EFFORT, effort.storedId)

    /**
     * Allows or stops web searches for described mixes. It does not turn the engine off: a model
     * that refuses to search still builds the mix without it.
     */
    suspend fun setWebSearch(allowed: Boolean) {
        dataStore.edit { it[KEY_WEB_SEARCH] = allowed }
    }

    /** Writes a connection field and turns the engine off when the value changed. */
    private suspend fun setField(key: Preferences.Key<String>, value: String) {
        dataStore.edit { prefs ->
            if (prefs[key] == value) return@edit
            prefs[key] = value
            prefs.connectionChanged()
        }
    }

    /**
     * Stores [key] encrypted; a blank key removes the stored one. A change turns the engine off
     * until the next connection test.
     */
    suspend fun setApiKey(key: String): AiKeyResult {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) {
            dataStore.edit { prefs ->
                if (prefs.remove(KEY_API_KEY) != null) prefs.connectionChanged()
            }
            return AiKeyResult.REMOVED
        }
        if (!isSendableApiKey(trimmed)) return AiKeyResult.INVALID
        val enteredFor = toSettings(dataStore.data.first())
        val blob = withContext(cryptoDispatcher) { cipher.encrypt(trimmed.toByteArray(Charsets.UTF_8)) }
            ?: return AiKeyResult.NOT_ENCRYPTED
        var stored = false
        dataStore.edit { prefs ->
            val current = toSettings(prefs)
            stored = current.preset == enteredFor.preset && current.baseUrl == enteredFor.baseUrl
            if (stored) {
                prefs[KEY_API_KEY] = Base64.getEncoder().encodeToString(blob)
                prefs.connectionChanged()
            }
        }
        return if (stored) AiKeyResult.STORED else AiKeyResult.SERVER_CHANGED
    }

    /** The stored address with its key, read together, so the key always belongs to the address. */
    suspend fun connection(): AiConnection = connectionIn(dataStore.data.first())

    /**
     * The connection of [settings], or null when the stored configuration is no longer that one.
     * Work that makes several calls asks before each one, so a provider switch, a new key or
     * turning the engine off in between ends it instead of sending a key to the previous server.
     * The web search setting is no part of the connection, so changing it ends nothing.
     */
    suspend fun connectionFor(settings: AiMixSettings): AiConnection? {
        val prefs = dataStore.data.first()
        return if (toSettings(prefs).copy(webSearch = settings.webSearch) == settings) connectionIn(prefs) else null
    }

    private suspend fun connectionIn(prefs: Preferences): AiConnection {
        val settings = toSettings(prefs)
        return AiConnection(settings.preset, settings.baseUrl, apiKeyIn(prefs))
    }

    /** The stored key alone, for tests. Callers use [connection], which keeps it with its address. */
    internal suspend fun apiKey(): String? = apiKeyIn(dataStore.data.first())

    /**
     * The API key, or null when none is stored or the stored one cannot be decrypted. A blob
     * that can never be read again is removed. One that failed because the key store did not
     * answer is kept for the next call.
     */
    private suspend fun apiKeyIn(snapshot: Preferences): String? {
        val stored = snapshot[KEY_API_KEY] ?: return null
        val blob = decodeBase64(stored)
        val decrypted = if (blob == null) Decrypted.Unreadable else withContext(cryptoDispatcher) { cipher.decrypt(blob) }
        return when (decrypted) {
            is Decrypted.Plain -> String(decrypted.bytes, Charsets.UTF_8)
            Decrypted.Unavailable -> null
            Decrypted.Unreadable -> {
                // Remove only the blob that failed, not a key the user stored in the meantime.
                dataStore.edit { prefs ->
                    if (prefs[KEY_API_KEY] == stored) {
                        prefs.remove(KEY_API_KEY)
                        prefs.connectionChanged()
                    }
                }
                null
            }
        }
    }

    /** Every change to the connection turns the engine off and counts up the revision. */
    private fun MutablePreferences.connectionChanged() {
        this[KEY_ENABLED] = false
        this[KEY_REVISION] = (this[KEY_REVISION] ?: 0) + 1
    }

    private fun toSettings(prefs: Preferences): AiMixSettings {
        val preset = AiProviderPreset.fromStored(prefs[KEY_PRESET])
        return AiMixSettings(
            enabled = prefs[KEY_ENABLED] ?: false,
            preset = preset,
            baseUrl = prefs[KEY_BASE_URL] ?: preset.defaultBaseUrl.orEmpty(),
            // Not stored means not chosen: the preset's default, if it has one. It is tested like any other.
            modelId = prefs[KEY_MODEL] ?: preset.defaultModelId,
            effort = AiReasoningEffort.fromStored(prefs[KEY_EFFORT]) ?: preset.defaultEffort,
            hasApiKey = prefs[KEY_API_KEY] != null,
            webSearch = preset.webSearchForm != null && prefs[KEY_WEB_SEARCH] == true,
        )
    }

    private fun decodeBase64(text: String): ByteArray? = try {
        Base64.getDecoder().decode(text)
    } catch (_: IllegalArgumentException) {
        null
    }

    companion object {
        /** The DataStore file name. It must stay out of the backup rules. */
        const val DATASTORE_NAME = "ai_mix"

        /** The alias of the Keystore key that encrypts the API key. */
        const val KEYSTORE_ALIAS = "massdroid_ai_mix_api_key"

        private val KEY_ENABLED = booleanPreferencesKey("enabled")
        private val KEY_REVISION = intPreferencesKey("revision")
        private val KEY_PRESET = stringPreferencesKey("preset")
        private val KEY_BASE_URL = stringPreferencesKey("base_url")
        private val KEY_MODEL = stringPreferencesKey("model_id")
        private val KEY_EFFORT = stringPreferencesKey("reasoning_effort")
        private val KEY_API_KEY = stringPreferencesKey("api_key_encrypted")
        private val KEY_WEB_SEARCH = booleanPreferencesKey("web_search")
        private val KEY_RECENT_REQUESTS = stringPreferencesKey("recent_requests")
        private val REQUESTS = ListSerializer(String.serializer())

        const val MAX_RECENT_REQUESTS = 5
    }
}
