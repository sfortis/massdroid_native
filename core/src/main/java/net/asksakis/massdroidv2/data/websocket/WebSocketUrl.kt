package net.asksakis.massdroidv2.data.websocket

/** [path] of the server at [serverUrl] as a WebSocket address: http becomes ws and https becomes wss. */
internal fun webSocketUrl(serverUrl: String, path: String): String {
    val base = serverUrl.trimEnd('/')
    val address = when {
        base.startsWith(HTTPS, ignoreCase = true) -> "wss://" + base.drop(HTTPS.length)
        base.startsWith(HTTP, ignoreCase = true) -> "ws://" + base.drop(HTTP.length)
        else -> base
    }
    return "$address/$path"
}

private const val HTTP = "http://"
private const val HTTPS = "https://"
