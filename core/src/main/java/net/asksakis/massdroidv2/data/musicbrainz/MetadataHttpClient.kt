package net.asksakis.massdroidv2.data.musicbrainz

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The outcome of one GET. A failed request is told apart from an answer that there is nothing,
 * because only the second may be cached: a 503 from a busy MusicBrainz cached as "no article" hid
 * an album text for a month (2026-10-23).
 */
sealed interface Fetched {
    data class Body(val text: String) : Fetched

    /** 404: the thing asked for does not exist. A real answer. */
    data object Missing : Fetched

    /** Anything else: no network, a timeout ([code] is null), a server error, a rate limit. Worth asking again. */
    data class Failed(val code: Int?, val retryAfterSeconds: Long? = null) : Fetched {
        val rateLimited: Boolean get() = code == HTTP_UNAVAILABLE
    }

    private companion object {
        const val HTTP_UNAVAILABLE = 503
    }
}

/**
 * The GET that every MusicBrainz, Wikidata and Wikipedia request goes through, so each one carries
 * the same User-Agent. MusicBrainz rejects requests without a descriptive one.
 */
@Singleton
class MetadataHttpClient @Inject constructor(private val okHttpClient: OkHttpClient) {

    /** GET [url]. Blocking: call it off the main thread. */
    fun fetch(url: String): Fetched = try {
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        okHttpClient.newCall(request).execute().use { response ->
            when {
                response.isSuccessful -> response.body?.string()?.let { Fetched.Body(it) } ?: Fetched.Failed(response.code)
                response.code == HTTP_NOT_FOUND -> Fetched.Missing
                else -> {
                    Log.w(TAG, "GET ${response.code} for ${url.substringBefore('?')}")
                    Fetched.Failed(response.code, response.header("Retry-After")?.toLongOrNull())
                }
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "GET failed: ${e.message}")
        Fetched.Failed(code = null)
    }

    private companion object {
        const val TAG = "MetadataHttp"
        const val USER_AGENT = "MassDroid/2.x ( https://github.com/sfortis/massdroid_native )"
        const val HTTP_NOT_FOUND = 404
    }
}
