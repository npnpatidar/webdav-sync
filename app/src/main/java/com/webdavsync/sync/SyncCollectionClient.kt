package com.webdavsync.sync

/**
 * Why a `REPORT sync-collection` HTTP response cannot supply a usable delta
 * and the caller should fall back to a full PROPFIND listing (DAV-02 S4).
 *
 * Mirrors `SyncListingPolicy.httpFallbackReason` (DAV-02 S2) without making
 * the transport layer depend on the listing-state module.
 */
enum class SyncCollectionFallbackReason {
    /** 403 with `DAV:error/DAV:valid-sync-token` (RFC 6578 §3.2). */
    TOKEN_EXPIRED,

    /** 507 with `DAV:error/DAV:number-of-matches-within-limits` (RFC 6578 §3.7/§3.12). */
    LIMIT_EXCEEDED,

    /** Method/media/protocol rejection: 400/405/409/415/422/501. */
    UNSUPPORTED_PROTOCOL,
}

/**
 * Structured outcome of [RemoteApi.reportSyncCollection].
 *
 * - [Multistatus] is an HTTP 207 response parsed by [SyncCollection.parse].
 *   Its [SyncCollectionResponse.ok] / [complete] / [truncated] /
 *   [requiresFallback] fields carry the full protocol classification. A
 *   malformed, empty, hostile or oversized 207 body is represented as a
 *   [Multistatus] whose response has `error != null` / `requiresFallback`
 *   (fail closed, no partial delta or token).
 * - [Fallback] is a top-level HTTP status classified as a full-listing
 *   fallback (token expiry, unsupported limit, unsupported REPORT protocol).
 *   No delta/token is exposed; the response body itself is never retained.
 *   For 403/507 fallbacks [Fallback.errorBody] is the single bounded parse
 *   result (strict UTF-8, at most the clamped `maxXmlBytes`) whose
 *   classification produced [reason].
 * - Hard HTTP failures (401, non-token 403, 404, 429, other 5xx, redirects,
 *   non-207 2xx) network failures and cancellation are thrown as
 *   [HttpStatusException], `IOException` or `CancellationException`. HTTP 404
 *   is always a hard [HttpStatusException] (status 404), never a fallback or
 *   empty delta, so S5 can run its existing missing-root flow.
 * - `toString` is redacted on both variants: it never includes sync tokens,
 *   error-body text, member hrefs/relative paths or other server-controlled
 *   strings.
 */
sealed class SyncCollectionReportResult {
    /** HTTP status when a response was received; null for an unsupported fake transport. */
    abstract val httpStatus: Int?

    /** True when the caller should fall back to full PROPFIND for the run. */
    abstract val requiresFallback: Boolean

    data class Multistatus(
        val response: SyncCollectionResponse,
        override val httpStatus: Int = 207,
    ) : SyncCollectionReportResult() {
        override val requiresFallback: Boolean get() = response.requiresFallback

        override fun toString(): String =
            "SyncCollectionReportResult.Multistatus(" +
                "httpStatus=$httpStatus, " +
                "requiresFallback=$requiresFallback, " +
                "ok=${response.ok}, " +
                "complete=${response.complete}, " +
                "syncTokenPresent=${response.syncTokenPresent}, " +
                "truncated=${response.truncated}, " +
                "changed=${response.changed.size}, " +
                "removed=${response.removed.size}, " +
                "unsupportedTraversal=${response.unsupportedTraversal.size}, " +
                "errorCode=${response.error?.code?.name ?: "null"}, " +
                "errorMessage=${response.error?.message ?: "null"}" +
                ")"
    }

    data class Fallback(
        val reason: SyncCollectionFallbackReason,
        override val httpStatus: Int?,
        val errorBody: SyncCollectionErrorBody? = null,
    ) : SyncCollectionReportResult() {
        override val requiresFallback: Boolean get() = true

        override fun toString(): String =
            "SyncCollectionReportResult.Fallback(" +
                "httpStatus=$httpStatus, " +
                "reason=${reason.name}, " +
                "requiresFallback=$requiresFallback, " +
                "errorBodyKind=${errorBody?.kind?.name ?: "null"}, " +
                "validSyncToken=${errorBody?.validSyncToken ?: false}, " +
                "numberOfMatchesWithinLimits=${errorBody?.numberOfMatchesWithinLimits ?: false}, " +
                "errorBodyMalformed=${errorBody?.malformed ?: false}, " +
                "errorCode=${errorBody?.error?.code?.name ?: "null"}" +
                ")"
    }
}

