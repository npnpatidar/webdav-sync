package com.webdavsync.sync

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/** ETag flavor observed on the root collection during a capability probe. */
@Serializable
enum class EtagStrength { STRONG, WEAK }

/**
 * Structured result of [WebDavClient.probeCapabilities] (DAV-01/DAV-07 L2).
 * Derived from an OPTIONS request and a root PROPFIND Depth 0 (with Depth 1
 * fallback for servers that reject Depth 0). Defaults are conservative:
 * unknown or undetected capabilities are false/null rather than assumed.
 *
 * The probe never throws for HTTP/network/malformed-response failures; those
 * are reported in [errors] while informational/fallback observations go into
 * [notes].
 *
 * DAV-07 L2 adds advisory lock capability facts parsed from the root
 * PROPFIND (`supportedlock` write scopes and `lockdiscovery` property
 * support, RFC 4918 §6.8/§15.10). [lockCoordinationSupported] is derived
 * fail-closed and is never trusted from input: it is true only when
 * `UNLOCK`, exclusive write lock scope and lock discovery support are all
 * proven. Lock coordination is advisory only and is **not used by the sync
 * engine** (engine lock coordination remains research/deferred). No lock
 * tokens, hrefs or active-lock details are stored in this report.
 */
@Serializable(with = ServerCapabilitiesSerializer::class)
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
    /**
     * Root PROPFIND `DAV:supportedlock` (RFC 4918 §15.10) advertises an
     * exclusive write lock entry. null = unknown/legacy/not probed; false =
     * not advertised, empty, 404/absent or malformed (fail-safe); true =
     * proven by strict parsing of a 2xx propstat. Advisory only.
     */
    val exclusiveWriteLockSupported: Boolean? = null,
    /**
     * Root PROPFIND `DAV:supportedlock` advertises a shared write lock entry.
     * null = unknown/legacy/not probed; false = not advertised, empty,
     * 404/absent or malformed (fail-safe); true = proven by strict parsing.
     * Advisory only; shared locks are never used by the engine.
     */
    val sharedWriteLockSupported: Boolean? = null,
    /**
     * Root PROPFIND `DAV:lockdiscovery` property support per RFC 4918 §6.8
     * (whether the property can be queried), NOT whether a lock is currently
     * active. null = unknown/legacy/not probed; false = 404/absent/malformed
     * (fail-safe); true = a 2xx propstat returned the property, even with
     * zero active locks. Advisory only; active lock details are discarded.
     */
    val lockDiscoverySupported: Boolean? = null,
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
    /**
     * Derived fail-closed lock coordination advertisement: true only when
     * `UNLOCK` (RFC 4918 §9.11), exclusive write lock support (`supportedlock`)
     * and `lockdiscovery` property support (§6.8) are all proven. Persisted in
     * JSON as a normalized derived boolean, but normalized on decode and never
     * trusted from input. Advisory only: the sync engine does not acquire or
     * coordinate locks (engine coordination remains research/deferred).
     */
    val lockCoordinationSupported: Boolean
        get() = unlockSupported &&
            lockDiscoverySupported == true &&
            exclusiveWriteLockSupported == true

    /** True when both COPY and MOVE are advertised. */
    val copyMoveSupported: Boolean get() = copySupported && moveSupported

    /**
     * Compatibility constructor accepting the persisted derived
     * [lockCoordinationSupported] field by name. The value is intentionally
     * ignored: [lockCoordinationSupported] is always derived fail-closed from
     * UNLOCK + exclusive write lock + lock discovery support so corrupt or
     * hand-edited reports cannot claim coordination.
     */
    constructor(
        davClasses: Set<Int> = emptySet(),
        allowedMethods: Set<String> = emptySet(),
        serverHeader: String? = null,
        msAuthorVia: String? = null,
        propfindRootOk: Boolean = false,
        depth0Supported: Boolean = false,
        depth1Supported: Boolean = false,
        etagSupported: Boolean? = null,
        etagStrength: EtagStrength? = null,
        syncCollectionSupported: Boolean = false,
        lockSupported: Boolean = false,
        unlockSupported: Boolean = false,
        exclusiveWriteLockSupported: Boolean? = null,
        sharedWriteLockSupported: Boolean? = null,
        lockDiscoverySupported: Boolean? = null,
        copySupported: Boolean = false,
        moveSupported: Boolean = false,
        mkcolSupported: Boolean = false,
        deleteSupported: Boolean = false,
        putSupported: Boolean = false,
        quotaSupported: Boolean = false,
        quotaAvailableBytes: Long? = null,
        quotaUsedBytes: Long? = null,
        checksumSupported: Boolean? = null,
        digestChecksumSupported: Boolean? = null,
        partialPutSupported: Boolean? = null,
        supportedReports: Set<String> = emptySet(),
        notes: List<String> = emptyList(),
        errors: List<String> = emptyList(),
        @Suppress("UNUSED_PARAMETER") lockCoordinationSupported: Boolean,
    ) : this(
        davClasses = davClasses,
        allowedMethods = allowedMethods,
        serverHeader = serverHeader,
        msAuthorVia = msAuthorVia,
        propfindRootOk = propfindRootOk,
        depth0Supported = depth0Supported,
        depth1Supported = depth1Supported,
        etagSupported = etagSupported,
        etagStrength = etagStrength,
        syncCollectionSupported = syncCollectionSupported,
        lockSupported = lockSupported,
        unlockSupported = unlockSupported,
        exclusiveWriteLockSupported = exclusiveWriteLockSupported,
        sharedWriteLockSupported = sharedWriteLockSupported,
        lockDiscoverySupported = lockDiscoverySupported,
        copySupported = copySupported,
        moveSupported = moveSupported,
        mkcolSupported = mkcolSupported,
        deleteSupported = deleteSupported,
        putSupported = putSupported,
        quotaSupported = quotaSupported,
        quotaAvailableBytes = quotaAvailableBytes,
        quotaUsedBytes = quotaUsedBytes,
        checksumSupported = checksumSupported,
        digestChecksumSupported = digestChecksumSupported,
        partialPutSupported = partialPutSupported,
        supportedReports = supportedReports,
        notes = notes,
        errors = errors,
    )

    /**
     * Compatibility copy overload accepting the derived persisted
     * [lockCoordinationSupported] field by name. As with the secondary
     * constructor, the supplied value is ignored and the result always derives
     * coordination fail-closed from the three prerequisite fields.
     */
    @Suppress("UNUSED_PARAMETER")
    fun copy(
        davClasses: Set<Int> = this.davClasses,
        allowedMethods: Set<String> = this.allowedMethods,
        serverHeader: String? = this.serverHeader,
        msAuthorVia: String? = this.msAuthorVia,
        propfindRootOk: Boolean = this.propfindRootOk,
        depth0Supported: Boolean = this.depth0Supported,
        depth1Supported: Boolean = this.depth1Supported,
        etagSupported: Boolean? = this.etagSupported,
        etagStrength: EtagStrength? = this.etagStrength,
        syncCollectionSupported: Boolean = this.syncCollectionSupported,
        lockSupported: Boolean = this.lockSupported,
        unlockSupported: Boolean = this.unlockSupported,
        exclusiveWriteLockSupported: Boolean? = this.exclusiveWriteLockSupported,
        sharedWriteLockSupported: Boolean? = this.sharedWriteLockSupported,
        lockDiscoverySupported: Boolean? = this.lockDiscoverySupported,
        copySupported: Boolean = this.copySupported,
        moveSupported: Boolean = this.moveSupported,
        mkcolSupported: Boolean = this.mkcolSupported,
        deleteSupported: Boolean = this.deleteSupported,
        putSupported: Boolean = this.putSupported,
        quotaSupported: Boolean = this.quotaSupported,
        quotaAvailableBytes: Long? = this.quotaAvailableBytes,
        quotaUsedBytes: Long? = this.quotaUsedBytes,
        checksumSupported: Boolean? = this.checksumSupported,
        digestChecksumSupported: Boolean? = this.digestChecksumSupported,
        partialPutSupported: Boolean? = this.partialPutSupported,
        supportedReports: Set<String> = this.supportedReports,
        notes: List<String> = this.notes,
        errors: List<String> = this.errors,
        lockCoordinationSupported: Boolean,
    ): ServerCapabilities = ServerCapabilities(
        davClasses = davClasses,
        allowedMethods = allowedMethods,
        serverHeader = serverHeader,
        msAuthorVia = msAuthorVia,
        propfindRootOk = propfindRootOk,
        depth0Supported = depth0Supported,
        depth1Supported = depth1Supported,
        etagSupported = etagSupported,
        etagStrength = etagStrength,
        syncCollectionSupported = syncCollectionSupported,
        lockSupported = lockSupported,
        unlockSupported = unlockSupported,
        exclusiveWriteLockSupported = exclusiveWriteLockSupported,
        sharedWriteLockSupported = sharedWriteLockSupported,
        lockDiscoverySupported = lockDiscoverySupported,
        copySupported = copySupported,
        moveSupported = moveSupported,
        mkcolSupported = mkcolSupported,
        deleteSupported = deleteSupported,
        putSupported = putSupported,
        quotaSupported = quotaSupported,
        quotaAvailableBytes = quotaAvailableBytes,
        quotaUsedBytes = quotaUsedBytes,
        checksumSupported = checksumSupported,
        digestChecksumSupported = digestChecksumSupported,
        partialPutSupported = partialPutSupported,
        supportedReports = supportedReports,
        notes = notes,
        errors = errors,
    )
}

