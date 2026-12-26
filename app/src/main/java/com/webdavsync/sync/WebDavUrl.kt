package com.webdavsync.sync

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Pure Base-URL validation/normalisation (unit-testable on the JVM). */
object WebDavUrl {

    data class Result(val normalized: String?, val error: String?)

    /**
     * Accepts only http(s) URLs with a host and no embedded credentials,
     * query or fragment (those silently break WebDAV path joining and can
     * leak secrets into stored metadata). Spaces/unicode in the path are
     * percent-encoded by OkHttp's HttpUrl parser.
     */
    data class LegacyUserInfo(val username: String, val password: String)

    /** Returns embedded credentials of a legacy URL, or null when there are none. */
    fun legacyUserInfo(raw: String): LegacyUserInfo? {
        val parsed = raw.trim().toHttpUrlOrNull() ?: return null
        if (parsed.username.isEmpty() && parsed.password.isEmpty()) return null
        return LegacyUserInfo(parsed.username, parsed.password)
    }

    /**
     * Strips embedded credentials/query/fragment from a legacy Base URL.
     * Returns null when the URL has no userinfo (nothing to migrate) or
     * cannot be parsed.
     */
    fun stripCredentials(raw: String): String? {
        val parsed = raw.trim().toHttpUrlOrNull() ?: return null
        if (parsed.username.isEmpty() && parsed.password.isEmpty()) return null
        return parsed.newBuilder()
            .username("")
            .password("")
            .query(null)
            .fragment(null)
            .build()
            .toString()
            .trimEnd('/')
    }

    fun validateAndNormalize(raw: String): Result {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return Result(null, "Enter the WebDAV Base URL.")
        if (!trimmed.startsWith("https://", true) && !trimmed.startsWith("http://", true)) {
            return Result(null, "Base URL must start with https:// (or http:// for a trusted LAN).")
        }
        val parsed = trimmed.toHttpUrlOrNull()
            ?: return Result(null, "That is not a valid URL. Example: https://host/remote.php/dav/files/<username>")
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
            return Result(null, "Remove the username/password from the URL — enter them in the fields below.")
        }
        if (parsed.query != null || parsed.fragment != null) {
            return Result(null, "Base URL must not contain ?query or #fragment.")
        }
        val clean = parsed.newBuilder()
            .query(null)
            .fragment(null)
            .build()
            .toString()
            .trimEnd('/')
        return Result(clean, null)
    }
}
