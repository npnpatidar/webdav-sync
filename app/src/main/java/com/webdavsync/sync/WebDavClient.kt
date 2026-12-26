package com.webdavsync.sync

import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit

/** Result of a HEAD size probe. */
sealed class HeadResult {
    /** Trustworthy file size in bytes. */
    data class Size(val bytes: Long) : HeadResult()
    /** Server encoded the response (gzip despite identity): length untrusted but object exists. */
    object Encoded : HeadResult()
    /** Server does not support HEAD (405/501) or hides it (403): object existence unverified. */
    data class Unsupported(val code: Int) : HeadResult()
    /** Non-2xx other than the cases above, or a missing Content-Length. */
    data class Failed(val code: Int, val reason: String) : HeadResult()
}

/**
 * Minimal WebDAV client over OkHttp: PROPFIND (test/list), MKCOL, PUT,
 * HEAD, GET, DELETE. Basic auth is sent pre-emptively; most self-hosted
 * servers accept it.
 */
class WebDavClient(
    private val baseUrl: String,
    username: String,
    password: String,
) {

    private val authHeader = Credentials.basic(username, password)
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        // Never follow redirects automatically: OkHttp would turn a 301 on
        // PROPFIND/PUT into a GET (empty listing / lost body). Callers use
        // trailing-slash collection URLs, which servers answer directly.
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private fun request(url: String, method: String, body: RequestBody? = null): Request =
        Request.Builder()
            .url(url)
            .header("Authorization", authHeader)
            // Identity encoding on every request: OkHttp's transparent gzip
            // decompresses GET bodies but NOT HEAD, so a gzipping server
            // (rclone does this) would report the *compressed* Content-Length
            // for HEAD — breaking upload size verification (found by the
            // live rclone test: 26-byte file reported as 20).
            .header("Accept-Encoding", "identity")
            .method(method, body)
            .build()

    private fun validateMultistatus(code: Int, body: String, what: String) {
        // A captive portal / login page / proxy error can be HTTP 200 HTML.
        // Treating that as an empty folder would make the engine re-upload
        // everything and prune tombstones — so it must be a hard error.
        if (code != 207 || !PropfindParser.isMultistatus(body)) {
            throw IOException("PROPFIND $what: not a WebDAV multistatus response (HTTP $code)")
        }
    }

    fun testConnection(): Boolean = testConnectionDetailed() == null

    /**
     * Null when the server answered like WebDAV; otherwise a human-readable
     * diagnosis (incl. Nextcloud's usual Base URL mistake: a 403 on
     * /remote.php/dav/files/<name> means <name> was taken as a username,
     * i.e. the Base URL is missing its own files/<username> segment).
     */
    fun testConnectionDetailed(): String? {
        val req = request(baseUrl.trimEnd('/') + "/", "PROPFIND", PROPFIND_BODY)
            .newBuilder().header("Depth", "0").build()
        return try {
            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string() ?: ""
                when {
                    resp.code == 207 && PropfindParser.isMultistatus(text) -> null
                    resp.code == 401 ->
                        "Authentication failed (401) — check username/password. " +
                            "Nextcloud with 2FA needs an app password."
                    resp.code == 403 ->
                        "Forbidden (403) — check the URL path and permissions. " +
                            "Nextcloud Base URL must be https://host/remote.php/dav/files/<username> " +
                            "(or https://host/remote.php/webdav/) and the folder must already exist."
                    resp.code == 404 ->
                        "Not found (404) — wrong Base URL path. " +
                            "Nextcloud Base URL must be https://host/remote.php/dav/files/<username> " +
                            "(or https://host/remote.php/webdav/)."
                    resp.code == 207 ->
                        "Server answered 207 but not a WebDAV multistatus response — check the URL."
                    else ->
                        "Server answered HTTP ${resp.code}, not WebDAV (expected 207)."
                }
            }
        } catch (e: Exception) {
            "Connection failed: ${e.message}"
        }
    }

    /** Depth-1 listing of [remoteRelativePath] (relative to the base URL). */
    fun list(remoteRelativePath: String): List<PropfindEntry> {
        val url = WebDavPaths.joinUrl(baseUrl, remoteRelativePath).trimEnd('/') + "/"
        val req = request(url, "PROPFIND", PROPFIND_BODY)
            .newBuilder().header("Depth", "1").build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string() ?: ""
            validateMultistatus(resp.code, text, "for $remoteRelativePath")
            return PropfindParser.parse(text)
        }
    }

    /**
     * True when [remoteRelativePath] is an existing collection. Probes with
     * Depth 0 first; some servers reject Depth 0, so a Depth 1 listing that
     * returns a valid multistatus also proves the collection exists.
     */
    private fun collectionExists(remoteRelativePath: String): Boolean {
        val url = WebDavPaths.joinUrl(baseUrl, remoteRelativePath).trimEnd('/') + "/"
        for (depth in listOf("0", "1")) {
            val req = request(url, "PROPFIND", PROPFIND_BODY)
                .newBuilder().header("Depth", depth).build()
            val exists = runCatching {
                http.newCall(req).execute().use { resp ->
                    val text = resp.body?.string() ?: ""
                    resp.code == 207 && PropfindParser.isMultistatus(text)
                }
            }.getOrDefault(false)
            if (exists) return true
        }
        return false
    }

    private fun mkcol(url: String): Int {
        val req = request(url, "MKCOL", EMPTY_BODY)
        http.newCall(req).execute().use { return it.code }
    }

    /**
     * MKCOL every missing segment of [remoteRelativePath]. Idempotent and
     * tolerant of real-world servers (found on a live server returning
     * "MKCOL 403"):
     * - 201/200 created, 405 already exists -> fine.
     * - Many servers answer 403/409/301/400 for an existing collection, or
     *   reject the trailing slash on MKCOL: retry without the slash, and if
     *   that still fails, confirm via PROPFIND whether it already exists.
     * Only when the collection truly does not exist is an error raised.
     */
    fun ensureCollection(remoteRelativePath: String) {
        val normalized = WebDavPaths.normalizeRemotePath(remoteRelativePath)
        if (normalized.isEmpty()) return
        val segments = normalized.split('/')
        var cumulative = ""
        for (segment in segments) {
            cumulative = if (cumulative.isEmpty()) segment else "$cumulative/$segment"
            val baseUrlForDir = WebDavPaths.joinUrl(baseUrl, cumulative).trimEnd('/')
            // Fast path (normal servers): MKCOL with trailing slash.
            val code = mkcol("$baseUrlForDir/")
            if (code == 201 || code == 200 || code == 405) continue
            // Already-exists is reported as 403/409/301/400 by several
            // servers (seen live: "MKCOL 403"). Confirm via PROPFIND first.
            if (code == 403 || code == 409 || code == 301 || code == 400 || code == 404) {
                if (collectionExists(cumulative)) continue
                // Retry without trailing slash (some servers reject "dir/").
                val retryCode = mkcol(baseUrlForDir)
                if (retryCode == 201 || retryCode == 200 || retryCode == 405) continue
                if (collectionExists(cumulative)) continue
                throw IOException(
                    "MKCOL $retryCode for $cumulative — create this folder on the server " +
                        "first, or check that the account can write there. Nextcloud: Base URL " +
                        "must be https://host/remote.php/dav/files/<username> (or /remote.php/webdav/).",
                )
            }
            // Anything else (401/500/507…): only tolerate if it exists.
            if (collectionExists(cumulative)) continue
            throw IOException(
                "MKCOL $code for $cumulative — create this folder on the server " +
                    "first, or check that the account can write there. Nextcloud: Base URL " +
                    "must be https://host/remote.php/dav/files/<username> (or /remote.php/webdav/).",
            )
        }
    }

    fun put(remoteRelativePath: String, body: RequestBody) {
        val url = WebDavPaths.joinUrl(baseUrl, remoteRelativePath)
        // Create-only guard where the server honours it: if another device
        // created this name after our listing, fail instead of overwriting.
        val req = request(url, "PUT", body)
            .newBuilder().header("If-None-Match", "*").build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("PUT ${resp.code} for $remoteRelativePath")
        }
    }

    /** Size probe with explicit outcomes (see [HeadResult]). */
    fun head(remoteRelativePath: String): HeadResult {
        val url = WebDavPaths.joinUrl(baseUrl, remoteRelativePath)
        val req = request(url, "HEAD", null)
        http.newCall(req).execute().use { resp ->
            val code = resp.code
            return when {
                resp.isSuccessful -> {
                    if (resp.headers["Content-Encoding"] != null) {
                        HeadResult.Encoded
                    } else {
                        val length = resp.headers["Content-Length"]?.toLongOrNull()
                        if (length != null && length >= 0) {
                            HeadResult.Size(length)
                        } else {
                            HeadResult.Failed(code, "no Content-Length")
                        }
                    }
                }
                code == 405 || code == 501 || code == 403 -> HeadResult.Unsupported(code)
                else -> HeadResult.Failed(code, "HTTP $code")
            }
        }
    }

    /** Convenience wrapper: trustworthy size or null (unknown/unavailable). */
    fun headSize(remoteRelativePath: String): Long? =
        (head(remoteRelativePath) as? HeadResult.Size)?.bytes

    /** Used only for test cleanup; the sync engine never deletes remote files. */
    fun delete(remoteRelativePath: String) {
        val url = WebDavPaths.joinUrl(baseUrl, remoteRelativePath)
        val req = request(url, "DELETE", null)
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 404) {
                throw IOException("DELETE ${resp.code} for $remoteRelativePath")
            }
        }
    }

    fun openGet(remoteRelativePath: String): ResponseBody {
        val url = WebDavPaths.joinUrl(baseUrl, remoteRelativePath)
        val req = request(url, "GET", null)
        val resp = http.newCall(req).execute()
        if (!resp.isSuccessful) {
            resp.close()
            throw IOException("GET ${resp.code} for $remoteRelativePath")
        }
        return resp.body ?: run {
            resp.close()
            throw IOException("Empty GET response for $remoteRelativePath")
        }
    }

    /**
     * Decoded absolute server path for [remoteRelativePath], e.g.
     * base https://host/dav/files/me + "photos/a b" -> "/dav/files/me/photos/a b".
     * Used to recognise (and skip) the collection itself in PROPFIND replies.
     */
    fun decodedServerPath(remoteRelativePath: String): String {
        val basePath = runCatching { URI(baseUrl).path }.getOrNull().orEmpty().trimEnd('/')
        val rel = WebDavPaths.normalizeRemotePath(remoteRelativePath)
        return if (rel.isEmpty()) basePath.ifEmpty { "/" } else "$basePath/$rel"
    }

    companion object {
        private val PROPFIND_BODY =
            """<?xml version="1.0" encoding="utf-8" ?><propfind xmlns="DAV:"><prop><resourcetype/><getcontentlength/><getlastmodified/></prop></propfind>"""
                .toRequestBody("application/xml; charset=utf-8".toMediaType())
        private val EMPTY_BODY = ByteArray(0).toRequestBody(null)
    }
}