/**
 * Serializer for [ServerCapabilities]. Persists lock capability fields and
 * the normalized derived [ServerCapabilities.lockCoordinationSupported]
 * boolean, while decoding always recomputes coordination fail-closed from the
 * three prerequisite fields (legacy reports without it decode to false).
 *
 * Wire strictness: every new persisted boolean field must be absent (legacy
 * default) or a JSON `true`/`false` primitive. Explicit JSON `null`, strings,
 * numbers, objects and arrays are rejected with [SerializationException]
 * before any normalization. Nullable fields that are null are omitted on
 * encode so a written report can always be decoded again.
 */
object ServerCapabilitiesSerializer : KSerializer<ServerCapabilities> {
    private val delegate = ServerCapabilitiesSurrogate.serializer()

    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun serialize(encoder: Encoder, value: ServerCapabilities) {
        encoder.encodeSerializableValue(
            delegate,
            ServerCapabilitiesSurrogate(
                davClasses = value.davClasses,
                allowedMethods = value.allowedMethods,
                serverHeader = value.serverHeader,
                msAuthorVia = value.msAuthorVia,
                propfindRootOk = value.propfindRootOk,
                depth0Supported = value.depth0Supported,
                depth1Supported = value.depth1Supported,
                etagSupported = value.etagSupported,
                etagStrength = value.etagStrength,
                syncCollectionSupported = value.syncCollectionSupported,
                lockSupported = value.lockSupported,
                unlockSupported = value.unlockSupported,
                exclusiveWriteLockSupported = value.exclusiveWriteLockSupported
                    ?.let(::JsonPrimitive) ?: ABSENT_CAPABILITY_FLAG,
                sharedWriteLockSupported = value.sharedWriteLockSupported
                    ?.let(::JsonPrimitive) ?: ABSENT_CAPABILITY_FLAG,
                lockDiscoverySupported = value.lockDiscoverySupported
                    ?.let(::JsonPrimitive) ?: ABSENT_CAPABILITY_FLAG,
                lockCoordinationSupported = JsonPrimitive(value.lockCoordinationSupported),
                copySupported = value.copySupported,
                moveSupported = value.moveSupported,
                mkcolSupported = value.mkcolSupported,
                deleteSupported = value.deleteSupported,
                putSupported = value.putSupported,
                quotaSupported = value.quotaSupported,
                quotaAvailableBytes = value.quotaAvailableBytes,
                quotaUsedBytes = value.quotaUsedBytes,
                checksumSupported = value.checksumSupported,
                digestChecksumSupported = value.digestChecksumSupported,
                partialPutSupported = value.partialPutSupported,
                supportedReports = value.supportedReports,
                notes = value.notes,
                errors = value.errors,
            ),
        )
    }

