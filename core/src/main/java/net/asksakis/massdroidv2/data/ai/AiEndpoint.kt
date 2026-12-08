package net.asksakis.massdroidv2.data.ai

import net.asksakis.massdroidv2.data.websocket.isPrivateHost
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal sealed interface AiEndpoint {
    data class Ok(val url: HttpUrl) : AiEndpoint
    data class Rejected(val error: AiError) : AiEndpoint
}

/**
 * Builds the URL of [path] under [baseUrl], or says why no request may go there.
 *
 * Plain HTTP is accepted only for a host with a private address or name, which is how a local
 * Ollama or LM Studio server is reached. A private address proves nothing about who answers on
 * it: on a shared network any device can hold 192.168.1.10 or answer a .lan name. An API key is
 * therefore never sent over plain HTTP, and a connection that has one ([hasKey]) is refused with
 * [AiError.KeyOverHttp]. The listening data of a keyless local server does travel unencrypted on
 * that network.
 */
internal fun resolveAiEndpoint(baseUrl: String, path: String, hasKey: Boolean): AiEndpoint {
    val base = baseUrl.trim().trimEnd('/').toHttpUrlOrNull()
        ?: return AiEndpoint.Rejected(AiError.InvalidUrl)
    if (!base.isHttps) {
        if (!isPrivateHost(base.host)) return AiEndpoint.Rejected(AiError.InsecureUrl)
        if (hasKey) return AiEndpoint.Rejected(AiError.KeyOverHttp)
    }
    return AiEndpoint.Ok(base.newBuilder().addPathSegments(path).build())
}

/** Whether two base URLs name the same server: scheme, host and port. Text that is no URL names none. */
internal fun sameAiServer(first: String, second: String): Boolean {
    val a = first.trim().toHttpUrlOrNull() ?: return false
    val b = second.trim().toHttpUrlOrNull() ?: return false
    return a.scheme == b.scheme && a.host == b.host && a.port == b.port
}
