package com.webdavsync.sync

import com.webdavsync.data.ServerProfile
import com.webdavsync.data.WebDavAuth
import okhttp3.Authenticator
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.Route
import okio.Buffer
import okio.BufferedSink
import okio.BufferedSource
import okio.Sink
import okio.Source
import okio.Timeout
import okio.buffer
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

/** Result of a HEAD size probe. */
sealed class HeadResult {
    /** Trustworthy file size in bytes. */
    data class Size(val bytes: Long, val checksum: ServerChecksum? = null) : HeadResult()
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

/** Result of a (possibly resumed) GET request. */
sealed class RangeGetResult {
    /**
     * HTTP 206 partial content. [start]..[endInclusive] describe the bytes in
     * [body]; [total] is the complete resource size when the server sent a
     * numeric total (null for `*`).
     */
    data class Partial(
        val body: ResponseBody,
        val start: Long,
        val endInclusive: Long,
        val total: Long?,
        /**
         * Parsed `Digest` response header when present and valid (DAV-09).
         * On a 206 this covers only this partial byte range, NOT the assembled
         * full file; the engine intentionally does not treat it as a full-file
         * checksum (listing checksum still applies to the assembled file).
         */
        val checksum: ServerChecksum? = null,
    ) : RangeGetResult()

    /** HTTP 200 full resource (including when the server ignored Range). */
    data class Full(
        val body: ResponseBody,
        /** Parsed `Digest` response header when present and valid (DAV-09). */
        val checksum: ServerChecksum? = null,
    ) : RangeGetResult()

    /** HTTP 412 precondition failed (If-Match). */
    data class PreconditionFailed(val message: String) : RangeGetResult()