    override fun deserialize(decoder: Decoder): ServerCapabilities {
        val s = decoder.decodeSerializableValue(delegate)
        // Validate the persisted derived field's wire type: missing legacy is
        // allowed; null/non-boolean is rejected. Its value is never trusted and
        // is always recomputed fail-closed from the prerequisites below.
        decodeOptionalStrictBoolean(s.lockCoordinationSupported, "lockCoordinationSupported")
        return ServerCapabilities(
            davClasses = s.davClasses,
            allowedMethods = s.allowedMethods,
            serverHeader = s.serverHeader,
            msAuthorVia = s.msAuthorVia,
            propfindRootOk = s.propfindRootOk,
            depth0Supported = s.depth0Supported,
            depth1Supported = s.depth1Supported,
            etagSupported = s.etagSupported,
            etagStrength = s.etagStrength,
            syncCollectionSupported = s.syncCollectionSupported,
            lockSupported = s.lockSupported,
            unlockSupported = s.unlockSupported,
            exclusiveWriteLockSupported = decodeOptionalStrictBoolean(
                s.exclusiveWriteLockSupported,
                "exclusiveWriteLockSupported",
            ),
            sharedWriteLockSupported = decodeOptionalStrictBoolean(
                s.sharedWriteLockSupported,
                "sharedWriteLockSupported",
            ),
            lockDiscoverySupported = decodeOptionalStrictBoolean(
                s.lockDiscoverySupported,
                "lockDiscoverySupported",
            ),
            copySupported = s.copySupported,
            moveSupported = s.moveSupported,
            mkcolSupported = s.mkcolSupported,
            deleteSupported = s.deleteSupported,
            putSupported = s.putSupported,
            quotaSupported = s.quotaSupported,
            quotaAvailableBytes = s.quotaAvailableBytes,
            quotaUsedBytes = s.quotaUsedBytes,
            checksumSupported = s.checksumSupported,
            digestChecksumSupported = s.digestChecksumSupported,
            partialPutSupported = s.partialPutSupported,
            supportedReports = s.supportedReports,
            notes = s.notes,
            errors = s.errors,
        )
    }
}

