package run.freefall.android.core

import java.net.URI

/** Where the brain listens, parsed from the WebSocket URL. */
data class Endpoint(val host: String, val port: Int) {
    val loopback: Boolean
        get() = host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]"
}

/** `ws://127.0.0.1:8765/v1/session` -> host 127.0.0.1, port 8765; null when the URL is not ws(s). */
fun parseEndpoint(url: String): Endpoint? {
    val uri = try {
        URI(url.trim())
    } catch (_: Exception) {
        return null
    }
    val scheme = uri.scheme?.lowercase()
    if (scheme != "ws" && scheme != "wss") return null
    val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
    val defaultPort = if (scheme == "wss") 443 else 80
    val port = if (uri.port > 0) uri.port else defaultPort
    return Endpoint(host, port)
}