    /** HTTP 416 requested range not satisfiable; [total] parsed from Content-Range when present. */
    data class Unsatisfiable(val total: Long?, val message: String) : RangeGetResult()
}

/** Parsed GET response with optional server `Digest` checksum metadata (DAV-09). */
data class GetResponse(
    val body: ResponseBody,
    val checksum: ServerChecksum? = null,
)

/**
 * Post-upload / post-listing remote file metadata. Fields are null when the
 * server omitted the corresponding property. [size] is the reported
 * Content-Length (null when unknown).
 */
data class RemoteStat(
    val size: Long?,
    val lastModifiedEpochMs: Long?,
    val etag: String?,
)

/** Mapped HTTP error status; still an IOException so existing callers keep working. */
class HttpStatusException(
    val code: Int,
    message: String,
    val retryAfterSeconds: Long? = null,
) : IOException(message)

/**
 * Non-retryable protocol violation from the server (malformed Content-Range,
 * forced Content-Encoding, unexpected status/empty body). Subclass of
 * IOException so callers that catch IOException still treat it as a failure.
 */
class InvalidResponseException(message: String) : IOException(message)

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
    private val auth: WebDavAuth = WebDavAuth.BASIC,
    /**
     * Maximum total attempts for idempotent requests on transient errors
     * (0 or 1 = single attempt/no retries; 2..10 = total attempts; values
     * outside 0..10 are clamped). Historically named `retries`, the retry
     * interceptor treats this value as the total attempt count.
     */
    retries: Int = 0,
    /** Optional pinned leaf certificate SHA-256 hex (self-signed servers). */
    pinnedCertSha256: String = "",
    /** Connect timeout in seconds (clamped to 1..600); null keeps injected client timeout. */
    connectTimeoutSeconds: Int? = null,
    /** Read timeout in seconds (clamped to 1..600); null keeps injected client timeout. */
    readTimeoutSeconds: Int? = null,
    /** Write timeout in seconds (clamped to 1..600); null keeps injected client timeout. */
    writeTimeoutSeconds: Int? = null,
    /**
     * Send `Expect: 100-continue` on PUT requests. A 417 response is retried
     * once without `Expect` (the server rejected the expectation before
     * processing the PUT). Limitation: if a server silently ignores Expect,
     * OkHttp can wait up to the read timeout for `100 Continue`; default off.
     */
    private val expectContinue: Boolean = false,
    /** False forces HTTP/1.1 (no HTTP/2 negotiation). */
    http2Enabled: Boolean = true,
    /** True rejects non-https Base URLs (clear IllegalArgumentException). */
    requireHttps: Boolean = false,
    /** Optional user-imported CA chain in PEM; pinned leaf takes precedence over it. */
    customCaPem: String? = null,
    /** Optional Base64 PKCS#12/.pfx client certificate (decrypted in memory only). */
    clientP12Base64: String? = null,
    /** Password for [clientP12Base64]; never logged/included in errors. */
    clientCertPassword: String? = null,
    /** Proxy protocol: "HTTP" or "SOCKS"; null/blank = direct. */
    proxyType: String? = null,
    proxyHost: String? = null,
    proxyPort: Int? = null,
    proxyUsername: String? = null,
    proxyPassword: String? = null,
    /**
     * Cap for the per-client global 429 cooldown in seconds (0 disables;
     * clamped to 0..RetryAfter.MAX_SECONDS; default 60). When any request
     * receives HTTP 429, subsequent requests on this client first wait for
     * the Retry-After/fallback cooldown (bounded by this cap). Cooldown state
     * is per client, process-memory only and not persisted; there is no
     * public client reset API.
     */
    globalBackoffMaxSeconds: Long = RetryAfterTracker.DEFAULT_MAX_BACKOFF_SECONDS,
    /** Injectable monotonic clock (ms) for the global 429 cooldown deadline (JVM tests). */
    private val backoffClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    /** Injectable wall clock (epoch ms) used only to parse HTTP-date Retry-After (JVM tests). */
    private val backoffWallClockMs: () -> Long = { System.currentTimeMillis() },
    /** Injectable sleep function for the global 429 cooldown (JVM tests; must advance [backoffClockMs]). */
    private val backoffSleepMs: (Long) -> Unit = { ms -> if (ms > 0L) Thread.sleep(ms) },
    /**
     * XFER-04 file body rate limits in bytes/second (0 = unlimited). One
     * upload limiter and one download limiter are created per client and
     * shared across all transfers (streams/retries) of its rule run, so the
     * aggregate body rate obeys the configured limit. Control requests are
     * never wrapped/throttled.
     */
    private val uploadLimitBytesPerSec: Long = 0L,
    private val downloadLimitBytesPerSec: Long = 0L,
    /** Injectable monotonic clock/sleep/cancellation for deterministic bandwidth tests. */
    private val bandwidthClockNanos: () -> Long = { System.nanoTime() },
    private val bandwidthSleepNanos: (Long) -> Unit = BandwidthLimiter.DEFAULT_SLEEP_NANOS,
    /**
     * Hard wait cancellation predicate. On downloads it aborts a throttled
     * wait with [java.io.InterruptedIOException] (the engine's temp/resume
     * cleanup handles the partial body). On uploads it is treated as
     * cooperative release so an in-flight PUT is never aborted mid-body and
     * cannot leave a partial remote overwrite.
     */
    private val bandwidthCancelled: () -> Boolean = { false },
    /**
     * Cooperative pause/cancel predicate: stops waiting and bypasses
     * remaining pacing without throwing, so the current PUT/GET finishes at
     * full link speed and the engine stops at the next safe file boundary.
     */
    private val bandwidthReleased: () -> Boolean = { false },
) : RemoteApi {

    private val retryTracker: RetryAfterTracker = RetryAfterTracker(
        maxBackoffSeconds = globalBackoffMaxSeconds,
        clockMs = backoffClockMs,
        wallClockMs = backoffWallClockMs,
        sleepMs = backoffSleepMs,
    )

    /**
     * Total retries performed by this client's [RetryInterceptor], 417 Expect
     * replays and Digest-auth replays, exposed to the engine through
     * [RemoteApi.requestRetryCount] for per-transfer diagnostics. Best-effort:
     * transparent retries performed internally by OkHttp's
     * RetryAndFollowUpInterceptor (e.g. connection recovery or its own 503
     * Retry-After handling before our application interceptor sees the
     * response) are not counted. Monotonic process-local counter only; never
     * persisted or sent anywhere.
     */
    private val requestRetries = java.util.concurrent.atomic.AtomicLong(0L)

    override fun requestRetryCount(): Long = requestRetries.get()

    private val uploadLimiter: BandwidthLimiter? = BandwidthLimiter.forRate(
        uploadLimitBytesPerSec.coerceIn(0L, Bandwidth.MAX_LIMIT_BYTES_PER_SEC),
        clockNanos = bandwidthClockNanos,
        sleepNanos = bandwidthSleepNanos,
        // Never abort an in-flight PUT mid-body: pause/cancel/system-stop all
        // release pacing so the body finishes completely, then the engine
        // stops at the next safe boundary.
        cancelled = { false },
        released = { bandwidthReleased() || bandwidthCancelled() },
    )
    private val downloadLimiter: BandwidthLimiter? = BandwidthLimiter.forRate(
        downloadLimitBytesPerSec.coerceIn(0L, Bandwidth.MAX_LIMIT_BYTES_PER_SEC),
        clockNanos = bandwidthClockNanos,
        sleepNanos = bandwidthSleepNanos,
        cancelled = bandwidthCancelled,
        released = bandwidthReleased,
    )

    private val effectiveRetries: Int = retries.coerceIn(MIN_RETRIES, MAX_RETRIES)
    private val effectiveConnectTimeout: Int? =
        connectTimeoutSeconds?.coerceIn(MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS)
    private val effectiveReadTimeout: Int? =
        readTimeoutSeconds?.coerceIn(MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS)
    private val effectiveWriteTimeout: Int? =
        writeTimeoutSeconds?.coerceIn(MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS)

    // UTF-8 credentials: Nextcloud/SabreDAV advertise charset="UTF-8" for
    // Basic; OkHttp's 2-arg Credentials.basic() defaults to ISO-8859-1 and
    // mangles non-ASCII passwords/usernames.
    private val authHeader: String = Credentials.basic(username, password, Charsets.UTF_8)
    private val parsedBase: HttpUrl? = baseUrl.trim().toHttpUrlOrNull()
    private val normalizedBase: String = parsedBase?.let {
        it.newBuilder().query(null).fragment(null).build().toString().trimEnd('/')
    } ?: baseUrl.trim().trimEnd('/')

    init {
        // Validate Base URL/credentials/HTTPS BEFORE constructing any derived
        // OkHttp client, proxy authenticator or TLS/key material so the most
        // fundamental configuration error is reported first.
        // Reject legacy profiles that still embed credentials in the URL so
        // they are never sent/displayed as plaintext credentials. Store.load
        // migrates such profiles into the proper account fields.
        require(parsedBase?.username?.isNotEmpty() != true && parsedBase?.password?.isNotEmpty() != true) {
            "Base URL must not contain a username or password — remove them from the URL and use the account fields."
        }
        if (requireHttps) {
            require(parsedBase?.isHttps == true) {
                "HTTPS is required for this profile — Base URL must start with https://"
            }
        }
    }

    // Transport controls, digest auth, retries and pinned TLS live on a
    // derived client sharing the connection pool/dispatcher.
    private val client: OkHttpClient = http.newBuilder().apply {
        // Never follow redirects, even when an injected caller client enabled
        // them (OkHttp would turn a PROPFIND/PUT redirect into GET).
        followRedirects(false)
        followSslRedirects(false)
        effectiveConnectTimeout?.let { connectTimeout(it.toLong(), TimeUnit.SECONDS) }
        effectiveReadTimeout?.let { readTimeout(it.toLong(), TimeUnit.SECONDS) }
        effectiveWriteTimeout?.let { writeTimeout(it.toLong(), TimeUnit.SECONDS) }
        if (!http2Enabled) protocols(listOf(Protocol.HTTP_1_1))
        if (auth == WebDavAuth.DIGEST) {
            authenticator(DigestAuthenticator(username, password) { requestRetries.incrementAndGet() })
        }
        // Global 429 cooldown is outermost so it observes the final response
        // of a request (including after per-request retries) and applies the
        // cooldown before every subsequent request on this client.
        // Sync-collection-only hard-cancel predicate hook: lets a predicate
        // flip abort REPORT and Depth-0 sync-token PROPFIND retry/backoff and
        // global-cooldown waits between slices without changing the existing
        // cancellation behavior of other methods.
        val syncCollectionCancelCheck: (Request) -> Boolean = { request ->
            (request.method == SyncCollection.REPORT_METHOD ||
                request.tag(SyncTokenProbeTag::class.java) != null) && bandwidthCancelled()
        }
        addInterceptor(GlobalBackoffInterceptor(retryTracker, syncCollectionCancelCheck))
        if (effectiveRetries > 0) {
            addInterceptor(RetryInterceptor(effectiveRetries, retryTracker, {
                requestRetries.incrementAndGet()
            }, syncCollectionCancelCheck))
        }
        // DAV-05: proxy routing and Basic 407 proxy auth (applies to every request).
        ProxyConfig.apply(this, proxyType, proxyHost, proxyPort, proxyUsername, proxyPassword)
        // DAV-03: custom CA, client certificate and/or leaf pin (hostname checked always).
        TlsCertificates.createTlsSetup(
            customCaPem = customCaPem,
            clientP12Base64 = clientP12Base64,
            clientCertPassword = clientCertPassword,
            pinnedCertSha256 = pinnedCertSha256,
        )?.let { tls ->
            sslSocketFactory(tls.socketFactory, tls.trustManager)
            hostnameVerifier(tls.hostnameVerifier)
        }
    }.build()

    private fun request(url: String, method: String, body: RequestBody? = null): Request {
        // XFER-04: pace only PUT file body bytes (never control requests or
        // headers). Unlimited limits leave the body untouched (fast path).
        val effectiveBody = if (method == "PUT" && uploadLimiter != null && body != null) {
            body.withBandwidthLimit(uploadLimiter)
        } else {
            body
        }
        return Request.Builder()
            .url(url)
            .apply { if (auth == WebDavAuth.BASIC) header("Authorization", authHeader) }
            // Identity encoding on every request: OkHttp's transparent gzip
            // decompresses GET bodies but NOT HEAD, so a gzipping server
            // (rclone does this) would report the *compressed* Content-Length
            // for HEAD — breaking upload size verification.
            .header("Accept-Encoding", "identity")
            // DAV-09: ask GET/PUT/HEAD for common strong checksums. Servers
            // that do not implement Digest simply ignore the header.
            .apply {
                if (method == "GET" || method == "PUT" || method == "HEAD") {
                    header("Want-Digest", Checksum.WANT_DIGEST)
                }
            }
            .apply { if (expectContinue && method == "PUT") header("Expect", "100-continue") }
            .method(method, effectiveBody)
            .build()
    }

    private fun throttleDownloadBody(body: ResponseBody): ResponseBody {
        val limiter = downloadLimiter ?: return body
        return body.withBandwidthLimit(limiter)
    }

    private fun responseChecksum(resp: Response): ServerChecksum? =
        Checksum.preferred(Checksum.parseDigestHeaders(resp.headers("Digest")))

    /**
     * Executes a PUT. When `Expect: 100-continue` was sent and the server
     * answers 417 Expectation Failed, retries the exact request once without
     * `Expect` (417 means the server rejected the expectation before the body
     * was processed, so create-only/replace semantics stay intact).
     */
    private fun executePut(request: Request): Response {
        val first = client.newCall(request).execute()
        if (expectContinue && request.method == "PUT" && first.code == 417 &&
            request.header("Expect") != null
        ) {
            first.close()
            requestRetries.incrementAndGet()
            val retry = request.newBuilder().removeHeader("Expect").build()
            return client.newCall(retry).execute()
        }
        return first
    }

    private fun retryAfter(resp: Response): String? = resp.header("Retry-After")

    /** Human-readable error for an HTTP status (shared by all methods). */
    private fun httpFailure(method: String, path: String, code: Int, retryAfter: String?): HttpStatusException {
        val retrySeconds = RetryAfter.parseSeconds(retryAfter)
        val msg = when (code) {
            401 -> "$method $path: authentication failed (401) — check username/password. " +
                "Nextcloud with 2FA needs an app password."
            403 -> "$method $path: forbidden (403) — check the URL path and permissions. " +
                "Nextcloud Base URL must be https://host/remote.php/dav/files/<username> " +
                "(or https://host/remote.php/webdav/)."
            404 -> "$method $path: not found (404) — wrong path. Nextcloud Base URL must be " +
                "https://host/remote.php/dav/files/<username> (or https://host/remote.php/webdav/)."
            405 -> "$method $path: method not allowed (405)"
            408 -> "$method $path: request timed out (408) — try again later"
            409 -> "$method $path: conflict (409) — parent folder missing or the path is not a folder"
            412 -> "$method $path: precondition failed (412) — the remote file changed or a condition was not met"
            417 -> "$method $path: server rejected the Expect header (417) — retry without Expect failed"
            413 -> "$method $path: upload too large (413) — server rejected the file size; check the server upload limit"
            423 -> "$method $path: locked by another client or process (423) — try again later"
            424 -> "$method $path: failed dependency (424) — a required precondition or parent operation failed"
            429 -> "$method $path: rate limited (429) — too many requests" +
                (retrySeconds?.let { "; retry after ${it}s" } ?: "")
            500 -> "$method $path: server error (HTTP 500) — try again later"
            502 -> "$method $path: bad gateway (HTTP 502) — upstream server unavailable; try again later"
            503 -> "$method $path: server unavailable or in maintenance mode (503)"
            504 -> "$method $path: gateway timeout (HTTP 504) — upstream server timed out; try again later"
            507 -> "$method $path: insufficient storage (507) — server storage quota exceeded"
            else -> "$method $path: server answered HTTP $code"
        }
        return HttpStatusException(
            code = code,
            message = msg,
            retryAfterSeconds = retrySeconds,
        )
    }

    /**
     * Validates a 207 Multi-Status body for MOVE/DELETE/PUT: all per-resource
     * statuses 2xx succeeds; any non-2xx or malformed/empty multistatus throws
     * an IOException listing the failed resources.
     */
    private fun requireMultiStatusSuccess(resp: Response, method: String, path: String) {
        val text = readBodyCapped(resp, "$method $path")
        val outcome = PropfindParser.parseMultiStatusOutcome(text)
            ?: throw IOException("$method $path: HTTP 207 response was not a valid multistatus")
        if (outcome.responseCount == 0) {
            throw IOException("$method $path: HTTP 207 response contained no resource statuses")
        }
        if (outcome.failures.isNotEmpty()) {
            val shown = outcome.failures.take(MAX_MULTISTATUS_FAILURES)
            val details = shown.joinToString("; ") { failure ->
                // Server-controlled href/reason values are sanitized to prevent
                // UI/log injection and unbounded messages.
                val href = sanitizeForMessage(failure.href, 200).ifEmpty { "resource" }
                if (failure.status > 0) {
                    "$href: HTTP ${failure.status}" +
                        (sanitizeForMessage(failure.reason, 120).takeIf { it.isNotEmpty() }?.let { " $it" } ?: "")
                } else {
                    "$href: ${sanitizeForMessage(failure.reason, 120).ifEmpty { "invalid status" }}"
                }
            }
            val omitted = outcome.failures.size - shown.size
            val suffix = if (omitted > 0) "; … and $omitted more failure(s)" else ""
            val capped = (details + suffix).take(MAX_MULTISTATUS_DETAIL_CHARS)
            throw IOException("$method $path: partial failure (207): $capped")
        }
    }

    /** Strips CR/LF/control chars and caps length for server-controlled text. */
    private fun sanitizeForMessage(value: String, maxLength: Int): String =
        value.replace('\r', ' ')
            .replace('\n', ' ')
            .map { ch -> if (ch.isISOControl()) ' ' else ch }
            .joinToString("")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(maxLength)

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
                    throw IOException("$what: server response is too large (limit ${limit / (1024 * 1024)} MiB)")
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
            client.newCall(req).execute().use { resp ->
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
        client.newCall(req).execute().use { resp ->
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
     * DAV-02 S4: RFC 6578 `REPORT sync-collection` for the collection at
     * [remoteRelativePath] (relative to the Base URL; empty or "/" = Base URL
     * collection). The request-URI is the encoded collection URL with a
     * trailing slash; `Depth: 0`, `Content-Type: application/xml;
     * charset=utf-8` and the exact XML body from
     * [SyncCollection.buildReportBody] are sent via REPORT. Auth, TLS, proxy,
     * timeouts, redirect non-following, global 429 backoff and retry
     * semantics are the same as other control requests; REPORT is
     * idempotent/read-only and retried on transient 429/502/503/504/network
     * errors by [RetryInterceptor], never on protocol/parse failures.
     *
     * Path safety: traversal/dot segments, NUL/control characters and
     * backslashes are rejected before any network request (static error, no
     * path/token echoed). Both the decoded request path and the percent-encoded
     * wire path must fit within [SyncCollectionLimits.maxHrefChars] (clamped
     * to 4096), so encoding expansion (e.g. non-ASCII names) cannot produce an
     * overlong request path. The expected origin for absolute response hrefs is
     * derived from the Base URL scheme/host/port (default ports equivalent).
     * [origin] is a caller-trusted, test/canonicalisation-only override (for
     * example RFC example hosts); it is validated strictly before any network
     * request as an `http`/`https` origin with a host/effective port and no
     * userinfo, query, fragment or non-root path (invalid values throw a static
     * [IllegalArgumentException] with zero requests sent). Production callers
     * MUST pass null so the origin always derives from the authenticated Base
     * URL; never pass untrusted or server-controlled input as [origin].
     *
     * Response handling:
     * - 207: the body is streamed directly into [SyncCollection.parse] (no
     *   intermediate copy) and read at most `maxXmlBytes + 1` bytes, where
     *   `maxXmlBytes` is [SyncCollectionLimits.maxXmlBytes] clamped to 8 MiB;
     *   a declared Content-Length over the cap fails closed before reading.
     *   Malformed, empty, hostile/DTD/XXE, wrong-namespace,
     *   duplicate/contradictory, out-of-root, invalid-UTF-8 or oversize bodies
     *   return a [SyncCollectionReportResult.Multistatus] with
     *   `response.error != null` / `requiresFallback` (fail closed, no partial
     *   entries or token). Body read I/O errors fail closed as
     *   `INPUT_READ_ERROR`; cancellation propagates as [CancellationException].
     *   Child-403 traversal failures and request-URI 207+507 truncation are
     *   preserved exactly from the parser.
     * - 403/507: the error body is read bounded to the clamped `maxXmlBytes`
     *   (Content-Length precheck plus streaming cap), decoded as strict UTF-8
     *   (invalid bytes fail closed) and parsed once with
     *   [SyncCollection.parseErrorBody]. Only `DAV:valid-sync-token` (403) and
     *   `DAV:number-of-matches-within-limits` (507) return
     *   [SyncCollectionReportResult.Fallback] carrying that single parsed
     *   [SyncCollectionErrorBody]; empty/oversized/invalid-UTF-8/malformed/
     *   DTD/wrong-namespace/HTML or generic 403/507 bodies are never masked as
     *   fallback and throw [HttpStatusException]. The raw error body is never
     *   retained.
     * - 400/405/409/415/422/501 return
     *   [SyncCollectionReportResult.Fallback] with
     *   [SyncCollectionFallbackReason.UNSUPPORTED_PROTOCOL].
     * - 401, non-token 403, 404, 429, other 5xx, redirects (never followed)
     *   and non-207 2xx responses (including 200/204/206) throw
     *   [HttpStatusException] preserving the HTTP status and Retry-After
     *   seconds. In particular, HTTP 404 is always a hard
     *   [HttpStatusException] with `code == 404` (never a fallback or empty
     *   delta), so S5 can drive its existing missing-root flow from it.
     *   Exception messages are static and never include the sync token,
     *   response body, member href or collection path.
     * - Cancellation: thread interruption, OkHttp call cancellation and the
     *   client's hard-cancel predicate propagate as [CancellationException].
     *   For REPORT the predicate is also checked before each retry attempt,
     *   each retry/backoff sleep slice, each global-cooldown slice and before
     *   every response body read. Limitation: flipping only the predicate
     *   cannot interrupt a blocking TCP connect or an in-flight socket read
     *   mid-call (no watcher thread is created); that flip is observed when
     *   the socket operation returns or the configured connect/read timeout
     *   fires. Use OkHttp call cancellation or thread interruption to abort an
     *   in-flight connect/read promptly.
     *
     * Existing client methods and capability probing are unchanged; this
     * method performs no persistence and never deletes remote resources
     * (removed-member 404 entries are reported only).
     */
    override fun reportSyncCollection(
        remoteRelativePath: String,
        syncToken: String?,
        syncLevel: SyncLevel,
        limit: Int?,
        initialSync: Boolean,
        limits: SyncCollectionLimits,
        origin: String?,
    ): SyncCollectionReportResult {
        if (isReportCancelled(null)) throw CancellationException("Canceled")
        val effectiveLimits = limits.clamped()
        val normalizedPath = normalizeSyncCollectionPath(remoteRelativePath, effectiveLimits)
        val requestPath = decodedServerPath(normalizedPath)
        if (requestPath.length > effectiveLimits.maxHrefChars) {
            throw IllegalArgumentException("REPORT sync-collection: invalid collection path")
        }
        val url = WebDavPaths.joinUrl(normalizedBase, normalizedPath).trimEnd('/') + "/"
        val wirePathLength = url.toHttpUrlOrNull()?.encodedPath?.length ?: url.length
        if (wirePathLength > effectiveLimits.maxHrefChars) {
            throw IllegalArgumentException("REPORT sync-collection: invalid collection path")
        }
        val expectedOrigin = origin?.also {
            validateReportOrigin(it, effectiveLimits, initialSync)
        } ?: syncCollectionExpectedOrigin()
            ?: throw IllegalArgumentException("REPORT sync-collection: invalid Base URL")
        val bodyText = try {
            SyncCollection.buildReportBody(syncToken, syncLevel, limit)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("REPORT sync-collection: ${e.message ?: "invalid request"}")
        }
        val req = request(
            url,
            SyncCollection.REPORT_METHOD,
            bodyText.toRequestBody(SyncCollection.CONTENT_TYPE.toMediaType()),
        ).newBuilder()
            .header("Depth", SyncCollection.REPORT_DEPTH)
            .build()
        val call = client.newCall(req)
        val resp = try {
            call.execute()
        } catch (e: IOException) {
            if (isReportCancelled(call)) throw CancellationException("Canceled")
            throw e
        }
        resp.use { response ->
            if (isReportCancelled(call)) throw CancellationException("Canceled")
            val code = response.code
            if (code == 207) {
                val body = response.body
                if (body != null && body.contentLength() > effectiveLimits.maxXmlBytes) {
                    return SyncCollectionReportResult.Multistatus(
                        SyncCollectionResponse(
                            error = SyncCollectionError(
                                SyncCollectionErrorCode.INPUT_TOO_LARGE,
                                "response body exceeds size limit",
                            ),
                        ),
                    )
                }
                val parsed = try {
                    if (body == null) {
                        SyncCollection.parse(
                            "",
                            requestPath,
                            expectedOrigin,
                            effectiveLimits,
                            initialSync,
                        )
                    } else {
                        ReportCancellationInputStream(body.byteStream()) {
                            isReportCancelled(call)
                        }.use { input ->
                            SyncCollection.parse(
                                input,
                                requestPath,
                                expectedOrigin,
                                effectiveLimits,
                                initialSync,
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    if (isReportCancelled(call)) throw CancellationException("Canceled")
                    throw e
                }
                if (isReportCancelled(call)) throw CancellationException("Canceled")
                return SyncCollectionReportResult.Multistatus(parsed)
            }
            if (code == 403 || code == 507) {
                val errorText = readReportErrorBody(response, effectiveLimits.maxXmlBytes, call)
                if (isReportCancelled(call)) throw CancellationException("Canceled")
                val errorBody = SyncCollection.parseErrorBody(code, errorText, effectiveLimits)
                val reason = SyncCollectionClient.classifyParsedHttpFallback(code, errorBody)
                if (reason != null) {
                    return SyncCollectionReportResult.Fallback(
                        reason = reason,
                        httpStatus = code,
                        errorBody = errorBody,
                    )
                }
                throw reportHttpFailure(code, retryAfter(response))
            }
            if (code in setOf(400, 405, 409, 415, 422, 501)) {
                // Drain a bounded amount so small error bodies do not prevent
                // connection reuse; classification never inspects these.
                readReportErrorBody(response, MAX_REPORT_ERROR_DRAIN_BYTES, call)
                if (isReportCancelled(call)) throw CancellationException("Canceled")
                return SyncCollectionReportResult.Fallback(
                    reason = SyncCollectionFallbackReason.UNSUPPORTED_PROTOCOL,
                    httpStatus = code,
                )
            }
            throw reportHttpFailure(code, retryAfter(response))
        }
    }

    /**
     * DAV-02 S5: read-only Depth-0 `PROPFIND` requesting only
     * `DAV:sync-token` (RFC 6578 §3.1 / §4) used to capture a token BEFORE
     * the authoritative full recursive listing. It never sends a REPORT and
     * never persists anything. The request uses the same URL/path safety,
     * auth, TLS, proxy, retry and cancellation handling as other PROPFIND
     * requests; request paths are validated/capped before any network call.
     *
     * Outcomes:
     * - 207 with a valid bounded token property -> [SyncTokenFetchResult.Available].
     * - 404 (missing collection/root), 400/403/405/409/415/422/501 (property
     *   or Depth-0 rejected), malformed/HTML/oversize/ambiguous 207, missing
     *   or invalid token property -> [SyncTokenFetchResult.Unavailable]
     *   (caller performs the normal full listing without persisting state).
     *   In particular, unlike `REPORT sync-collection` (where 403 without
     *   `DAV:valid-sync-token` is a hard [HttpStatusException]), a 403 on
     *   this token Depth-0 PROPFIND is classified as
     *   [SyncTokenUnavailableReason.PROPERTY_UNSUPPORTED] for parity with
     *   servers/proxies that reject the extra token property request; the
     *   subsequent authoritative full PROPFIND still authenticates and
     *   surfaces a real 403 auth error as a normal hard failure.
     * - 401, 429, other 5xx, redirects (never followed), body read I/O
     *   errors and network failures throw [HttpStatusException] or
     *   `IOException`; hard cancellation (call cancel, thread interrupt or
     *   the client hard-cancel predicate) during the request/retry/cooldown
     *   or the 207 body read throws [CancellationException] (never masked or
     *   downgraded to an unavailable result/IO error).
     */
    override fun fetchSyncToken(
        remoteRelativePath: String,
        limits: SyncCollectionLimits,
    ): SyncTokenFetchResult {
        if (isReportCancelled(null)) throw CancellationException("Canceled")
        val effectiveLimits = limits.clamped()
        val normalizedPath = normalizeSyncCollectionPath(remoteRelativePath, effectiveLimits)
        val requestPath = decodedServerPath(normalizedPath)
        if (requestPath.length > effectiveLimits.maxHrefChars) {
            throw IllegalArgumentException("PROPFIND sync-token: invalid collection path")
        }
        val url = WebDavPaths.joinUrl(normalizedBase, normalizedPath).trimEnd('/') + "/"
        val wirePathLength = url.toHttpUrlOrNull()?.encodedPath?.length ?: url.length
        if (wirePathLength > effectiveLimits.maxHrefChars) {
            throw IllegalArgumentException("PROPFIND sync-token: invalid collection path")
        }
        val origin = syncCollectionExpectedOrigin() ?: return SyncTokenFetchResult.Unavailable(
            SyncTokenUnavailableReason.UNSUPPORTED,
        )
        val req = request(
            url,
            "PROPFIND",
            SyncCollection.SYNC_TOKEN_PROPFIND_BODY.toRequestBody(
                SyncCollection.CONTENT_TYPE.toMediaType(),
            ),
        ).newBuilder()
            .header("Depth", "0")
            .tag(SyncTokenProbeTag::class.java, SyncTokenProbeTag)
            .build()
        val call = client.newCall(req)
        val resp = try {
            call.execute()
        } catch (e: IOException) {
            if (isReportCancelled(call)) throw CancellationException("Canceled")
            throw e
        }
        resp.use { response ->
            if (isReportCancelled(call)) throw CancellationException("Canceled")
            val code = response.code
            if (code == 207) {
                val body = response.body
                if (body != null && body.contentLength() > effectiveLimits.maxXmlBytes) {
                    return SyncTokenFetchResult.Unavailable(SyncTokenUnavailableReason.MALFORMED, 207)
                }
                val text = readReportBodyBounded(response, effectiveLimits.maxXmlBytes, call)
                    ?: return SyncTokenFetchResult.Unavailable(SyncTokenUnavailableReason.MALFORMED, 207)
                if (isReportCancelled(call)) throw CancellationException("Canceled")
                val parsed = SyncCollection.parseSyncTokenPropfind(
                    text, requestPath, origin, effectiveLimits,
                )
                val token = parsed.token
                if (parsed.ok && token != null) {
                    return SyncTokenFetchResult.Available(token)
                }
                val reason = when (parsed.error?.code) {
                    SyncCollectionErrorCode.MISSING_SYNC_TOKEN_PROPERTY,
                    SyncCollectionErrorCode.INVALID_SYNC_TOKEN,
                    SyncCollectionErrorCode.DUPLICATE_SYNC_TOKEN,
                    -> SyncTokenUnavailableReason.INVALID_TOKEN
                    else -> SyncTokenUnavailableReason.MALFORMED
                }
                return SyncTokenFetchResult.Unavailable(reason, 207)
            }
            if (code in setOf(400, 403, 404, 405, 409, 415, 422, 501)) {
                readReportErrorBody(response, MAX_REPORT_ERROR_DRAIN_BYTES, call)
                if (isReportCancelled(call)) throw CancellationException("Canceled")
                val reason = if (code == 404) {
                    SyncTokenUnavailableReason.NOT_FOUND
                } else {
                    SyncTokenUnavailableReason.PROPERTY_UNSUPPORTED
                }
                return SyncTokenFetchResult.Unavailable(reason, code)
            }
            throw reportHttpFailure(code, retryAfter(response), "PROPFIND sync-token")
        }
    }

    /**
     * Reads a bounded REPORT/PROPFIND XML body with cancellation checks,
     * strict UTF-8 validation and the exact streaming byte cap. Returns null
     * for oversize/invalid-encoding (fail closed) and propagates
     * cancellation; I/O errors propagate.
     */
    private fun readReportBodyBounded(
        resp: Response,
        maxBytes: Int,
        call: okhttp3.Call,
    ): String? {
        val body = resp.body ?: return ""
        if (body.contentLength() > maxBytes) return null
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        try {
            ReportCancellationInputStream(body.byteStream()) {
                isReportCancelled(call)
            }.use { input ->
                while (true) {
                    if (isReportCancelled(call)) throw CancellationException("Canceled")
                    val remaining = maxBytes - out.size()
                    val want = minOf(buffer.size, remaining + 1)
                    if (want <= 0) return null
                    val read = input.read(buffer, 0, want)
                    if (read < 0) break
                    if (read == 0) return null
                    if (read > remaining) return null
                    out.write(buffer, 0, read)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            // A blocking body read aborted by call cancel, thread interrupt or
            // the hard-cancel predicate surfaces as IOException; translate it
            // to CancellationException exactly like the REPORT 207 path so the
            // engine cancels the run instead of recording a sync error.
            if (isReportCancelled(call)) throw CancellationException("Canceled")
            throw e
        }
        return decodeReportUtf8Strict(out.toByteArray())
    }

    /**
     * Validates an explicit REPORT origin override before any network request
     * (and before building/sending the request body). Reuses
     * [SyncCollection.parse]'s strict expected-origin validation (http/https
     * scheme, host, effective port, no userinfo/query/fragment/path) with a
     * known-valid dummy path so only origin validity can fail. Invalid values
     * throw a static [IllegalArgumentException] that never echoes the value.
     */
    private fun validateReportOrigin(
        origin: String,
        limits: SyncCollectionLimits,
        initialSync: Boolean,
    ) {
        val probe = SyncCollection.parse("", "/", origin, limits, initialSync)
        if (probe.error?.code == SyncCollectionErrorCode.INVALID_EXPECTED_ORIGIN) {
            throw IllegalArgumentException("REPORT sync-collection: invalid expected origin")
        }
    }

    private fun normalizeSyncCollectionPath(
        remoteRelativePath: String,
        limits: SyncCollectionLimits,
    ): String {
        if (remoteRelativePath.length > limits.maxHrefChars) {
            throw IllegalArgumentException("REPORT sync-collection: invalid collection path")
        }
        if (remoteRelativePath.any { it == '\u0000' || it == '\\' || it.isISOControl() }) {
            throw IllegalArgumentException("REPORT sync-collection: invalid collection path")
        }
        if (remoteRelativePath.split('/').any { it == "." || it == ".." }) {
            throw IllegalArgumentException("REPORT sync-collection: invalid collection path")
        }
        val normalized = WebDavPaths.normalizeRelativePath(remoteRelativePath)
        if (normalized.length > limits.maxHrefChars) {
            throw IllegalArgumentException("REPORT sync-collection: invalid collection path")
        }
        return normalized
    }

    /** Base URL origin (scheme/host/effective port) used to validate absolute REPORT hrefs. */
    private fun syncCollectionExpectedOrigin(): String? {
        val base = parsedBase ?: return null
        val scheme = base.scheme
        if (scheme != "http" && scheme != "https") return null
        if (base.username.isNotEmpty() || base.password.isNotEmpty()) return null
        return base.newBuilder()
            .encodedPath("/")
            .query(null)
            .fragment(null)
            .build()
            .toString()
            .trimEnd('/')
    }

    private fun isReportCancelled(call: okhttp3.Call?): Boolean =
        call?.isCanceled() == true || Thread.currentThread().isInterrupted || bandwidthCancelled()

    /**
     * Wraps a REPORT 207 response body stream so each read observes hard
     * cancellation (call cancel, thread interrupt or the client predicate) and
     * translates a cancelled network IOException into [CancellationException].
     * [SyncCollection.parse] only maps IOException to INPUT_READ_ERROR, so
     * cancellation is thrown as CancellationException to propagate unchanged.
     */
    /** Request tag marking the DAV-02 S5 Depth-0 sync-token PROPFIND for the sync-collection cancel hook. */
    private object SyncTokenProbeTag

    private class ReportCancellationInputStream(
        private val delegate: InputStream,
        private val cancelled: () -> Boolean,
    ) : InputStream() {
        private fun checkCancelled() {
            if (cancelled()) throw CancellationException("Canceled")
        }

        override fun read(): Int {
            checkCancelled()
            return try {
                delegate.read()
            } catch (e: IOException) {
                if (cancelled()) throw CancellationException("Canceled")
                throw e
            }
        }

        override fun read(b: ByteArray): Int = read(b, 0, b.size)

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            checkCancelled()
            return try {
                delegate.read(b, off, len)
            } catch (e: IOException) {
                if (cancelled()) throw CancellationException("Canceled")
                throw e
            }
        }

        override fun close() = delegate.close()
    }

    /**
     * Reads a bounded error body for 403/507 classification (or bounded drain
     * for unsupported-protocol statuses), at most [maxBytes] bytes including a
     * declared Content-Length precheck. Decodes strict UTF-8 (invalid bytes
     * fail closed as null). Returns null on oversize/read failure/invalid
     * encoding so a generic error is never misclassified as a DAV precondition;
     * cancellation propagates as [CancellationException].
     */
    private fun readReportErrorBody(
        resp: Response,
        maxBytes: Int,
        call: okhttp3.Call,
    ): String? {
        val body = resp.body ?: return null
        if (body.contentLength() > maxBytes) return null
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        try {
            body.byteStream().use { input ->
                while (true) {
                    if (isReportCancelled(call)) throw CancellationException("Canceled")
                    val remaining = maxBytes - out.size()
                    val want = minOf(buffer.size, remaining + 1)
                    if (want <= 0) return null
                    val read = input.read(buffer, 0, want)
                    if (read < 0) break
                    if (read == 0) return null
                    if (read > remaining) return null
                    out.write(buffer, 0, read)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            if (isReportCancelled(call)) throw CancellationException("Canceled")
            return null
        }
        return decodeReportUtf8Strict(out.toByteArray())
    }

    /** Strict UTF-8 decode; returns null on malformed/unmappable bytes. */
    private fun decodeReportUtf8Strict(bytes: ByteArray): String? {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    /** Static, bounded REPORT/PROPFIND error mapping; never includes token/body/href/path. */
    private fun reportHttpFailure(
        code: Int,
        retryAfter: String?,
        what: String = "REPORT sync-collection",
    ): HttpStatusException {
        if (code in REDIRECT_CODES) {
            return HttpStatusException(
                code = code,
                message = "$what: server redirects (HTTP $code) — redirects are not followed; " +
                    "use the final Base URL.",
                retryAfterSeconds = RetryAfter.parseSeconds(retryAfter),
            )
        }
        val method = what.substringBefore(' ')
        val path = what.substringAfter(' ', "sync-collection")
        return httpFailure(method, path, code, retryAfter)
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
                client.newCall(req).execute().use { resp ->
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
        client.newCall(req).execute().use { return it.code }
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
        // Preserve segment whitespace (leading/trailing spaces in folder
        // names are valid); callers already trim user-entered rule roots.
        val normalized = WebDavPaths.normalizeRelativePath(remoteRelativePath)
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

    /**
     * WebDAV PROPFIND Depth 0 metadata probe for a single file. Returns null
     * for non-207 responses (including redirects, which are never followed),
     * malformed/missing entries, collections, and mapped I/O/protocol
     * failures; Errors and cancellation are not swallowed.
     */
    override fun stat(remoteRelativePath: String): RemoteStat? {
        val url = WebDavPaths.joinUrl(normalizedBase, remoteRelativePath)
        val req = request(url, "PROPFIND", PROPFIND_BODY)
            .newBuilder().header("Depth", "0").build()
        return try {
            client.newCall(req).execute().use { resp ->
                if (resp.code != 207) return@use null
                val text = readBodyCapped(resp, "PROPFIND stat $remoteRelativePath")
                if (!PropfindParser.isMultistatus(text)) return@use null
                val self = decodedServerPath(remoteRelativePath).trimEnd('/')
                val entry = PropfindParser.parse(text)
                    .firstOrNull { it.decodedPath.trimEnd('/') == self }
                    ?: return@use null
                if (entry.isCollection) return@use null
                RemoteStat(
                    size = entry.size.takeIf { it >= 0L },
                    lastModifiedEpochMs = entry.lastModifiedEpochMs,
                    etag = entry.etag,
                )
            }
        } catch (e: IOException) {
            null
        }
    }

    override fun put(remoteRelativePath: String, body: RequestBody) {
        putWithChecksum(remoteRelativePath, body)
    }

    override fun putWithChecksum(remoteRelativePath: String, body: RequestBody): ServerChecksum? =
        putCreateWithChecksum(remoteRelativePath, body, null)

    override fun putWithProgressAndChecksum(
        remoteRelativePath: String,
        body: RequestBody,
        onProgress: (Long) -> Unit,
    ): ServerChecksum? = putCreateWithChecksum(remoteRelativePath, body, onProgress)

    private fun putCreateWithChecksum(
        remoteRelativePath: String,
        body: RequestBody,
        onProgress: ((Long) -> Unit)?,
    ): ServerChecksum? {
        val url = WebDavPaths.joinUrl(normalizedBase, remoteRelativePath)
        // Create-only guard where the server honours it: if another device
        // created this name after our listing, fail instead of overwriting.
        val effectiveBody = if (onProgress != null) body.withProgressCallback(onProgress) else body
        val req = request(url, "PUT", effectiveBody)
            .newBuilder().header("If-None-Match", "*").build()
        executePut(req).use { resp ->
            if (resp.code == 207) {
                requireMultiStatusSuccess(resp, "PUT", remoteRelativePath)
                return responseChecksum(resp)
            }
            if (!resp.isSuccessful) {
                throw httpFailure("PUT", remoteRelativePath, resp.code, retryAfter(resp))
            }
            return responseChecksum(resp)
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
        client.newCall(req).execute().use { resp ->
            val code = resp.code
            return when {
                resp.isSuccessful -> {
                    val encoding = resp.header("Content-Encoding")
                    if (encoding != null && !encoding.equals("identity", ignoreCase = true)) {
                        HeadResult.Encoded
                    } else {
                        val length = resp.header("Content-Length")?.toLongOrNull()
                        if (length != null && length >= 0) {
                            HeadResult.Size(length, responseChecksum(resp))
                        } else {
                            HeadResult.Unsupported(code) // exists but length unknown
                        }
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
        client.newCall(req).execute().use { resp ->
            if (resp.code == 207) {
                requireMultiStatusSuccess(resp, "DELETE", remoteRelativePath)
                return@use
            }
            if (!resp.isSuccessful && resp.code != 404) {
                throw httpFailure("DELETE", remoteRelativePath, resp.code, retryAfter(resp))
            }
        }
    }

    override fun openGet(remoteRelativePath: String): ResponseBody =
        openGetWithChecksum(remoteRelativePath).body

    /** GET exposing parsed `Digest` response metadata (DAV-09). */
    fun openGetWithChecksum(remoteRelativePath: String): GetResponse {
        val url = WebDavPaths.joinUrl(normalizedBase, remoteRelativePath)
        val req = request(url, "GET", null)
        val resp = client.newCall(req).execute()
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
        val checksum = responseChecksum(resp)
        val body = resp.body ?: run {
            resp.close()
            throw IOException("GET $remoteRelativePath: empty response body")
        }
        return GetResponse(throttleDownloadBody(body), checksum)
    }

    /**
     * Decoded absolute server path for [remoteRelativePath], e.g.
     * base https://host/dav/files/me + "photos/a b" -> "/dav/files/me/photos/a b".
     * Uses OkHttp's canonical encoded base path (falls back gracefully for
     * unusual URLs) so raw spaces / percent-encoding / unicode usernames in
     * the Base URL are handled. Used to recognise (and skip) the collection
     * itself in PROPFIND replies.
     */
    override fun openGetChecked(remoteRelativePath: String, ifMatchEtag: String?): ResponseBody =
        openGetCheckedWithChecksum(remoteRelativePath, ifMatchEtag).body

    /** Checked GET exposing parsed `Digest` response metadata (DAV-09). */
    fun openGetCheckedWithChecksum(
        remoteRelativePath: String,
        ifMatchEtag: String?,
    ): GetResponse {
        val sentIfMatch = requireValidIfMatchHeader(ifMatchEtag, "GET $remoteRelativePath")
        val url = WebDavPaths.joinUrl(normalizedBase, remoteRelativePath)
        val builder = request(url, "GET", null).newBuilder()
        if (sentIfMatch != null) builder.header("If-Match", sentIfMatch)
        val resp = client.newCall(builder.build()).execute()
        if (resp.code == 412) {
            resp.close()
            throw IOException("GET $remoteRelativePath: remote file changed since listing (412)")
        }
        if (!resp.isSuccessful) {
            val failure = httpFailure("GET", remoteRelativePath, resp.code, retryAfter(resp))
            resp.close()
            throw failure
        }
        val encoding = resp.header("Content-Encoding")
        if (encoding != null && !encoding.equals("identity", ignoreCase = true)) {
            resp.close()
            throw IOException("GET $remoteRelativePath: server forced Content-Encoding: $encoding — cannot save raw file")
        }
        val checksum = responseChecksum(resp)
        val body = resp.body ?: run {
            resp.close()
            throw IOException("GET $remoteRelativePath: empty response body")
        }
        return GetResponse(throttleDownloadBody(body), checksum)
    }

    override fun deleteRemote(remoteRelativePath: String): Boolean =
        runCatching { delete(remoteRelativePath); true }.getOrDefault(false)

    /**
     * GET with optional Range/If-Range/If-Match. Offset 0 is a plain GET (no
     * Range, no If-Range). 412 and 416 are returned as sealed results; other
     * failures throw mapped errors with the HTTP status preserved.
     *
     * When [expectedEtag] is non-blank, a 200/206 response must carry an ETag
     * compatible with the listed version or the body is closed and
     * [InvalidResponseException] is thrown. A strong expected tag uses strong
     * comparison; a weak `W/"..."` expected tag uses RFC 9110 §8.8.3.2 weak
     * comparison (https://www.rfc-editor.org/rfc/rfc9110#section-8.8.3.2):
     * optional `W/` prefixes are stripped from both tags and the quoted opaque
     * tags must be equal. Malformed non-blank expected tags are rejected with
     * "invalid expected ETag".
     */
    override fun openGetRange(
        remoteRelativePath: String,
        offset: Long,
        ifMatchEtag: String?,
        ifRangeEtag: String?,
        expectedEtag: String?,
    ): RangeGetResult {
        require(offset >= 0L) { "offset must be >= 0" }
        val sentIfMatch = requireValidIfMatchHeader(ifMatchEtag, "GET $remoteRelativePath")
        // Only send a valid quoted strong entity-tag as If-Range; weak or
        // malformed values are ignored defensively (never used as validator).
        val sentIfRange = if (offset > 0L) {
            ifRangeEtag?.trim()?.takeIf { isStrongEntityTag(it) }
        } else {
            null
        }
        val url = WebDavPaths.joinUrl(normalizedBase, remoteRelativePath)
        val builder = request(url, "GET", null).newBuilder()
        if (offset > 0L) {
            builder.header("Range", "bytes=$offset-")
            if (sentIfRange != null) builder.header("If-Range", sentIfRange)
        }
        if (sentIfMatch != null) builder.header("If-Match", sentIfMatch)
        val resp = client.newCall(builder.build()).execute()
        val code = resp.code
        if (code == 412) {
            resp.close()
            return RangeGetResult.PreconditionFailed(
                "GET $remoteRelativePath: remote file changed since listing (412)",
            )
        }
        if (code == 416) {
            val total = parseUnsatisfiedRangeTotal(resp.header("Content-Range"))
            resp.close()
            return RangeGetResult.Unsatisfiable(
                total = total,
                message = "GET $remoteRelativePath: requested range is not satisfiable (416)",
            )
        }
        if (!resp.isSuccessful) {
            val failure = httpFailure("GET", remoteRelativePath, code, retryAfter(resp))
            resp.close()
            throw failure
        }
        if (code != 200 && code != 206) {
            resp.close()
            throw InvalidResponseException("GET $remoteRelativePath: unexpected HTTP $code response")
        }
        val encoding = resp.header("Content-Encoding")
        if (encoding != null && !encoding.equals("identity", ignoreCase = true)) {
            resp.close()
            throw InvalidResponseException(
                "GET $remoteRelativePath: server forced Content-Encoding: $encoding — cannot save raw file",
            )
        }
        if (code == 200) {
            val responseEtag = resp.header("ETag")
            // Listed-version response validation (weak comparison supported).
            expectedEtagMismatchMessage(remoteRelativePath, 200, expectedEtag, responseEtag)?.let { msg ->
                resp.close()
                throw InvalidResponseException(msg)
            }
            // A conditional GET must prove the server honoured If-Match.
            if (sentIfMatch != null &&
                (responseEtag == null || !strongEtagEquals(sentIfMatch, responseEtag))
            ) {
                resp.close()
                throw InvalidResponseException(
                    "GET $remoteRelativePath: 200 response cannot be verified against the sent If-Match ETag",
                )
            }
            val checksum = responseChecksum(resp)
            val body = resp.body ?: run {
                resp.close()
                throw InvalidResponseException("GET $remoteRelativePath: empty response body")
            }
            return RangeGetResult.Full(throttleDownloadBody(body), checksum)
        }
        val parsed = parseContentRange(resp.header("Content-Range"))
        if (parsed == null) {
            resp.close()
            throw InvalidResponseException(
                "GET $remoteRelativePath: invalid or missing Content-Range header on 206 response",
            )
        }
        val (start, end, total) = parsed
        if (start != offset || end < start || (total != null && total <= end)) {
            resp.close()
            throw InvalidResponseException(
                "GET $remoteRelativePath: invalid Content-Range bytes $start-$end/${total ?: "*"} " +
                    "for requested offset $offset",
            )
        }
        // A 206 must carry a response ETag that strongly matches every
        // validator we sent; missing or differing ETag cannot be trusted.
        val responseEtag = resp.header("ETag")
        expectedEtagMismatchMessage(remoteRelativePath, 206, expectedEtag, responseEtag)?.let { msg ->
            resp.close()
            throw InvalidResponseException(msg)
        }
        val sentValidators = ArrayList<String>(2)
        if (sentIfRange != null) sentValidators += sentIfRange
        if (sentIfMatch != null) sentValidators += sentIfMatch
        if (sentValidators.isNotEmpty() &&
            (responseEtag == null || sentValidators.any { !strongEtagEquals(it, responseEtag) })
        ) {
            resp.close()
            throw InvalidResponseException(
                "GET $remoteRelativePath: 206 response cannot be verified against the sent ETag",
            )
        }
        val checksum = responseChecksum(resp)
        val body = resp.body ?: run {
            resp.close()
            throw InvalidResponseException("GET $remoteRelativePath: empty response body")
        }
        return RangeGetResult.Partial(
            body = throttleDownloadBody(body),
            start = start,
            endInclusive = end,
            total = total,
            checksum = checksum,
        )
    }

    override fun putReplace(remoteRelativePath: String, body: RequestBody, ifMatchEtag: String?): Boolean =
        putReplaceWithChecksum(remoteRelativePath, body, ifMatchEtag).success

    override fun putReplaceWithChecksum(
        remoteRelativePath: String,
        body: RequestBody,
        ifMatchEtag: String?,
    ): PutResult = putReplaceConditionalWithChecksum(remoteRelativePath, body, ifMatchEtag, null, null)

    override fun putReplaceWithProgressAndChecksum(
        remoteRelativePath: String,
        body: RequestBody,
        ifMatchEtag: String?,
        onProgress: (Long) -> Unit,
    ): PutResult = putReplaceConditionalWithChecksum(
        remoteRelativePath,
        body.withProgressCallback(onProgress),
        ifMatchEtag,
        null,
        null,
    )

    /**
     * Conditional replace PUT with optional `If` header and
     * `If-Unmodified-Since` fallback. `If-Match` takes precedence over
     * `If-Unmodified-Since` (validated but omitted when If-Match is sent, per
     * RFC 9110 §13.1.4); the WebDAV `If` header is independent. All supplied
     * values are strictly validated before any network request. DAV-07 lock
     * hooks can pass `IfHeader.build(resourceTag, listOf(Condition.lockToken(...)))`.
     */
    override fun putReplaceConditional(
        remoteRelativePath: String,
        body: RequestBody,
        ifMatchEtag: String?,
        ifUnmodifiedSinceMs: Long?,
        ifHeader: String?,
    ): Boolean = putReplaceConditionalWithChecksum(
        remoteRelativePath, body, ifMatchEtag, ifUnmodifiedSinceMs, ifHeader,
    ).success

    override fun putReplaceConditionalWithChecksum(
        remoteRelativePath: String,
        body: RequestBody,
        ifMatchEtag: String?,
        ifUnmodifiedSinceMs: Long?,
        ifHeader: String?,
    ): PutResult {
        val what = "PUT $remoteRelativePath"
        val url = WebDavPaths.joinUrl(normalizedBase, remoteRelativePath)
        val builder = applyConditionalHeaders(
            request(url, "PUT", body).newBuilder(),
            what,
            ifMatchEtag,
            ifUnmodifiedSinceMs,
            ifHeader,
        )
        executePut(builder.build()).use { resp ->
            if (resp.code == 412) return PutResult(false)
            if (resp.code == 207) {
                requireMultiStatusSuccess(resp, "PUT", remoteRelativePath)
                return PutResult(true, responseChecksum(resp))
            }
            if (!resp.isSuccessful) throw httpFailure("PUT", remoteRelativePath, resp.code, retryAfter(resp))
            return PutResult(true, responseChecksum(resp))
        }
    }

    override fun deleteRemoteConditional(remoteRelativePath: String, ifMatchEtag: String?): Boolean =
        deleteRemoteConditional(remoteRelativePath, ifMatchEtag, null, null)

    /**
     * Conditional DELETE with optional `If` header and
     * `If-Unmodified-Since` fallback (If-Match precedence; all inputs are
     * validated before any request). Returns false on 412.
     */
    override fun deleteRemoteConditional(
        remoteRelativePath: String,
        ifMatchEtag: String?,
        ifUnmodifiedSinceMs: Long?,
        ifHeader: String?,
    ): Boolean {
        val what = "DELETE $remoteRelativePath"
        val url = WebDavPaths.joinUrl(normalizedBase, remoteRelativePath)
        val builder = applyConditionalHeaders(
            request(url, "DELETE", null).newBuilder(),
            what,
            ifMatchEtag,
            ifUnmodifiedSinceMs,
            ifHeader,
        )
        client.newCall(builder.build()).execute().use { resp ->
            if (resp.code == 412) return false
            if (resp.code == 207) {
                requireMultiStatusSuccess(resp, "DELETE", remoteRelativePath)
                return true
            }
            if (!resp.isSuccessful && resp.code != 404) {
                throw httpFailure("DELETE", remoteRelativePath, resp.code, retryAfter(resp))
            }
            return true
        }
    }

    /**
     * WebDAV MOVE with an absolute, URL-encoded Destination and Overwrite: F
     * (never replace an existing trash entry). RFC 4918 §9.9 MOVE is
     * idempotent but not safe; deliberately not retried because an ambiguous
     * response loss could repeat a side-effecting move. 201/204 succeed; 412
     * (source changed) and 409 (target exists / parent missing) -> false; 207
     * is parsed per-resource (all 2xx -> true, any failure -> IOException with
     * statuses); all other statuses throw mapped errors.
     */
    override fun moveRemote(fromRelative: String, toRelative: String, ifMatchEtag: String?): Boolean =
        moveRemoteConditional(fromRelative, toRelative, ifMatchEtag, null, null)

    /**
     * Conditional MOVE (same Destination/Overwrite: F semantics as
     * [moveRemote]) with optional `If` header and `If-Unmodified-Since`
     * fallback. If-Match takes precedence over If-Unmodified-Since; all
     * supplied conditions are validated before any request. Not retried.
     */
    override fun moveRemoteConditional(
        fromRelative: String,
        toRelative: String,
        ifMatchEtag: String?,
        ifUnmodifiedSinceMs: Long?,
        ifHeader: String?,
    ): Boolean {
        val what = "MOVE $fromRelative"
        val fromUrl = WebDavPaths.joinUrl(normalizedBase, fromRelative)
        val destination = WebDavPaths.joinUrl(normalizedBase, toRelative)
        val builder = applyConditionalHeaders(
            request(fromUrl, "MOVE", null).newBuilder()
                .header("Destination", destination)
                .header("Overwrite", "F"),
            what,
            ifMatchEtag,
            ifUnmodifiedSinceMs,
            ifHeader,
        )
        client.newCall(builder.build()).execute().use { resp ->
            return when (resp.code) {
                201, 204 -> true
                412, 409 -> false
                207 -> {
                    requireMultiStatusSuccess(resp, "MOVE", fromRelative)
                    true
                }
                else -> throw httpFailure("MOVE", fromRelative, resp.code, retryAfter(resp))
            }
        }
    }

    /**
     * WebDAV COPY with an absolute, URL-encoded Destination. [overwrite]
     * defaults to false (`Overwrite: F`) for data safety so an existing
     * destination is never silently replaced; pass true for `Overwrite: T`.
     * Optional `If`/`If-Match`/`If-Unmodified-Since` conditions are validated
     * before any request (If-Match takes precedence over If-Unmodified-Since).
     * 201/204 succeed; 412 (precondition/destination exists with Overwrite F)
     * and 409 (missing parent/conflict) return false; 207 is parsed strictly
     * per-resource (all 2xx -> true, any failure -> IOException with capped
     * detail); 423/424/507/all other statuses throw mapped errors. Like MOVE,
     * COPY is deliberately not retried. DAV-07 lock hooks can pass
     * `IfHeader.build(...)` as [ifHeader].
     */
    override fun copyRemote(
        fromRelative: String,
        toRelative: String,
        overwrite: Boolean,
        ifMatchEtag: String?,
        ifUnmodifiedSinceMs: Long?,
        ifHeader: String?,
    ): Boolean {
        val what = "COPY $fromRelative"
        val fromUrl = WebDavPaths.joinUrl(normalizedBase, fromRelative)
        val destination = WebDavPaths.joinUrl(normalizedBase, toRelative)
        val builder = applyConditionalHeaders(
            request(fromUrl, "COPY", null).newBuilder()
                .header("Destination", destination)
                .header("Overwrite", if (overwrite) "T" else "F"),
            what,
            ifMatchEtag,
            ifUnmodifiedSinceMs,
            ifHeader,
        )
        client.newCall(builder.build()).execute().use { resp ->
            return when (resp.code) {
                201, 204 -> true
                412, 409 -> false
                207 -> {
                    requireMultiStatusSuccess(resp, "COPY", fromRelative)
                    true
                }
                else -> throw httpFailure("COPY", fromRelative, resp.code, retryAfter(resp))
            }
        }
    }

    /** Alias matching the WebDAV method name; see [copyRemote]. */
    fun copy(
        fromRelative: String,
        toRelative: String,
        overwrite: Boolean = false,
        ifMatchEtag: String? = null,
        ifUnmodifiedSinceMs: Long? = null,
        ifHeader: String? = null,
    ): Boolean = copyRemote(
        fromRelative, toRelative, overwrite, ifMatchEtag, ifUnmodifiedSinceMs, ifHeader,
    )

    /**
     * DAV-01 capability probe: OPTIONS on the base collection plus a root
     * PROPFIND Depth 0 (Depth 1 fallback if the server rejects Depth 0).
     * Never throws for HTTP/network/malformed-response failures — they are
     * reported in [ServerCapabilities.errors]; only cancellation propagates.
     */
    override fun probeCapabilities(): ServerCapabilities {
        val notes = mutableListOf<String>()
        val errors = mutableListOf<String>()
        var davClasses = emptySet<Int>()
        var allowedMethods = emptySet<String>()
        var serverHeader: String? = null
        var msAuthorVia: String? = null

        fun mergeHeaders(resp: Response) {
            val h = parseCapabilityHeaders(resp)
            davClasses = davClasses + h.davClasses
            allowedMethods = allowedMethods + h.allowedMethods
            if (serverHeader == null) serverHeader = h.server
            if (msAuthorVia == null) msAuthorVia = h.msAuthorVia
        }

        fun mergeAllowedMethods(resp: Response) {
            allowedMethods = allowedMethods + parseCapabilityHeaders(resp).allowedMethods
        }

        val rootUrl = normalizedBase + "/"
        val selfPath = decodedServerPath("").trimEnd('/')
        var optionsOk = false

        if (Thread.currentThread().isInterrupted) throw CancellationException("Canceled")

        fun executeProbe(req: Request): Response {
            if (Thread.currentThread().isInterrupted) throw CancellationException("Canceled")
            val call = client.newCall(req)
            try {
                return call.execute()
            } catch (e: IOException) {
                if (call.isCanceled() || Thread.currentThread().isInterrupted) {
                    throw CancellationException("Canceled")
                }
                throw e
            }
        }

        // 1) OPTIONS: DAV classes, Allow methods and server identity headers.
        try {
            val req = request(rootUrl, "OPTIONS", null)
            executeProbe(req).use { resp ->
                val code = resp.code
                when {
                    code in 200..299 -> {
                        mergeHeaders(resp)
                        optionsOk = true
                    }
                    code == 405 -> {
                        // A 405 still carries a trustworthy Allow header; other
                        // error/redirect headers must not pollute capabilities.
                        mergeAllowedMethods(resp)
                        errors += httpFailure("OPTIONS", "/", code, retryAfter(resp)).message.orEmpty()
                    }
                    code in REDIRECT_CODES -> {
                        errors += redirectDiagnosis("OPTIONS", code, resp.header("Location"))
                        notes += "Redirects are not followed; use the final Base URL."
                    }
                    else -> {
                        errors += httpFailure("OPTIONS", "/", code, retryAfter(resp)).message.orEmpty()
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            errors += "OPTIONS /: ${e.message ?: e::class.java.simpleName}"
        }

        // 2) Root PROPFIND (Depth 0, with Depth 1 fallback when rejected).
        // Compatibility: if the server rejects the capability PROPFIND body
        // that includes the new <lockdiscovery/> property with HTTP 400/405/501
        // (whole request rejected), retry that depth once with the legacy
        // DAV-01 body without <lockdiscovery/>. Never retry auth/rate/5xx/
        // network/cancellation failures.
        var legacyFallbackCode: Int? = null

        fun probeDepth(depth: String, body: RequestBody): CapProbe {
            return try {
                // Request construction is inside try: a malformed/relative URL
                // must become a probe error, never escape probeCapabilities.
                val req = request(rootUrl, "PROPFIND", body)
                    .newBuilder().header("Depth", depth).build()
                executeProbe(req).use { resp ->
                    val code = resp.code
                    when {
                        code == 207 -> {
                            // 207 is a successful WebDAV status (non-redirect);
                            // capability headers from it are trustworthy.
                            mergeHeaders(resp)
                            val text = readBodyCapped(resp, "PROPFIND capability probe")
                            if (!PropfindParser.isMultistatus(text)) {
                                CapProbe(false, code, "PROPFIND $depth /: HTTP 207 response is not a WebDAV multistatus", null)
                            } else {
                                val result = PropfindParser.parseRootCapabilityResult(text, selfPath)
                                when {
                                    result.props != null && result.props.isCollection ->
                                        CapProbe(true, code, result.diagnosis, result.props)
                                    result.props != null ->
                                        CapProbe(
                                            false, code,
                                            "PROPFIND $depth /: root entry is not a collection — check the Base URL points to a WebDAV folder",
                                            result.props,
                                            informational = true,
                                        )
                                    else -> CapProbe(
                                        false, code,
                                        "PROPFIND $depth /: ${result.diagnosis ?: "root properties unavailable"}",
                                        null,
                                        informational = true,
                                    )
                                }
                            }
                        }
                        code in REDIRECT_CODES ->
                            CapProbe(false, code, redirectDiagnosis("PROPFIND", code, resp.header("Location")), null)
                        code == 405 -> {
                            mergeAllowedMethods(resp)
                            CapProbe(false, code, httpFailure("PROPFIND", "/", code, retryAfter(resp)).message, null)
                        }
                        else ->
                            CapProbe(false, code, httpFailure("PROPFIND", "/", code, retryAfter(resp)).message, null)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CapProbe(false, null, "PROPFIND $depth /: ${e.message ?: e::class.java.simpleName}", null)
            }
        }

        fun probeDepthWithLegacyFallback(depth: String): CapProbe {
            val primary = probeDepth(depth, CAPABILITY_PROPFIND_BODY)
            if (primary.ok) return primary
            val code = primary.httpCode
            if (code != 400 && code != 405 && code != 501) return primary
            val legacy = probeDepth(depth, LEGACY_CAPABILITY_PROPFIND_BODY)
            if (legacy.ok) {
                legacyFallbackCode = code
            }
            return legacy
        }

        var depth0Supported = false
        var depth1Supported = false
        var propfindRootOk = false
        var props: RootCapabilityProps? = null

        val depth0 = probeDepthWithLegacyFallback("0")
        if (depth0.ok) {
            depth0Supported = true
            // Successful Depth 0 on a root collection implies a standard
            // PROPFIND-capable server; avoid a third request for Depth 1.
            depth1Supported = true
            propfindRootOk = true
            props = depth0.props
            depth0.diagnosis?.let { notes += it }
        } else if (depth0.httpCode == 400 || depth0.httpCode == 405 || depth0.httpCode == 501) {
            notes += "Depth 0 PROPFIND unsupported (${depth0.diagnosis ?: "HTTP ${depth0.httpCode}"}); probing Depth 1 fallback."
            val depth1 = probeDepthWithLegacyFallback("1")
            if (depth1.ok) {
                depth1Supported = true
                propfindRootOk = true
                props = depth1.props
                notes += "Depth 0 PROPFIND unsupported; Depth 1 works."
                depth1.diagnosis?.let { notes += it }
            } else {
                val d0 = depth0.diagnosis ?: "PROPFIND Depth 0 / failed"
                if (depth0.informational) notes += d0 else errors += d0
                val d1 = depth1.diagnosis ?: "PROPFIND Depth 1 / failed"
                if (depth1.informational) notes += d1 else errors += d1
            }
        } else {
            val diagnosis = depth0.diagnosis ?: "PROPFIND Depth 0 / failed"
            if (depth0.informational) notes += diagnosis else errors += diagnosis
        }

        if (optionsOk && davClasses.isEmpty()) {
            notes += "Server did not advertise DAV compliance classes."
        }
        if (optionsOk && allowedMethods.isEmpty()) {
            notes += "Server did not advertise an Allow header."
        }

        val etag = props?.etag
        val etagStrength = when {
            etag == null -> null
            isStrongEntityTag(etag) -> EtagStrength.STRONG
            isWeakEntityTag(etag) -> EtagStrength.WEAK
            else -> null
        }
        val etagSupported = if (props == null) null else etagStrength != null
        val supportedReports = props?.supportedReports ?: emptySet()
        val supportedLockScopes = props?.supportedLockScopes ?: emptySet()
        val usedLegacyFallback = legacyFallbackCode != null
        val exclusiveWriteLockSupported = if (usedLegacyFallback) {
            null
        } else {
            props?.exclusiveWriteLockSupported
        }
        val sharedWriteLockSupported = if (usedLegacyFallback) {
            null
        } else {
            props?.sharedWriteLockSupported
        }
        val lockDiscoverySupported = if (usedLegacyFallback) {
            null
        } else {
            props?.lockDiscoverySupported
        }
        if (props != null) {
            if (usedLegacyFallback) {
                // Keep the compatibility note static/sanitized (numeric status
                // only) and mark strict DAV-07 L2 lock facts unknown.
                notes += "Server rejected capability PROPFIND with lockdiscovery property " +
                    "(HTTP ${legacyFallbackCode ?: "error"}); retried with legacy PROPFIND body; " +
                    "strict lock capability fields are unknown (advisory; not used by sync engine)."
                if (supportedLockScopes.isNotEmpty()) {
                    notes += "supportedlock advertises write lock scope(s): " +
                        supportedLockScopes.sorted().joinToString(", ") +
                        " (legacy probe; advisory; not used by sync engine)."
                } else if (props.hasSupportedLockProp) {
                    notes += "supportedlock property did not contain a recognized write lock entry " +
                        "(legacy probe; advisory; not used by sync engine)."
                }
            } else {
                val strictLockScopes = buildList {
                    if (props.exclusiveWriteLockSupported == true) add("exclusive")
                    if (props.sharedWriteLockSupported == true) add("shared")
                }
                when {
                    strictLockScopes.isNotEmpty() -> notes +=
                        "supportedlock advertises write lock scope(s): " +
                            strictLockScopes.sorted().joinToString(", ") +
                            " (advisory; not used by sync engine)."
                    props.supportedLockMalformed -> notes +=
                        "supportedlock property is malformed and did not contain a recognized write lock entry " +
                            "(fail-safe: treated as unsupported; advisory; not used by sync engine)."
                    props.hasSupportedLockProp -> notes +=
                        "supportedlock property did not contain a recognized write lock entry " +
                            "(advisory; not used by sync engine)."
                    else -> notes +=
                        "supportedlock property is unavailable (404/absent; advisory; not used by sync engine)."
                }
                when {
                    props.lockDiscoverySupported == true -> notes +=
                        "lockdiscovery property is supported (PROPFIND property returned; advisory; not used by sync engine)."
                    props.lockDiscoveryMalformed -> notes +=
                        "lockdiscovery property is malformed (fail-safe: lock discovery unavailable; " +
                            "advisory; not used by sync engine)."
                    else -> notes +=
                        "lockdiscovery property is unavailable (404/absent; fail-safe: discovery unsupported; " +
                            "advisory; not used by sync engine)."
                }
                if ((props.hasSupportedLockProp || strictLockScopes.isNotEmpty()) &&
                    props.lockDiscoverySupported != true
                ) {
                    notes += "Lock coordination is not proven because lockdiscovery support is unavailable " +
                        "(advisory; not used by sync engine; engine lock coordination remains research/deferred)."
                }
            }
            if ("sync-collection" in supportedReports) {
                notes += "sync-collection is advertised in supported-report-set; " +
                    "the probe does not issue a REPORT request."
            }
        }
        // No safe generic non-mutating discovery exists for partial PUT or
        // generic digest/checksum support; keep null (unknown) and explain.
        notes += "Partial PUT capability is unknown (not safely discoverable)."
        notes += "Digest/checksum capability is unknown (no standard WebDAV advertisement probed)."

        return ServerCapabilities(
            davClasses = davClasses,
            allowedMethods = allowedMethods,
            serverHeader = serverHeader,
            msAuthorVia = msAuthorVia,
            propfindRootOk = propfindRootOk,
            depth0Supported = depth0Supported,
            depth1Supported = depth1Supported,
            etagSupported = etagSupported,
            etagStrength = etagStrength,
            syncCollectionSupported = "sync-collection" in supportedReports,
            lockSupported = 2 in davClasses || "LOCK" in allowedMethods || supportedLockScopes.isNotEmpty(),
            unlockSupported = "UNLOCK" in allowedMethods,
            exclusiveWriteLockSupported = exclusiveWriteLockSupported,
            sharedWriteLockSupported = sharedWriteLockSupported,
            lockDiscoverySupported = lockDiscoverySupported,
            copySupported = "COPY" in allowedMethods,
            moveSupported = "MOVE" in allowedMethods,
            mkcolSupported = "MKCOL" in allowedMethods,
            deleteSupported = "DELETE" in allowedMethods,
            putSupported = "PUT" in allowedMethods,
            quotaSupported = props?.hasQuotaProps == true,
            quotaAvailableBytes = props?.quotaAvailableBytes,
            quotaUsedBytes = props?.quotaUsedBytes,
            checksumSupported = null,
            digestChecksumSupported = null,
            partialPutSupported = null,
            supportedReports = supportedReports,
            notes = notes,
            errors = errors,
        )
    }

    /**
     * Fresh non-mutating quota query (DAV-08): root collection PROPFIND
     * Depth 0 requesting only quota/resourcetype properties. Never throws for
     * HTTP/network/malformed failures (reported in [QuotaResult.error]); only
     * cancellation propagates. Unsupported/invalid values return
     * `supported=false` with nulls rather than guessing.
     */
    override fun fetchQuota(): QuotaResult {
        if (Thread.currentThread().isInterrupted) throw CancellationException("Canceled")
        var activeCall: okhttp3.Call? = null
        return try {
            val rootUrl = normalizedBase + "/"
            val selfPath = decodedServerPath("").trimEnd('/')
            val req = request(rootUrl, "PROPFIND", QUOTA_PROPFIND_BODY)
                .newBuilder().header("Depth", "0").build()
            val call = client.newCall(req)
            activeCall = call
            val resp = try {
                call.execute()
            } catch (e: IOException) {
                if (call.isCanceled() || Thread.currentThread().isInterrupted) {
                    throw CancellationException("Canceled")
                }
                throw e
            }
            resp.use { resp ->
                when {
                    resp.code == 207 -> {
                        val text = readBodyCapped(resp, "PROPFIND quota")
                        if (!PropfindParser.isMultistatus(text)) {
                            return QuotaResult(error = "PROPFIND quota /: HTTP 207 response is not a WebDAV multistatus")
                        }
                        val result = PropfindParser.parseRootCapabilityResult(text, selfPath)
                        val props = result.props
                        if (props == null) {
                            return QuotaResult(
                                error = result.diagnosis ?: "PROPFIND quota /: root properties unavailable",
                            )
                        }
                        val available = Quota.normalizeBytes(props.quotaAvailableBytes)
                        val used = Quota.normalizeBytes(props.quotaUsedBytes)
                        val supported = props.hasQuotaProps || available != null || used != null
                        if (!supported) {
                            QuotaResult(
                                supported = false,
                                error = "Server did not report quota-available-bytes or quota-used-bytes",
                            )
                        } else {
                            QuotaResult(
                                supported = true,
                                availableBytes = available,
                                usedBytes = used,
                            )
                        }
                    }
                    resp.code in REDIRECT_CODES -> QuotaResult(
                        error = redirectDiagnosis("PROPFIND", resp.code, resp.header("Location")),
                    )
                    else -> QuotaResult(
                        error = httpFailure("PROPFIND", "/", resp.code, retryAfter(resp)).message,
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            if (activeCall?.isCanceled() == true || Thread.currentThread().isInterrupted) {
                throw CancellationException("Canceled")
            }
            QuotaResult(error = "PROPFIND quota /: ${e.message ?: e::class.java.simpleName}")
        } catch (e: Exception) {
            QuotaResult(error = "PROPFIND quota /: ${e.message ?: e::class.java.simpleName}")
        }
    }

    private fun redirectDiagnosis(method: String, code: Int, location: String?): String {
        val target = location?.trim().orEmpty()
        return when {
            target.startsWith("https://", ignoreCase = true) ->
                "$method /: server redirects (HTTP $code) to HTTPS — use this Base URL: $target (without trailing slash)."
            target.isNotEmpty() ->
                "$method /: server redirects (HTTP $code) to $target — use that URL as Base URL."
            else ->
                "$method /: server redirects (HTTP $code) without a Location — check the Base URL."
        }
    }

    override fun decodedServerPath(remoteRelativePath: String): String {
        val basePath = parsedBase?.encodedPath?.let { PropfindParser.percentDecode(it) }?.trimEnd('/')
            ?: runCatching { java.net.URI(normalizedBase).path }.getOrNull()?.trimEnd('/')
            ?: ""
        val rel = WebDavPaths.normalizeRelativePath(remoteRelativePath)
        return if (rel.isEmpty()) basePath.ifEmpty { "/" } else "$basePath/$rel"
    }

    companion object {
        const val MAX_BODY_BYTES = 8 * 1024 * 1024
        const val DEFAULT_CONNECT_TIMEOUT_SECONDS = 15
        const val DEFAULT_READ_TIMEOUT_SECONDS = 120
        const val DEFAULT_WRITE_TIMEOUT_SECONDS = 120
        const val MIN_TIMEOUT_SECONDS = 1
        const val MAX_TIMEOUT_SECONDS = 600
        const val MIN_RETRIES = 0
        const val MAX_RETRIES = 10
        /** Maximum 207 per-resource failures listed in one exception message. */
        const val MAX_MULTISTATUS_FAILURES = 10
        /** Maximum detail text length for 207 failures in one exception message. */
        const val MAX_MULTISTATUS_DETAIL_CHARS = 4096
        /** Bounded drain for unsupported-protocol REPORT error bodies. */
        private const val MAX_REPORT_ERROR_DRAIN_BYTES = 64 * 1024

        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

        private data class CapProbe(
            val ok: Boolean,
            val httpCode: Int?,
            val diagnosis: String?,
            val props: RootCapabilityProps?,
            val informational: Boolean = false,
        )

        private data class CapabilityHeaders(
            val davClasses: Set<Int>,
            val allowedMethods: Set<String>,
            val server: String?,
            val msAuthorVia: String?,
        )

        private fun parseCapabilityHeaders(resp: Response): CapabilityHeaders {
            val dav = resp.headers("DAV")
                .flatMap { it.split(',', ' ', '\t') }
                .mapNotNull { it.trim().toIntOrNull() }
                .filter { it in 1..3 }
                .toSet()
            val methods = resp.headers("Allow")
                .flatMap { it.split(',', ' ', '\t') }
                .map { it.trim().uppercase(Locale.US) }
                .filter { it.isNotEmpty() }
                .toSet()
            return CapabilityHeaders(
                davClasses = dav,
                allowedMethods = methods,
                server = resp.header("Server")?.trim()?.takeIf { it.isNotEmpty() },
                msAuthorVia = resp.header("MS-Author-Via")?.trim()?.takeIf { it.isNotEmpty() },
            )
        }

        /**
         * Production profile factory: maps every persisted transport, TLS,
         * proxy and (already resolved) secret field to a client.
         */
        fun fromProfile(
            profile: ServerProfile,
            password: String,
            secrets: ServerSecrets = ServerSecrets(),
        ): WebDavClient = WebDavClientConfig.fromProfile(profile, password, secrets).create()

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
            """<?xml version="1.0" encoding="utf-8" ?><propfind xmlns="DAV:"><prop><resourcetype/><getcontentlength/><getlastmodified/><getetag/><getcontentmd5/><checksum/></prop></propfind>"""
                .toRequestBody("application/xml; charset=utf-8".toMediaType())
        private val QUOTA_PROPFIND_BODY =
            """<?xml version="1.0" encoding="utf-8" ?><propfind xmlns="DAV:"><prop><resourcetype/><quota-available-bytes/><quota-used-bytes/></prop></propfind>"""
                .toRequestBody("application/xml; charset=utf-8".toMediaType())
        private val CAPABILITY_PROPFIND_BODY =
            """<?xml version="1.0" encoding="utf-8" ?><propfind xmlns="DAV:"><prop><resourcetype/><getetag/><supported-report-set/><supportedlock/><lockdiscovery/><quota-available-bytes/><quota-used-bytes/></prop></propfind>"""
                .toRequestBody("application/xml; charset=utf-8".toMediaType())
        private val LEGACY_CAPABILITY_PROPFIND_BODY =
            """<?xml version="1.0" encoding="utf-8" ?><propfind xmlns="DAV:"><prop><resourcetype/><getetag/><supported-report-set/><supportedlock/><quota-available-bytes/><quota-used-bytes/></prop></propfind>"""
                .toRequestBody("application/xml; charset=utf-8".toMediaType())
        private val EMPTY_BODY = ByteArray(0).toRequestBody(null)

        private val CONTENT_RANGE_REGEX = Regex("""^bytes (\d+)-(\d+)/(\d+|\*)$""", RegexOption.IGNORE_CASE)
        private val UNSATISFIED_RANGE_REGEX = Regex("""^bytes \*/(\d+|\*)$""", RegexOption.IGNORE_CASE)

        /** Parses `Content-Range: bytes <start>-<end>/<total|*>`; null when malformed. */
        private fun parseContentRange(header: String?): Triple<Long, Long, Long?>? {
            val value = header?.trim() ?: return null
            val match = CONTENT_RANGE_REGEX.matchEntire(value) ?: return null
            val start = match.groupValues[1].toLongOrNull() ?: return null
            val end = match.groupValues[2].toLongOrNull() ?: return null
            val totalRaw = match.groupValues[3]
            val total = if (totalRaw == "*") null else totalRaw.toLongOrNull() ?: return null
            return Triple(start, end, total)
        }

        /** Parses a 416 `Content-Range` with unsatisfied-range form (`bytes` `*` slash total/`*`); null when missing/malformed. */
        private fun parseUnsatisfiedRangeTotal(header: String?): Long? {
            val value = header?.trim() ?: return null
            val match = UNSATISFIED_RANGE_REGEX.matchEntire(value) ?: return null
            val raw = match.groupValues[1]
            return if (raw == "*") null else raw.toLongOrNull()
        }

        /** Strong entity-tag: a non-empty quoted `"..."` value (not weak/bare/`*`). */
        private fun isStrongEntityTag(value: String?): Boolean {
            val v = value?.trim() ?: return false
            return v.length >= 3 &&
                v.startsWith("\"") &&
                v.endsWith("\"") &&
                v.indexOf('"', 1) == v.length - 1
        }

        private fun strongEtagEquals(sent: String, response: String): Boolean {
            val a = sent.trim()
            val b = response.trim()
            return isStrongEntityTag(a) && isStrongEntityTag(b) && a == b
        }

        /** Weak entity-tag: `W/` followed by a non-empty quoted `"..."` tag. */
        private fun isWeakEntityTag(value: String?): Boolean {
            val v = value?.trim() ?: return false
            return v.length >= 4 && v.startsWith("W/") && isStrongEntityTag(v.substring(2))
        }

        /**
         * Compares the listed [expected] tag with the response ETag.
         * Strong expected tags require strong exact comparison (so a weak
         * response `W/"x"` never matches strong `"x"`). Weak expected tags use
         * RFC 9110 §8.8.3.2 weak comparison: strip an optional `W/` prefix from
         * both sides and require the quoted opaque tags to be equal.
         */
        private fun etagMatchesExpected(expected: String, responseEtag: String?): Boolean {
            val exp = expected.trim()
            if (isStrongEntityTag(exp)) {
                return responseEtag != null && strongEtagEquals(exp, responseEtag)
            }
            if (isWeakEntityTag(exp)) {
                val resp = responseEtag?.trim() ?: return false
                val respOpaque = if (resp.startsWith("W/")) resp.substring(2) else resp
                return isStrongEntityTag(respOpaque) && exp.substring(2) == respOpaque
            }
            return false
        }

        /**
         * Returns an error message when [expectedEtag] is non-blank and the
         * response (200/206) carries no compatible ETag; null when validation
         * passes (or when [expectedEtag] is null/blank).
         */
        private fun expectedEtagMismatchMessage(
            remoteRelativePath: String,
            code: Int,
            expectedEtag: String?,
            responseEtag: String?,
        ): String? {
            if (expectedEtag == null || expectedEtag.isBlank()) return null
            val exp = expectedEtag.trim()
            val wellFormed = isStrongEntityTag(exp) || isWeakEntityTag(exp)
            if (!wellFormed) {
                return "GET $remoteRelativePath: invalid expected ETag"
            }
            if (etagMatchesExpected(exp, responseEtag)) return null
            return "GET $remoteRelativePath: $code response ETag does not match the expected ETag"
        }

        /**
         * Validates an If-Match header value before sending it. Null/blank
         * omits the header as before; wildcard `*`, whitespace/control
         * characters and malformed tokens are rejected. Weak quoted tags
         * (`W/"..."`) are allowed through (RFC servers reject them with 412).
         */
        private fun requireValidIfMatchHeader(ifMatchEtag: String?, what: String): String? {
            if (ifMatchEtag == null || ifMatchEtag.isEmpty()) return null
            if (ifMatchEtag == "*") throw IOException("$what: refusing wildcard If-Match (*)")
            if (ifMatchEtag.any { it.isISOControl() }) {
                throw IOException("$what: invalid If-Match header (control characters)")
            }
            if (ifMatchEtag.isBlank()) return null
            if (ifMatchEtag.any { it.isWhitespace() }) {
                throw IOException("$what: invalid If-Match header (whitespace characters)")
            }
            val strong = isStrongEntityTag(ifMatchEtag)
            val weak = ifMatchEtag.startsWith("W/") && isStrongEntityTag(ifMatchEtag.substring(2))
            if (!strong && !weak) throw IOException("$what: invalid If-Match entity-tag")
            return ifMatchEtag
        }

        /**
         * Validates an `If` header value. Null omits the header; malformed,
         * overlong, control-character (CR/LF) or empty values are rejected
         * before any request.
         */
        private fun requireValidIfHeader(ifHeader: String?, what: String): String? {
            if (ifHeader == null) return null
            return try {
                DavConditional.validateIfHeader(ifHeader)
            } catch (e: IllegalArgumentException) {
                throw IOException("$what: invalid If header (${e.message ?: "malformed"})")
            }
        }

        /**
         * Formats/validates an `If-Unmodified-Since` timestamp as an
         * IMF-fixdate GMT string. Null omits the header; invalid/out-of-range
         * timestamps are rejected before any request.
         */
        private fun requireValidIfUnmodifiedSince(epochMs: Long?, what: String): String? {
            if (epochMs == null) return null
            return try {
                HttpDates.requireFormatGmt(epochMs, what)
            } catch (e: IllegalArgumentException) {
                throw IOException(e.message ?: "$what: invalid If-Unmodified-Since date")
            }
        }

        /**
         * Applies WebDAV/HTTP conditional headers to a mutation request.
         * Precedence: If-Match wins over If-Unmodified-Since (both are
         * validated; the date is omitted when If-Match is present per RFC 9110
         * §13.1.4). The WebDAV `If` header is independent and sent in addition.
         * DAV-07 future lock support should build `If` values with
         * [IfHeader.build]/[DavConditional]. Not yet auto-wired into the sync
         * engine (DAV-13/DAV-07 integration hooks only).
         */
        private fun applyConditionalHeaders(
            builder: Request.Builder,
            what: String,
            ifMatchEtag: String?,
            ifUnmodifiedSinceMs: Long?,
            ifHeader: String?,
        ): Request.Builder {
            val sentIfMatch = requireValidIfMatchHeader(ifMatchEtag, what)
            val sentDate = requireValidIfUnmodifiedSince(ifUnmodifiedSinceMs, what)
            val sentIf = requireValidIfHeader(ifHeader, what)
            if (sentIfMatch != null) {
                builder.header("If-Match", sentIfMatch)
            } else if (sentDate != null) {
                builder.header("If-Unmodified-Since", sentDate)
            }
            if (sentIf != null) builder.header("If", sentIf)
            return builder
        }

        private fun parseDigestParams(input: String): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            var i = 0
            while (i < input.length) {
                while (i < input.length && (input[i] == ' ' || input[i] == ',')) i++
                val eq = input.indexOf('=', i)
                if (eq < 0) break
                val key = input.substring(i, eq).trim().lowercase(Locale.US)
                i = eq + 1
                while (i < input.length && input[i] == ' ') i++
                val value: String
                if (i < input.length && input[i] == '"') {
                    i++
                    val sb = StringBuilder()
                    while (i < input.length && input[i] != '"') {
                        if (input[i] == '\\' && i + 1 < input.length) {
                            i++
                            sb.append(input[i])
                            i++
                        } else {
                            sb.append(input[i])
                            i++
                        }
                    }
                    i++
                    value = sb.toString()
                } else {
                    val comma = input.indexOf(',', i)
                    if (comma < 0) {
                        value = input.substring(i).trim()
                        i = input.length
                    } else {
                        value = input.substring(i, comma).trim()
                        i = comma
                    }
                }
                out[key] = value
            }
            return out
        }

        private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

        private fun digestHex(algorithm: String, value: String): String =
            hex(MessageDigest.getInstance(algorithm).digest(value.toByteArray(Charsets.UTF_8)))

        private fun escapeQuoted(value: String): String = value.replace("\\", "\\\\").replace("\"", "\\\"")
    }

    /** OkHttp Authenticator implementing HTTP Digest auth (RFC 2617/7616). */
    private class DigestAuthenticator(
        private val username: String,
        private val password: String,
        private val onRetry: () -> Unit = {},
    ) : Authenticator {
        override fun authenticate(route: Route?, response: Response): Request? {
            if (response.code != 401) return null
            if (response.request.header("Authorization")?.startsWith("Digest ", ignoreCase = true) == true) return null
            val challenge = response.headers("WWW-Authenticate")
                .firstOrNull { it.trimStart().startsWith("Digest ", ignoreCase = true) }
                ?: return null
            val params = parseDigestParams(challenge.trimStart().substringAfter(' ', "").trim())
            val realm = params["realm"] ?: return null
            val nonce = params["nonce"] ?: return null
            val algorithmRaw = params["algorithm"] ?: "MD5"
            val hashAlg = when (algorithmRaw.uppercase(Locale.US)) {
                "MD5", "MD5-SESS" -> "MD5"
                "SHA-256", "SHA-256-SESS" -> "SHA-256"
                else -> return null
            }
            val algorithmHeader = when (algorithmRaw.uppercase(Locale.US)) {
                "MD5-SESS" -> "MD5-sess"
                "SHA-256-SESS" -> "SHA-256-sess"
                else -> hashAlg
            }
            val qopOptions = params["qop"]?.split(',')?.map { it.trim().lowercase(Locale.US) }.orEmpty()
            val qop = if (qopOptions.isEmpty()) {
                null
            } else if ("auth" in qopOptions) {
                "auth"
            } else {
                return null
            }
            val nc = "00000001"
            val cnonce = hex(ByteArray(8).also { java.security.SecureRandom().nextBytes(it) })
            val url = response.request.url
            val uri = url.encodedPath + (url.encodedQuery?.let { "?$it" } ?: "")
            val ha1Base = digestHex(hashAlg, "$username:$realm:$password")
            val ha1 = if (algorithmHeader.endsWith("-sess")) {
                digestHex(hashAlg, "$ha1Base:$nonce:$cnonce")
            } else {
                ha1Base
            }
            val ha2 = digestHex(hashAlg, "${response.request.method}:$uri")
            val responseDigest = if (qop == "auth") {
                digestHex(hashAlg, "$ha1:$nonce:$nc:$cnonce:$qop:$ha2")
            } else {
                digestHex(hashAlg, "$ha1:$nonce:$ha2")
            }
            val header = buildString {
                append("Digest username=\"").append(escapeQuoted(username)).append("\", ")
                append("realm=\"").append(escapeQuoted(realm)).append("\", ")
                append("nonce=\"").append(escapeQuoted(nonce)).append("\", ")
                append("uri=\"").append(uri).append("\", ")
                append("response=\"").append(responseDigest).append('"')
                if (qop != null) {
                    append(", qop=").append(qop)
                    append(", nc=").append(nc)
                    append(", cnonce=\"").append(cnonce).append('"')
                }
                params["opaque"]?.let { append(", opaque=\"").append(escapeQuoted(it)).append('"') }
                append(", algorithm=").append(algorithmHeader)
            }
            val replay = response.request.newBuilder().header("Authorization", header).build()
            onRetry()
            return replay
        }
    }

    /**
     * Global 429 cooldown: before applying the request, wait for any cooldown
     * recorded by an earlier 429; after the response, record a 429 cooldown
     * from Retry-After (or the bounded fallback) for subsequent requests on
     * this client. Per-request retry sleeps remain capped at 2 s.
     */
    private class GlobalBackoffInterceptor(
        private val tracker: RetryAfterTracker,
        private val extraCancel: (Request) -> Boolean = { false },
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val call = chain.call()
            val request = chain.request()
            tracker.awaitCooldown { call.isCanceled() || extraCancel(request) }
            if (extraCancel(request)) throw IOException("Canceled")
            val response = chain.proceed(request)
            tracker.onHttpResponse(response.code, response.header("Retry-After"))
            return response
        }
    }

    /**
     * Bounded retry for idempotent requests (network errors and 429/502/503/504).
     * Retry-After is capped at 2 seconds per retry (documented limitation in
     * [RetryAfter]; hostile/far-future headers never stall syncs for long).
     * The global 429 cooldown in [GlobalBackoffInterceptor] applies to
     * subsequent requests on the client, bounded by its own cap (default 60 s).
     * Responses processed by this retry loop also record every 429 (not just
     * the final attempt) in the tracker.
     */
    private class RetryInterceptor(
        private val maxAttempts: Int,
        private val retryTracker: RetryAfterTracker,
        private val onRetry: () -> Unit = {},
        private val extraCancel: (Request) -> Boolean = { false },
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val method = request.method
            val idempotent = method == "GET" || method == "HEAD" || method == "PROPFIND" ||
                method == "REPORT" || method == "DELETE" || method == "MKCOL" ||
                method == "OPTIONS"
            if (!idempotent || maxAttempts <= 1) return chain.proceed(request)
            var attempt = 1
            while (true) {
                if (extraCancel(request)) throw IOException("Canceled")
                var response: Response? = null
                try {
                    response = chain.proceed(request)
                    val code = response.code
                    // Record every 429 (including one handled by an in-request
                    // retry) so subsequent requests on this client honour the
                    // global cooldown even when this call ultimately succeeds.
                    if (code == 429) {
                        retryTracker.onHttpResponse(code, response.header("Retry-After"))
                    }
                    val retryable = code == 429 || code == 502 || code == 503 || code == 504
                    if (!retryable || attempt >= maxAttempts) return response
                    val delay = RetryAfter.parseSeconds(response.header("Retry-After"))
                        ?.let { minOf(it, 2L) * 1_000L }
                        ?: (300L * attempt)
                    response.close()
                    if (isCancelled(chain, request)) throw IOException("Canceled")
                    onRetry()
                    sleepCancellable(chain, request, delay)
                    attempt++
                } catch (e: IOException) {
                    response?.close()
                    if (attempt >= maxAttempts || isCancelled(chain, request) ||
                        Thread.currentThread().isInterrupted
                    ) {
                        throw e
                    }
                    onRetry()
                    sleepCancellable(chain, request, 300L * attempt)
                    attempt++
                }
            }
        }

        private fun isCancelled(chain: Interceptor.Chain, request: Request): Boolean =
            chain.call().isCanceled() || extraCancel(request)

        private fun sleepCancellable(chain: Interceptor.Chain, request: Request, delayMs: Long) {
            var remaining = delayMs
            while (remaining > 0L) {
                if (isCancelled(chain, request)) throw IOException("Canceled")
                val chunk = minOf(remaining, RetryAfterTracker.WAIT_CHUNK_MS)
                try {
                    Thread.sleep(chunk)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Retry interrupted", e)
                }
                remaining -= chunk
            }
            if (isCancelled(chain, request)) throw IOException("Canceled")
        }
    }
}

/**
 * Wraps a request body so [onProgress] receives cumulative bytes written to
 * the sink. Used by engine uploads and WebDavClient progress tests; creates no
 * extra copy of the body and preserves content type/length/one-shot flags.
 */
internal fun RequestBody.withProgressCallback(onProgress: (Long) -> Unit): RequestBody {
    val delegate = this
    // Shared across writeTo re-invocations (417/Expect retry, digest auth,
    // retry interceptor/redirects) so a replayed body never reports progress
    // going backwards; each attempt reports its own cumulative bytes and only
    // values above the highest reported total are forwarded.
    var reportedMax = 0L
    return object : RequestBody() {
        override fun contentType() = delegate.contentType()
        override fun contentLength(): Long = delegate.contentLength()
        override fun isOneShot(): Boolean = delegate.isOneShot()
        override fun isDuplex(): Boolean = delegate.isDuplex()
        override fun writeTo(sink: BufferedSink) {
            var total = 0L
            val counting = object : Sink {
                override fun write(source: Buffer, byteCount: Long) {
                    sink.write(source, byteCount)
                    total = if (byteCount > Long.MAX_VALUE - total) Long.MAX_VALUE else total + byteCount
                    if (total > reportedMax) {
                        reportedMax = total
                        runCatching { onProgress(total) }
                    }
                }
                override fun flush() = sink.flush()
                override fun timeout(): Timeout = sink.timeout()
                override fun close() {
                    // The owning HTTP call closes the delegate sink; do not
                    // close it early from the counting wrapper.
                }
            }
            val buffered = counting.buffer()
            delegate.writeTo(buffered)
            buffered.flush()
        }
    }
}

/**
 * Wraps a response body so [onProgress] receives cumulative bytes read by the
 * consumer. Uses Okio's streaming source without buffering whole files.
 */
internal fun ResponseBody.withProgressCallback(onProgress: (Long) -> Unit): ResponseBody {
    val delegate = this
    return object : ResponseBody() {
        override fun contentType() = delegate.contentType()
        override fun contentLength(): Long = delegate.contentLength()
        override fun source(): BufferedSource {
            val raw = delegate.source()
            val counting = object : Source {
                private var total = 0L
                override fun read(sink: Buffer, byteCount: Long): Long {
                    val n = raw.read(sink, byteCount)
                    if (n > 0L) {
                        total += n
                        runCatching { onProgress(total) }
                    }
                    return n
                }
                override fun timeout(): Timeout = raw.timeout()
                override fun close() = raw.close()
            }
            return counting.buffer()
        }
    }
}

private fun RangeGetResult.withProgressCallback(onProgress: (Long) -> Unit): RangeGetResult =
    when (this) {
        is RangeGetResult.Full -> copy(body = body.withProgressCallback(onProgress))
        is RangeGetResult.Partial -> copy(body = body.withProgressCallback(onProgress))
        else -> this
    }

/** Interface implemented by [WebDavClient]; lets engine tests inject fakes. */
interface RemoteApi {
    fun list(remoteRelativePath: String): List<PropfindEntry>
    fun ensureCollection(remoteRelativePath: String)
    fun put(remoteRelativePath: String, body: RequestBody)
    /**
     * PUT with cumulative byte-progress callback (XFER-03 foundation).
     * Default wraps the body so existing fakes/implementations work unchanged.
     */
    fun putWithProgress(remoteRelativePath: String, body: RequestBody, onProgress: (Long) -> Unit) {
        put(remoteRelativePath, body.withProgressCallback(onProgress))
    }
    fun head(remoteRelativePath: String): HeadResult
    fun openGet(remoteRelativePath: String): ResponseBody
    /** GET with optional If-Match precondition; 412 throws (never replaces stale local data). */
    fun openGetChecked(remoteRelativePath: String, ifMatchEtag: String?): ResponseBody = openGet(remoteRelativePath)
    /**
     * PROPFIND Depth 0 metadata probe (size/lastModified/ETag). Default null
     * so existing remote fakes/implementations keep compiling.
     */
    fun stat(remoteRelativePath: String): RemoteStat? = null
    /**
     * GET with Range/If-Range/If-Match support. Implementations without range
     * support fall back to a full GET so the engine restarts safely from 0.
     * [expectedEtag] (optional trailing parameter; old callers/fakes compile
     * unchanged) asks the implementation to verify the response ETag against
     * the listed version; the default implementation ignores it.
     */
    fun openGetRange(
        remoteRelativePath: String,
        offset: Long,
        ifMatchEtag: String?,
        ifRangeEtag: String?,
        expectedEtag: String? = null,
    ): RangeGetResult {
        require(offset >= 0L) { "offset must be >= 0" }
        val body = if (ifMatchEtag != null) {
            openGetChecked(remoteRelativePath, ifMatchEtag)
        } else {
            openGet(remoteRelativePath)
        }
        return RangeGetResult.Full(body)
    }
    /**
     * Range GET with cumulative byte-progress callback for each HTTP response
     * body. Default wraps returned bodies so existing fakes work unchanged.
     */
    fun openGetRangeWithProgress(
        remoteRelativePath: String,
        offset: Long,
        ifMatchEtag: String?,
        ifRangeEtag: String?,
        expectedEtag: String?,
        onProgress: (Long) -> Unit,
    ): RangeGetResult = openGetRange(
        remoteRelativePath, offset, ifMatchEtag, ifRangeEtag, expectedEtag,
    ).withProgressCallback(onProgress)
    fun decodedServerPath(remoteRelativePath: String): String
    /** Explicit user-approved deletion of a remote file; returns true on success. */
    fun deleteRemote(remoteRelativePath: String): Boolean = false
    /** Conditional replace PUT; returns false on 412 precondition failure (never overwrites). */
    fun putReplace(remoteRelativePath: String, body: RequestBody, ifMatchEtag: String?): Boolean =
        throw IOException("replace not supported by this remote implementation")
    /** Conditional replace PUT with cumulative byte-progress callback. */
    fun putReplaceWithProgress(
        remoteRelativePath: String,
        body: RequestBody,
        ifMatchEtag: String?,
        onProgress: (Long) -> Unit,
    ): Boolean = putReplace(remoteRelativePath, body.withProgressCallback(onProgress), ifMatchEtag)
    /**
     * Conditional replace PUT with optional WebDAV `If` header and
     * `If-Unmodified-Since` fallback (DAV-10/DAV-07 hook). Default delegates
     * to [putReplace] so existing fakes keep working.
     */
    fun putReplaceConditional(
        remoteRelativePath: String,
        body: RequestBody,
        ifMatchEtag: String?,
        ifUnmodifiedSinceMs: Long?,
        ifHeader: String?,
    ): Boolean = putReplace(remoteRelativePath, body, ifMatchEtag)
    /** Conditional DELETE; returns false on 412 precondition failure. */
    fun deleteRemoteConditional(remoteRelativePath: String, ifMatchEtag: String?): Boolean =
        deleteRemote(remoteRelativePath)
    /**
     * Conditional DELETE with optional WebDAV `If` header and
     * `If-Unmodified-Since` fallback. Default delegates to the two-arg method.
     */
    fun deleteRemoteConditional(
        remoteRelativePath: String,
        ifMatchEtag: String?,
        ifUnmodifiedSinceMs: Long?,
        ifHeader: String?,
    ): Boolean = deleteRemoteConditional(remoteRelativePath, ifMatchEtag)
    /**
     * WebDAV MOVE of a remote file (used to move deletions into the hidden
     * trash collection). Returns true only on 201/204, false when the server
     * refused the move (412 source changed, 409 target exists); throws mapped
     * errors for all other statuses (including 207/200).
     */
    fun moveRemote(fromRelative: String, toRelative: String, ifMatchEtag: String? = null): Boolean = false
    /**
     * Conditional MOVE with optional WebDAV `If` header and
     * `If-Unmodified-Since` fallback. Default delegates to [moveRemote].
     */
    fun moveRemoteConditional(
        fromRelative: String,
        toRelative: String,
        ifMatchEtag: String?,
        ifUnmodifiedSinceMs: Long?,
        ifHeader: String?,
    ): Boolean = moveRemote(fromRelative, toRelative, ifMatchEtag)
    /**
     * WebDAV COPY with Destination derived from the base URL and encoded
     * relative path. `overwrite` defaults to false (`Overwrite: F`, data-safe:
     * never replace an existing destination unless explicitly requested).
     * Supports optional `If`/`If-Match`/`If-Unmodified-Since` conditions.
     * Default throws (unsupported) so existing fakes keep compiling.
     */
    fun copyRemote(
        fromRelative: String,
        toRelative: String,
        overwrite: Boolean = false,
        ifMatchEtag: String? = null,
        ifUnmodifiedSinceMs: Long? = null,
        ifHeader: String? = null,
    ): Boolean = throw IOException("copy not supported by this remote implementation")
    /**
     * Optional checksum-aware create-only PUT (DAV-09). Default delegates to
     * [put]/[putWithProgress] and reports no response checksum so existing
     * fakes keep compiling and behaving unchanged.
     */
    fun putWithChecksum(remoteRelativePath: String, body: RequestBody): ServerChecksum? {
        put(remoteRelativePath, body)
        return null
    }

    fun putWithProgressAndChecksum(
        remoteRelativePath: String,
        body: RequestBody,
        onProgress: (Long) -> Unit,
    ): ServerChecksum? {
        putWithProgress(remoteRelativePath, body, onProgress)
        return null
    }

    /** Optional checksum-aware conditional replace PUT (DAV-09). */
    fun putReplaceWithChecksum(
        remoteRelativePath: String,
        body: RequestBody,
        ifMatchEtag: String?,
    ): PutResult = PutResult(putReplace(remoteRelativePath, body, ifMatchEtag))

    fun putReplaceWithProgressAndChecksum(
        remoteRelativePath: String,
        body: RequestBody,
        ifMatchEtag: String?,
        onProgress: (Long) -> Unit,
    ): PutResult = PutResult(
        putReplaceWithProgress(remoteRelativePath, body, ifMatchEtag, onProgress),
    )

    /** Optional checksum-aware conditional replace PUT with IF headers (DAV-09). */
    fun putReplaceConditionalWithChecksum(
        remoteRelativePath: String,
        body: RequestBody,
        ifMatchEtag: String?,
        ifUnmodifiedSinceMs: Long?,
        ifHeader: String?,
    ): PutResult = PutResult(
        putReplaceConditional(remoteRelativePath, body, ifMatchEtag, ifUnmodifiedSinceMs, ifHeader),
    )

    /**
     * Optional fresh quota PROPFIND (DAV-08). Null means unsupported/not
     * implemented by the remote; [WebDavClient] returns a structured result.
     */
    fun fetchQuota(): QuotaResult? = null

    /**
     * XFER-09: total retry attempts performed by this client so far (HTTP
     * retry interceptor + 417 Expect retry + Digest-auth replay). Best-effort
     * application-level count; OkHttp-internal transparent retries are not
     * counted. Default 0 for fakes/other implementations; the engine records
     * the before/after delta per transfer.
     */
    fun requestRetryCount(): Long = 0L

    /**
     * Optional DAV-02 S5 token-first baseline seed: issues a read-only
     * Depth-0 `PROPFIND` for only `DAV:sync-token` on [remoteRelativePath]
     * (empty/`/` = Base URL collection) and parses the property strictly
     * with [SyncCollection.parseSyncTokenPropfind]. Default returns
     * [SyncTokenFetchResult.Unavailable] (unsupported) so existing fakes keep
     * compiling; [WebDavClient] implements the real transport. Never mutates
     * state and never sends a REPORT.
     */
    fun fetchSyncToken(
        remoteRelativePath: String,
        limits: SyncCollectionLimits = SyncCollectionLimits(),
    ): SyncTokenFetchResult = SyncTokenFetchResult.Unavailable(
        SyncTokenUnavailableReason.UNSUPPORTED,
    )

    /**
     * Optional DAV-02 S4 RFC 6578 `REPORT sync-collection` transport.
     * Default returns a fail-closed unsupported-protocol fallback (no
     * request, no delta/token) so existing remote fakes/implementations keep
     * compiling and callers fall back to full PROPFIND. [WebDavClient]
     * overrides this with the real transport.
     */
    fun reportSyncCollection(
        remoteRelativePath: String,
        syncToken: String?,
        syncLevel: SyncLevel,
        limit: Int? = null,
        initialSync: Boolean = false,
        limits: SyncCollectionLimits = SyncCollectionLimits(),
        origin: String? = null,
    ): SyncCollectionReportResult = SyncCollectionReportResult.Fallback(
        reason = SyncCollectionFallbackReason.UNSUPPORTED_PROTOCOL,
        httpStatus = null,
    )

    /**
     * Convenience overload selecting `sync-level: infinite` when [recursive]
     * is true and `1` otherwise (RFC 6578 §3.3/§3.5.1). Default delegates to
     * the [SyncLevel] overload; existing fakes override neither and get the
     * fail-closed unsupported fallback.
     */
    fun reportSyncCollection(
        remoteRelativePath: String,
        syncToken: String?,
        recursive: Boolean,
        limit: Int? = null,
        initialSync: Boolean = false,
        limits: SyncCollectionLimits = SyncCollectionLimits(),
        origin: String? = null,
    ): SyncCollectionReportResult = reportSyncCollection(
        remoteRelativePath,
        syncToken,
        SyncCollection.syncLevelFor(recursive),
        limit,
        initialSync,
        limits,
        origin,
    )

    /**
     * Optional capability probe (DAV-01). Default null keeps existing remote
     * fakes/implementations compiling; [WebDavClient] returns a full report.
     */
    fun probeCapabilities(): ServerCapabilities? = null
}