/**
 * Sentinel default for the persisted lock/coordination wire fields. Identity
 * comparison (`===`) distinguishes a missing legacy JSON key from an explicit
 * `null` (which decodes to [kotlinx.serialization.json.JsonNull]).
 */
private val ABSENT_CAPABILITY_FLAG: JsonElement = JsonPrimitive("\u0000__wds_absent_capability_flag__")

/**
 * Strict wire validation for persisted lock capability fields: only JSON
 * `true`/`false` primitives are accepted. Explicit null, strings such as
 * `"true"`, numbers, objects and arrays fail closed so corrupt persisted
 * reports reject the whole blob. Missing fields keep legacy defaults.
 */
private fun decodeOptionalStrictBoolean(raw: JsonElement, field: String): Boolean? {
    if (raw === ABSENT_CAPABILITY_FLAG) return null
    if (raw !is JsonPrimitive || raw.isString) {
        throw SerializationException("Invalid boolean for $field")
    }
    return when (raw.content) {
        "true" -> true
        "false" -> false
        else -> throw SerializationException("Invalid boolean for $field")
    }
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
private data class ServerCapabilitiesSurrogate(
    val davClasses: Set<Int> = emptySet(),
    val allowedMethods: Set<String> = emptySet(),
    val serverHeader: String? = null,
    val msAuthorVia: String? = null,
    val propfindRootOk: Boolean = false,
    val depth0Supported: Boolean = false,
    val depth1Supported: Boolean = false,
    val etagSupported: Boolean? = null,
    val etagStrength: EtagStrength? = null,
    val syncCollectionSupported: Boolean = false,
    val lockSupported: Boolean = false,
    val unlockSupported: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val exclusiveWriteLockSupported: JsonElement = ABSENT_CAPABILITY_FLAG,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val sharedWriteLockSupported: JsonElement = ABSENT_CAPABILITY_FLAG,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val lockDiscoverySupported: JsonElement = ABSENT_CAPABILITY_FLAG,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val lockCoordinationSupported: JsonElement = ABSENT_CAPABILITY_FLAG,
    val copySupported: Boolean = false,
    val moveSupported: Boolean = false,
    val mkcolSupported: Boolean = false,
    val deleteSupported: Boolean = false,
    val putSupported: Boolean = false,
    val quotaSupported: Boolean = false,
    val quotaAvailableBytes: Long? = null,
    val quotaUsedBytes: Long? = null,
    val checksumSupported: Boolean? = null,
    val digestChecksumSupported: Boolean? = null,
    val partialPutSupported: Boolean? = null,
    val supportedReports: Set<String> = emptySet(),
    val notes: List<String> = emptyList(),
    val errors: List<String> = emptyList(),
)
