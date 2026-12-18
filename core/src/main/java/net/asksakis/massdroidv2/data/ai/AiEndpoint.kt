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
 *
 * An address with a user name or a password in it is refused as [AiError.InvalidUrl]. OkHttp
 * does not send them, and the address is stored and shown in plain text, so a credential typed
 * there would be exposed and still not work. The API key field is the place for it.
 */
internal fun resolveAiEndpoint(baseUrl: String, path: String, hasKey: Boolean): AiEndpoint {
    if (hasAiUserInfo(baseUrl)) return AiEndpoint.Rejected(AiError.InvalidUrl)
    val base = baseUrl.trim().trimEnd('/').toHttpUrlOrNull()
        ?: return AiEndpoint.Rejected(AiError.InvalidUrl)
    if (!base.isHttps) {
        if (!isPrivateHost(base.host)) return AiEndpoint.Rejected(AiError.InsecureUrl)
        if (hasKey) return AiEndpoint.Rejected(AiError.KeyOverHttp)
    }
    return AiEndpoint.Ok(base.newBuilder().addPathSegments(path).build())
}

private fun HttpUrl.hasUserInfo(): Boolean = username.isNotEmpty() || password.isNotEmpty()

/**
 * Whether [baseUrl] carries a user name or a password, parsed or not: an "@" before the first
 * "/" after the scheme counts, so "user:pass@host/v1" without a scheme is caught too.
 */
internal fun hasAiUserInfo(baseUrl: String): Boolean {
    val text = baseUrl.trim()
    if (text.toHttpUrlOrNull()?.hasUserInfo() == true) return true
    val authority = text.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
    return '@' in authority
}

/** [baseUrl] for a log line or a message: never with the user name and password an address may carry. */
fun displayAiBaseUrl(baseUrl: String): String {
    if (!hasAiUserInfo(baseUrl)) return baseUrl
    val url = baseUrl.trim().toHttpUrlOrNull() ?: return HIDDEN_ADDRESS
    return url.newBuilder().username("").password("").build().toString()
}

/** Shown in place of an address that holds a credential and cannot be read as a URL. */
private const val HIDDEN_ADDRESS = "(address hidden)"

/** Whether two base URLs name the same server: scheme, host and port. Text that is no URL names none. */
internal fun sameAiServer(first: String, second: String): Boolean {
    val a = first.trim().toHttpUrlOrNull() ?: return false
    val b = second.trim().toHttpUrlOrNull() ?: return false
    return a.scheme == b.scheme && a.host == b.host && a.port == b.port
}
