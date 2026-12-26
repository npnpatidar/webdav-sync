package com.webdavsync.sync

import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Result of a HEAD size probe. */
sealed class HeadResult {
    /** Trustworthy file size in bytes. */
    data class Size(val bytes: Long) : HeadResult()
    /** Server encoded the response (gzip despite identity): length untrusted but object exists. */
    object Encoded : HeadResult()
    /**
     * Verification is not possible: server does not implement HEAD (405/501)
     * or answers 200 without Content-Length. The object exists.
     */
    data class Unsupported(val code: Int) : HeadResult()
    /** Non-2xx (403 forbidden, 404 missing, 5xx …): upload verification failed. */
    data class Failed(val code: Int, val reason: String) : HeadResult()
}

/**
 * Minimal WebDAV client over OkHttp: PROPFIND (test/list), MKCOL, PUT,
 * HEAD, GET, DELETE. Basic auth (UTF-8, RFC 7617) is sent pre-emptively;
 * most self-hosted servers accept it.
 */
class WebDavClient(
    baseUrl: String,
    username: String,
    password: String,
    private val http: OkHttpClient = sharedHttp,
) : RemoteApi {

    // UTF-8 credentials: Nextcloud/SabreDAV advertise charset="UTF-8" for
    // Basic; OkHttp's 2-arg Credentials.basic() defaults to ISO-8859-1 and
    // mangles non-ASCII passwords/usernames.
    private val authHeader: String = Credentials.basic(username, password, Charsets.UTF_8)
    private val parsedBase: HttpUrl? = baseUrl.trim().toHttpUrlOrNull()
    private val normalizedBase: String = parsedBase?.let {
        it.newBuilder().query(null).fragment(null).build().toString().trimEnd('/')
    } ?: baseUrl.trim().trimEnd('/')

    init {
        // Reject legacy profiles that still embed credentials in the URL so
        // they are never sent/displayed as plaintext credentials. Store.load
        // migrates such profiles into the proper account fields.
        require(parsedBase?.username?.isNotEmpty() != true && parsedBase?.password?.isNotEmpty() != true) {
            "Base URL must not contain a username or password — remove them from the URL and use the account fields."
        }
    }

    private fun request(url: String, method: String, body: RequestBody? = null): Request =
        Request.Builder()
            .url(url)
            .header("Authorization", authHeader)
            // Identity encoding on every request: OkHttp's transparent gzip
            // decompresses GET bodies but NOT HEAD, so a gzipping server
            // (rclone does this) would report the *compressed* Content-Length
            // for HEAD — breaking upload size verification.
            .header("Accept-Encoding", "identity")
            .method(method, body)
            .build()

    private fun retryAfter(resp: Response): String? = resp.header("Retry-After")

    /** Human-readable error for an HTTP status (shared by all methods). */
    private fun httpFailure(method: String, path: String, code: Int, retryAfter: String?): IOException {
        val msg = when (code) {
            401 -> "$method $path: authentication failed (401) — check username/password. " +
                "Nextcloud with 2FA needs an app password."
            403 -> "$method $path: forbidden (403) — check the URL path and permissions. " +
                "Nextcloud Base URL must be https://host/remote.php/dav/files/<username> " +
                "(or https://host/remote.php/webdav/)."
            404 -> "$method $path: not found (404) — wrong path. Nextcloud Base URL must be " +
                "https://host/remote.php/dav/files/<username> (or https://host/remote.php/webdav/)."
            405 -> "$method $path: method not allowed (405)"
            409 -> "$method $path: conflict (409) — parent folder missing or the path is not a folder"
            413, 507 -> "$method $path: server storage quota or upload size limit exceeded ($code)"
            423 -> "$method $path: locked by another client or process (423) — try again later"
            429 -> "$method $path: rate limited (429) — too many requests" +
                (retryAfter?.let { "; retry after ${it}s" } ?: "")
            503 -> "$method $path: server unavailable or in maintenance mode (503)"
            else -> "$method $path: server answered HTTP $code"
        }
        return IOException(msg)
    }

    /** Reads at most [MAX_BODY_BYTES]; larger (or endless) bodies are rejected. */
    private fun readBodyCapped(resp: Response, what: String): String {
        val body = resp.body ?: return ""
        val limit = MAX_BODY_BYTES
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        body.byteStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (out.size() + read > limit) {
                    throw IOException("$what: server response is too large (limit ${limit / (1024 * 1024)} MB)")
                }
                out.write(buffer, 0, read)
            }
        }
        return out.toString("UTF-8")
    }

    private fun validateMultistatus(code: Int, body: String, path: String) {
        if (code != 207) throw httpFailure("PROPFIND", path, code, null)
        // A captive portal / login page / proxy error can be HTTP 200 HTML,
        // and a truncated/empty multistatus is not a valid listing either:
        // treating either as an empty folder would make the engine re-upload
        // everything and prune tombstones.
        if (!PropfindParser.isMultistatus(body)) {
            throw IOException("PROPFIND $path: not a WebDAV multistatus response (HTTP $code)")
        }
    }

    /** Null when the server answered like WebDAV; otherwise a human-readable diagnosis. */
    fun testConnection(): Boolean = testConnectionDetailed() == null

    fun testConnectionDetailed(): String? {
        return try {
            val req = request(normalizedBase + "/", "PROPFIND", PROPFIND_BODY)
                .newBuilder().header("Depth", "0").build()
            http.newCall(req).execute().use { resp ->
                val code = resp.code
                when {
                    code == 207 -> {
                        val text = readBodyCapped(resp, "Connection test")
                        if (PropfindParser.isMultistatus(text)) null
                        else "Server answered 207 but not a WebDAV multistatus response — check the URL."
                    }
                    code == 301 || code == 302 || code == 303 || code == 307 || code == 308 -> {
                        val location = resp.header("Location").orEmpty()
                        if (location.startsWith("https://", ignoreCase = true)) {
                            "Server redirects (HTTP $code) to HTTPS — use this Base URL: $location (without trailing slash)."
                        } else if (location.isNotEmpty()) {
                            "Server redirects (HTTP $code) to $location — use that URL as Base URL."
                        } else {
                            "Server answered with a redirect (HTTP $code) without a Location — check the Base URL."
                        }
                    }
                    code == 401 -> httpFailure("PROPFIND", "/", 401, null).message
                    code == 403 -> httpFailure("PROPFIND", "/", 403, null).message
                    code == 404 -> httpFailure("PROPFIND", "/", 404, null).message
                    code == 405 -> "Server answered HTTP 405 — this URL does not accept WebDAV PROPFIND. " +
                        "Nextcloud Base URL must be https://host/remote.php/dav/files/<username> " +
                        "(or https://host/remote.php/webdav/)."
                    else -> httpFailure("PROPFIND", "/", code, retryAfter(resp)).message
                }
            }
        } catch (e: Exception) {
            "Connection failed: ${e.message ?: e::class.java.simpleName}"
        }
    }

    /** Depth-1 listing of [remoteRelativePath] (relative to the base URL). */
    override fun list(remoteRelativePath: String): List<PropfindEntry> {
        val url = WebDavPaths.joinUrl(normalizedBase, remoteRelativePath).trimEnd('/') + "/"
        val req = request(url, "PROPFIND", PROPFIND_BODY)
            .newBuilder().header("Depth", "1").build()
        http.newCall(req).execute().use { resp ->
            val code = resp.code
            if (code != 207) throw httpFailure("PROPFIND", remoteRelativePath.ifEmpty { "/" }, code, retryAfter(resp))
            val text = readBodyCapped(resp, "PROPFIND $remoteRelativePath")
            validateMultistatus(code, text, "for $remoteRelativePath")
            val entries = PropfindParser.parse(text)
            // RFC 4918 §9.1: the multistatus of a PROPFIND on a collection
            // always contains the collection itself. Without that entry the
            // response is empty/partial and must not be treated as "no files".
            val self = decodedServerPath(remoteRelativePath).trimEnd('/')
            if (entries.none { it.decodedPath.trimEnd('/') == self }) {
                throw IOException(
                    "PROPFIND for $remoteRelativePath: multistatus is missing the folder entry " +
                        "(empty or partial response)",
                )
            }
            return entries
        }
    }

    /**
     * True when [remoteRelativePath] is an existing collection. Probes with
     * Depth 0 first; some servers reject Depth 0, so a Depth 1 listing that
     * returns a valid multistatus whose self entry is a collection also
     * proves it. A plain file at the path does NOT count.
     */
    private fun collectionExists(remoteRelativePath: String): Boolean {
        val self = decodedServerPath(remoteRelativePath).trimEnd('/')
        val url = WebDavPaths.joinUrl(normalizedBase, remoteRelativePath).trimEnd('/') + "/"
        for (depth in listOf("0", "1")) {
            val req = request(url, "PROPFIND", PROPFIND_BODY)
                .newBuilder().header("Depth", depth).build()
            val exists = runCatching {
                http.newCall(req).execute().use { resp ->
                    if (resp.code != 207) return@use false
                    val text = readBodyCapped(resp, "PROPFIND probe")
                    if (!PropfindParser.isMultistatus(text)) return@use false
                    PropfindParser.parse(text).firstOrNull { it.decodedPath.trimEnd('/') == self }
                        ?.isCollection == true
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

    private fun mkcolFailure(methodPath: String, code: Int): IOException = IOException(
        "MKCOL $code for $methodPath — create this folder on the server first, or check that " +
            "the account can write there. Nextcloud: Base URL must be " +
            "https://host/remote.php/dav/files/<username> (or /remote.php/webdav/).",
    )

    /**
     * MKCOL every missing segment of [remoteRelativePath]. Idempotent and
     * tolerant of real-world servers (seen live: "MKCOL 403" for existing
     * folders and servers rejecting the trailing slash):
     * - 200/201 created -> fine.
     * - 405 or 403/409/301/400/404 -> confirm via PROPFIND whether the
     *   collection already exists (a plain file at the path does NOT count);
     *   otherwise retry once without the trailing slash and probe again.
     * Only when the collection truly does not exist is an error raised.
     */
    override fun ensureCollection(remoteRelativePath: String) {
        val normalized = WebDavPaths.normalizeRemotePath(remoteRelativePath)
        if (normalized.isEmpty()) return
        val segments = normalized.split('/')
        var cumulative = ""
        for (segment in segments) {
            cumulative = if (cumulative.isEmpty()) segment else "$cumulative/$segment"
            val baseUrlForDir = WebDavPaths.joinUrl(normalizedBase, cumulative).trimEnd('/')
            val code = mkcol("$baseUrlForDir/")
            if (code == 201 || code == 200) continue
            if (code == 405 || code == 403 || code == 409 || code == 301 || code == 400 || code == 404) {
                if (collectionExists(cumulative)) continue
                // Retry without trailing slash (some servers reject "dir/").
                val retryCode = mkcol(baseUrlForDir)
                if (retryCode == 201 || retryCode == 200) continue
                if (collectionExists(cumulative)) continue
                throw mkcolFailure(cumulative, retryCode)
            }
            if (collectionExists(cumulative)) continue
            throw mkcolFailure(cumulative, code)
        }
    }

    override fun put(remoteRelativePath: String, body: RequestBody) {
        val url = WebDavPaths.joinUrl(normalizedBase, remoteRelativePath)
        // Create-only guard where the server honours it: if another device
        // created this name after our listing, fail instead of overwriting.
        val req = request(url, "PUT", body)
            .newBuilder().header("If-None-Match", "*").build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw httpFailure("PUT", remoteRelativePath, resp.code, retryAfter(resp))
            }
        }
    }

    /**
     * Size probe with explicit outcomes (see [HeadResult]).
     * 403 is a verification failure, not "HEAD unsupported" — a proxy or
     * permission rule blocking HEAD must not silently disable verification.
     */
    override fun head(remoteRelativePath: String): HeadResult {
        val url = WebDavPaths.joinUrl(normalizedBase, remoteRelativePath)
        val req = request(url, "HEAD", null)
        http.newCall(req).execute().use { resp ->
            val code = resp.code
            return when {
                resp.isSuccessful -> {
                    val encoding = resp.header("Content-Encoding")
                    if (encoding != null && !encoding.equals("identity", ignoreCase = true)) {
                        HeadResult.Encoded
                    } else {
                        val length = resp.header("Content-Length")?.toLongOrNull()
                        if (length != null && length >= 0) HeadResult.Size(length)
                        else HeadResult.Unsupported(code) // exists but length unknown
                    }
                }
                code == 405 || code == 501 -> HeadResult.Unsupported(code)
                code == 403 -> HeadResult.Failed(code, httpFailure("HEAD", remoteRelativePath, code, null).message!!)
                else -> HeadResult.Failed(code, "HTTP $code")
            }
        }
    }

    /** Convenience wrapper: trustworthy size or null (unknown/unavailable). */
    fun headSize(remoteRelativePath: String): Long? =
        (head(remoteRelativePath) as? HeadResult.Size)?.bytes

    /** Used only for test cleanup; the sync engine never deletes remote files. */
    fun delete(remoteRelativePath: String) {
        val url = WebDavPaths.joinUrl(normalizedBase, remoteRelativePath)
        val req = request(url, "DELETE", null)
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 404) {
                throw httpFailure("DELETE", remoteRelativePath, resp.code, retryAfter(resp))
            }
        }
    }

    override fun openGet(remoteRelativePath: String): ResponseBody {
        val url = WebDavPaths.joinUrl(normalizedBase, remoteRelativePath)
        val req = request(url, "GET", null)
        val resp = http.newCall(req).execute()
        if (!resp.isSuccessful) {
            val failure = httpFailure("GET", remoteRelativePath, resp.code, retryAfter(resp))
            resp.close()
            throw failure
        }
        val encoding = resp.header("Content-Encoding")
        if (encoding != null && !encoding.equals("identity", ignoreCase = true)) {
            resp.close()
            throw IOException(
                "GET $remoteRelativePath: server forced Content-Encoding: $encoding — cannot save raw file",
            )
        }
        return resp.body ?: run {
            resp.close()
            throw IOException("GET $remoteRelativePath: empty response body")
        }
    }

    /**
     * Decoded absolute server path for [remoteRelativePath], e.g.
     * base https://host/dav/files/me + "photos/a b" -> "/dav/files/me/photos/a b".
     * Uses OkHttp's canonical encoded base path (falls back gracefully for
     * unusual URLs) so raw spaces / percent-encoding / unicode usernames in
     * the Base URL are handled. Used to recognise (and skip) the collection
     * itself in PROPFIND replies.
     */
    override fun decodedServerPath(remoteRelativePath: String): String {
        val basePath = parsedBase?.encodedPath?.let { PropfindParser.percentDecode(it) }?.trimEnd('/')
            ?: runCatching { java.net.URI(normalizedBase).path }.getOrNull()?.trimEnd('/')
            ?: ""
        val rel = WebDavPaths.normalizeRelativePath(remoteRelativePath)
        return if (rel.isEmpty()) basePath.ifEmpty { "/" } else "$basePath/$rel"
    }

    companion object {
        const val MAX_BODY_BYTES = 8 * 1024 * 1024

        /** Shared client: one connection pool instead of one per rule. */
        internal val sharedHttp: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .writeTimeout(120, TimeUnit.SECONDS)
                // Never follow redirects automatically: OkHttp would turn a
                // 301 on PROPFIND/PUT into a GET (empty listing / lost body).
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        }

        private val PROPFIND_BODY =
            """<?xml version="1.0" encoding="utf-8" ?><propfind xmlns="DAV:"><prop><resourcetype/><getcontentlength/><getlastmodified/></prop></propfind>"""
                .toRequestBody("application/xml; charset=utf-8".toMediaType())
        private val EMPTY_BODY = ByteArray(0).toRequestBody(null)
    }
}

/** Interface implemented by [WebDavClient]; lets engine tests inject fakes. */
interface RemoteApi {
    fun list(remoteRelativePath: String): List<PropfindEntry>
    fun ensureCollection(remoteRelativePath: String)
    fun put(remoteRelativePath: String, body: RequestBody)
    fun head(remoteRelativePath: String): HeadResult
    fun openGet(remoteRelativePath: String): ResponseBody
    fun decodedServerPath(remoteRelativePath: String): String
}