/** Why a Depth-0 `DAV:sync-token` property fetch did not yield a usable token. */
enum class SyncTokenUnavailableReason {
    /** Transport/fake does not implement the token property fetch. */
    UNSUPPORTED,
    /** Collection/root does not exist (404): caller keeps its missing-root flow. */
    NOT_FOUND,
    /** 207 response was malformed, wrong-root, ambiguous or over limits. */
    MALFORMED,
    /** 207 parsed but the DAV:sync-token property is missing/404 or invalid. */
    INVALID_TOKEN,
    /**
     * Depth-0 PROPFIND for the property was rejected as unsupported
     * (400/403/405/409/415/422/501). Unlike `REPORT sync-collection` (where
     * 403 without `DAV:valid-sync-token` is a hard error), token-fetch 403
     * is graceful here; the following authoritative full PROPFIND still
     * surfaces a real 403 auth failure as a normal hard error.
     */
    PROPERTY_UNSUPPORTED,
}

/**
 * Result of the optional DAV-02 S5 token-first baseline fetch
 * ([RemoteApi.fetchSyncToken]): a Depth-0 `PROPFIND` requesting only
 * `DAV:sync-token` before the authoritative full listing. A [Unavailable]
 * result is a graceful fallback (full listing runs without persisting a new
 * token/state; an existing state is retained) for 400/403/404/405/409/415/
 * 422/501 or malformed/oversize/missing/invalid-token 207 responses.
 * 401, 429, other 5xx, redirects, network/body-read I/O failures and
 * cancellation throw normal `HttpStatusException`/`IOException`/
 * `CancellationException` instead. Token-fetch 403 is deliberately graceful
 * (REPORT 403 is hard unless `DAV:valid-sync-token`); a real auth 403 still
 * surfaces from the subsequent full listing. Both variants redact `toString`
 * (never includes tokens/paths).
 */
sealed class SyncTokenFetchResult {
    data class Available(val token: String) : SyncTokenFetchResult() {
        override fun toString(): String = "SyncTokenFetchResult.Available(tokenPresent=true)"
    }

    data class Unavailable(
        val reason: SyncTokenUnavailableReason,
        val httpStatus: Int? = null,
    ) : SyncTokenFetchResult() {
        override fun toString(): String =
            "SyncTokenFetchResult.Unavailable(reason=${reason.name}, httpStatus=$httpStatus)"
    }
}

/**
 * Pure classification helpers for the DAV-02 S4 REPORT transport.
 *
 * 403/507 error-body contract: the transport reads the body bounded to the
 * clamped `maxXmlBytes`, requires strict UTF-8 (invalid bytes fail closed)
 * and calls [SyncCollection.parseErrorBody] once; classification is derived
 * from that single [SyncCollectionErrorBody]. Empty, oversized, malformed,
 * DTD/entity-containing, wrong-namespace or HTML error bodies are
 * `malformed`/`OTHER` and therefore remain hard [HttpStatusException]s; they
 * are never masked as a DAV precondition fallback. HTTP 404 is always a hard
 * [HttpStatusException] (404), never a fallback, for S5's missing-root flow.
 */
object SyncCollectionClient {
    /**
     * Classifies a top-level REPORT HTTP failure as a fallback (null when it
     * must remain a normal hard HTTP error). Matches the S2 policy exactly:
     * 403 only with `DAV:valid-sync-token`; 507 only with
     * `DAV:number-of-matches-within-limits`; 400/405/409/415/422/501
     * unsupported protocol. 401, non-token 403, 404, 429, redirects and
     * other 5xx return null (never masked as fallback).
     */
    fun classifyHttpFallback(
        httpStatus: Int,
        body: String? = null,
        limits: SyncCollectionLimits = SyncCollectionLimits(),
    ): SyncCollectionFallbackReason? {
        val errorBody = if (httpStatus == 403 || httpStatus == 507) {
            runCatching { SyncCollection.parseErrorBody(httpStatus, body, limits) }.getOrNull()
        } else {
            null
        }
        return classifyParsedHttpFallback(httpStatus, errorBody)
    }

    /**
     * Classifies an already-parsed [SyncCollectionErrorBody] (single-parse
     * transport path) without re-parsing the error body. Returns null when the
     * status/body combination must stay a hard HTTP error.
     */
    fun classifyParsedHttpFallback(
        httpStatus: Int,
        errorBody: SyncCollectionErrorBody?,
    ): SyncCollectionFallbackReason? = when {
        httpStatus == 403 && errorBody?.kind == SyncCollectionHttpErrorKind.VALID_SYNC_TOKEN ->
            SyncCollectionFallbackReason.TOKEN_EXPIRED
        httpStatus == 507 &&
            errorBody?.kind == SyncCollectionHttpErrorKind.NUMBER_OF_MATCHES_WITHIN_LIMITS ->
            SyncCollectionFallbackReason.LIMIT_EXCEEDED
        httpStatus == 400 || httpStatus == 405 || httpStatus == 409 ||
            httpStatus == 415 || httpStatus == 422 || httpStatus == 501 ->
            SyncCollectionFallbackReason.UNSUPPORTED_PROTOCOL
        else -> null
    }
}
