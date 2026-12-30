package net.asksakis.massdroidv2.data.proximity

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import net.asksakis.massdroidv2.data.util.moveAsideAsCorrupt
import net.asksakis.massdroidv2.data.util.replaceTextAtomically
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "ProximityConfig"
private const val CONFIG_FILE = "proximity_config.json"

@Singleton
class ProximityConfigStore @Inject constructor(
    @ApplicationContext private val context: Context,
    private val json: Json
) {
    private val file: File get() = File(context.filesDir, CONFIG_FILE)
    private val _config = MutableStateFlow(ProximityConfig())
    val config: StateFlow<ProximityConfig> = _config.asStateFlow()
    private val mutex = Mutex()

    /** Publish what is on disk. A file that cannot be read leaves the published config as it is. */
    suspend fun load() = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                _config.value = readFile()
            } catch (e: Exception) {
                // The class only: a JSON error quotes the file, and the log can be shared.
                Log.w(TAG, "Could not read the config: ${e.javaClass.simpleName}")
            }
        }
    }

    /**
     * Apply a change to what is on disk.
     *
     * The starting point is read from the file inside the lock, not taken from [config], which
     * may never have been loaded. Building on the empty default would drop every room.
     *
     * A file that is not JSON, such as one cut in the middle, is moved aside and the change
     * starts from the defaults. A file that cannot be read, or JSON this version cannot decode,
     * aborts the change and stays as it is: a version that understands it can still use it.
     */
    suspend fun update(transform: (ProximityConfig) -> ProximityConfig) {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                try {
                    moveAsideIfNotJson()
                    val updated = transform(readFile()).normalized()
                    file.replaceTextAtomically(json.encodeToString(ProximityConfig.serializer(), updated))
                    _config.value = updated
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to save config: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    private fun moveAsideIfNotJson() {
        if (!file.exists()) return
        try {
            json.parseToJsonElement(file.readText())
        } catch (e: SerializationException) {
            val aside = file.moveAsideAsCorrupt()
            Log.e(TAG, "The config is not JSON, moved to ${aside.name}, starting from defaults")
        }
    }

    /** The config as it stands on disk. An absent file is the default one; a broken file throws. */
    private fun readFile(): ProximityConfig =
        if (file.exists()) {
            json.decodeFromString<ProximityConfig>(file.readText()).normalized()
        } else {
            ProximityConfig()
        }
}
