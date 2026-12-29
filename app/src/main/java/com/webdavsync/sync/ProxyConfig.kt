package com.webdavsync.sync

import okhttp3.Credentials
import okhttp3.OkHttpClient
import java.net.InetSocketAddress
import java.net.Proxy

/**
 * Validated/proxy-wired settings for a profile. Supported proxy types are
 * `"HTTP"` (plain HTTP proxy, including HTTPS via CONNECT) and `"SOCKS"`
 * (SOCKS5 routing). `null`/blank disables the proxy.
 *
 * HTTP proxy Basic authentication is answered on a 407 challenge through
 * OkHttp's dedicated `proxyAuthenticator` (the proxy password is never sent
 * in the origin `Authorization` header). OkHttp itself does not implement
 * SOCKS username/password authentication; SOCKS credentials are stored for
 * consistency/future use but only affect HTTP proxies.
 */
data class ResolvedProxy(
    val type: Proxy.Type,
    val host: String,
    val port: Int,
    val username: String?,
    val password: String?,
)

object ProxyConfig {
    const val TYPE_HTTP = "HTTP"
    const val TYPE_SOCKS = "SOCKS"
    const val MIN_PORT = 1
    const val MAX_PORT = 65535

    /** Returns a user-facing validation error, or null when the config is valid/off. */
    fun validate(
        proxyType: String?,
        proxyHost: String?,
        proxyPort: Int?,
        proxyUsername: String? = null,
    ): String? {
        val type = proxyType?.trim().orEmpty()
        val host = proxyHost?.trim().orEmpty()
        val user = proxyUsername?.trim().orEmpty()
        if (type.isEmpty()) {
            return if (host.isNotEmpty() || proxyPort != null || user.isNotEmpty()) {
                "Choose a proxy type (HTTP or SOCKS) or clear the proxy host/port/username."
            } else {
                null
            }
        }
        if (type != TYPE_HTTP && type != TYPE_SOCKS) {
            return "Unsupported proxy type \"$type\" — use HTTP or SOCKS."
        }
        if (host.isEmpty()) return "Enter a proxy host."
        if (host.any { it.isWhitespace() }) return "Proxy host must not contain spaces."
        if (proxyPort == null) return "Enter a proxy port ($MIN_PORT–$MAX_PORT)."
        if (proxyPort !in MIN_PORT..MAX_PORT) return "Proxy port must be between $MIN_PORT and $MAX_PORT."
        return null
    }

    /** Resolves and validates the proxy; null means direct (no proxy). */
    fun resolve(
        proxyType: String?,
        proxyHost: String?,
        proxyPort: Int?,
        proxyUsername: String?,
        proxyPassword: String?,
    ): ResolvedProxy? {
        val error = validate(proxyType, proxyHost, proxyPort, proxyUsername)
        require(error == null) { error ?: "Invalid proxy configuration" }
        val type = proxyType?.trim().orEmpty()
        if (type.isEmpty()) return null
        return ResolvedProxy(
            type = if (type == TYPE_SOCKS) Proxy.Type.SOCKS else Proxy.Type.HTTP,
            host = proxyHost!!.trim(),
            port = proxyPort!!,
            username = proxyUsername?.trim()?.takeIf { it.isNotEmpty() },
            password = proxyPassword,
        )
    }

    /** Applies proxy routing and (for HTTP proxies with a username) Basic 407 auth. */
    fun apply(
        builder: OkHttpClient.Builder,
        proxyType: String?,
        proxyHost: String?,
        proxyPort: Int?,
        proxyUsername: String?,
        proxyPassword: String?,
    ) {
        val proxy = resolve(proxyType, proxyHost, proxyPort, proxyUsername, proxyPassword) ?: return
        builder.proxy(Proxy(proxy.type, InetSocketAddress.createUnresolved(proxy.host, proxy.port)))
        val username = proxy.username ?: return
        if (proxy.type != Proxy.Type.HTTP) return
        val credential = Credentials.basic(username, proxy.password.orEmpty(), Charsets.UTF_8)
        builder.proxyAuthenticator { _, response ->
            // Never loop: if this request already carried proxy credentials,
            // the proxy rejected them (407) — return null to surface the error.
            if (response.request.header("Proxy-Authorization") != null) {
                null
            } else {
                response.request.newBuilder()
                    .header("Proxy-Authorization", credential)
                    .build()
            }
        }
    }
}
