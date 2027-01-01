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
 * - Hard HTTP failures (401, non-token 403, 404, 429, other 5xx, redirects,
 *   200 non-multistatus), network failures and cancellation are thrown as
 *   [HttpStatusException], `IOException` or `CancellationException`.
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
    }

    data class Fallback(
        val reason: SyncCollectionFallbackReason,
        override val httpStatus: Int?,
        val errorBody: SyncCollectionErrorBody? = null,
    ) : SyncCollectionReportResult() {
        override val requiresFallback: Boolean get() = true
    }
}

/** Pure classification helpers for the DAV-02 S4 REPORT transport. */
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
        if (httpStatus == 403) {
            val kind = runCatching {
                SyncCollection.classifyHttpError(httpStatus, body, limits)
            }.getOrDefault(SyncCollectionHttpErrorKind.OTHER)
            return SyncCollectionFallbackReason.TOKEN_EXPIRED.takeIf {
                kind == SyncCollectionHttpErrorKind.VALID_SYNC_TOKEN
            }
        }
        if (httpStatus == 507) {
            val kind = runCatching {
                SyncCollection.classifyHttpError(httpStatus, body, limits)
            }.getOrDefault(SyncCollectionHttpErrorKind.OTHER)
            return SyncCollectionFallbackReason.LIMIT_EXCEEDED.takeIf {
                kind == SyncCollectionHttpErrorKind.NUMBER_OF_MATCHES_WITHIN_LIMITS
            }
        }
        return when (httpStatus) {
            400, 405, 409, 415, 422, 501 -> SyncCollectionFallbackReason.UNSUPPORTED_PROTOCOL
            else -> null
        }
    }
}
