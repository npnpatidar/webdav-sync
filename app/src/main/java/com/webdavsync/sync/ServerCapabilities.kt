package com.webdavsync.sync

import kotlinx.serialization.Serializable

/** ETag flavor observed on the root collection during a capability probe. */
@Serializable
enum class EtagStrength { STRONG, WEAK }

/**
 * Structured result of [WebDavClient.probeCapabilities] (DAV-01). Derived
 * from an OPTIONS request and a root PROPFIND Depth 0 (with Depth 1 fallback
 * for servers that reject Depth 0). Defaults are conservative: unknown or
 * undetected capabilities are false/null rather than assumed.
 *
 * The probe never throws for HTTP/network/malformed-response failures; those
 * are reported in [errors] while informational/fallback observations go into
 * [notes].
 */
@Serializable
data class ServerCapabilities(
    /** DAV compliance classes advertised in the `DAV` header (1, 2, 3). */
    val davClasses: Set<Int> = emptySet(),
    /** Methods advertised in `Allow`, uppercased. */
    val allowedMethods: Set<String> = emptySet(),
    /** `Server` response header, when present. */
    val serverHeader: String? = null,
    /** `MS-Author-Via` response header (old Microsoft/Windows WebDAV hint). */
    val msAuthorVia: String? = null,
    /** Root PROPFIND answered 207 with a valid multistatus document. */
    val propfindRootOk: Boolean = false,
    /** PROPFIND with `Depth: 0` worked on the base collection. */
    val depth0Supported: Boolean = false,
    /** `Depth: 1` worked, or was inferred from a successful Depth 0 probe. */
    val depth1Supported: Boolean = false,
    /** Root `getetag` present (true) / absent (false) / unknown (null). */
    val etagSupported: Boolean? = null,
    /** Strong vs weak root ETag; null when no ETag was observed. */
    val etagStrength: EtagStrength? = null,
    /** `supported-report-set` advertises the DAV `sync-collection` report. */
    val syncCollectionSupported: Boolean = false,
    /** DAV class 2 or an advertised `LOCK` method (or `supportedlock` entries). */
    val lockSupported: Boolean = false,
    /** `UNLOCK` advertised in `Allow`. */
    val unlockSupported: Boolean = false,
    /** `COPY` advertised in `Allow`. */
    val copySupported: Boolean = false,
    /** `MOVE` advertised in `Allow`. */
    val moveSupported: Boolean = false,
    /** `MKCOL` advertised in `Allow`. */
    val mkcolSupported: Boolean = false,
    /** `DELETE` advertised in `Allow`. */
    val deleteSupported: Boolean = false,
    /** `PUT` advertised in `Allow`. */
    val putSupported: Boolean = false,
    /** Root properties exposed quota-available-bytes or quota-used-bytes. */
    val quotaSupported: Boolean = false,
    /** Quota remaining in bytes when reported by the server. */
    val quotaAvailableBytes: Long? = null,
    /** Quota used in bytes when reported by the server. */
    val quotaUsedBytes: Long? = null,
    /** Not probed yet; null = unknown (checksum advertisement is server-specific). */
    val checksumSupported: Boolean? = null,
    /**
     * Digest/checksum support: null = unknown. There is no standard WebDAV
     * property that safely advertises generic digest/checksum support, so the
     * probe deliberately reports unknown rather than guessing.
     */
    val digestChecksumSupported: Boolean? = null,
    /**
     * Partial PUT (Content-Range/PATCH) support: null = unknown. No safe
     * generic non-mutating discovery exists, so the probe stays conservative.
     */
    val partialPutSupported: Boolean? = null,
    /** Lowercased report names advertised in `supported-report-set`. */
    val supportedReports: Set<String> = emptySet(),
    /** Informational observations (fallbacks, inferred values, missing headers). */
    val notes: List<String> = emptyList(),
    /** Non-fatal probe failures (HTTP errors, redirects, malformed responses). */
    val errors: List<String> = emptyList(),
) {
    /** True when both COPY and MOVE are advertised. */
    val copyMoveSupported: Boolean get() = copySupported && moveSupported
}
