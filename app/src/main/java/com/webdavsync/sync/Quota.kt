package com.webdavsync.sync

import com.webdavsync.crypto.FileCrypto
import java.util.Locale

/**
 * Result of a fresh quota PROPFIND (DAV-08). [supported] is true only when
 * the server answered a valid multistatus with quota properties. Negative or
 * malformed individual values are dropped to null (never guessed as 0).
 */
data class QuotaResult(
    val supported: Boolean = false,
    val availableBytes: Long? = null,
    val usedBytes: Long? = null,
    /** Set for transport/HTTP/malformed failures; null when unsupported or usable. */
    val error: String? = null,
) {
    val hasValues: Boolean get() = availableBytes != null || usedBytes != null
    val totalBytes: Long? get() = Quota.totalBytes(availableBytes, usedBytes)
    val usedPercent: Double? get() = Quota.usedPercent(availableBytes, usedBytes)

    companion object {
        /** Converts a persisted capability report into quota metadata when present. */
        fun fromCapabilities(caps: ServerCapabilities?): QuotaResult? {
            if (caps == null) return null
            val available = Quota.normalizeBytes(caps.quotaAvailableBytes)
            val used = Quota.normalizeBytes(caps.quotaUsedBytes)
            if (!caps.quotaSupported && available == null && used == null) return null
            return QuotaResult(
                supported = true,
                availableBytes = available,
                usedBytes = used,
            )
        }
    }
}

/** Outcome of evaluating a rule's planned upload bytes against a known quota. */
sealed interface QuotaPreflight {
    /** Enough (or no upload) quota was known; uploads may proceed. */
    data class Allowed(val availableBytes: Long, val plannedBytes: Long) : QuotaPreflight

    /** Known remaining quota is smaller than the planned upload bytes. */
    data class Insufficient(val availableBytes: Long, val plannedBytes: Long) : QuotaPreflight {
        /** Stable, path-safe log message (raw bytes; UI formats IEC separately). */
        val message: String get() = Quota.blockedMessage(availableBytes, plannedBytes)
    }

    /**
     * Quota or upload size could not be determined (unsupported, malformed,
     * fetch error or unknown file size). Preflight fails open and never blocks
     * an upload without a trustworthy remaining quota.
     */
    data class Unknown(val reason: String? = null) : QuotaPreflight
}

/**
 * Pure quota formatting and upload-preflight helpers (DAV-08).
 *
 * Quota numbers are always validated as non-negative and bounded by [Long]
 * arithmetic. IEC units (1024-based) are used for display. Preflight blocks
 * only when the server reported a usable remaining quota AND the known planned
 * upload bytes exceed it; unsupported/malformed/failed quota probes and
 * unknown sizes fail open with a note instead of blocking sync.
 */
object Quota {
    private val UNITS = arrayOf("KiB", "MiB", "GiB", "TiB")

    fun normalizeBytes(value: Long?): Long? = value?.takeIf { it >= 0L }

    /** Total bytes = available + used when both are valid and do not overflow. */
    fun totalBytes(availableBytes: Long?, usedBytes: Long?): Long? {
        val available = normalizeBytes(availableBytes) ?: return null
        val used = normalizeBytes(usedBytes) ?: return null
        if (available > Long.MAX_VALUE - used) return null
        return available + used
    }

    /** Used percentage in 0..100 when available+used is valid and positive. */
    fun usedPercent(availableBytes: Long?, usedBytes: Long?): Double? {
        val used = normalizeBytes(usedBytes) ?: return null
        val total = totalBytes(availableBytes, used) ?: return null
        if (total <= 0L) return null
        return (used.toDouble() / total.toDouble() * 100.0).coerceIn(0.0, 100.0)
    }

    /** IEC byte formatting shared by UI/report helpers (1024-based). */
    fun formatBytes(bytes: Long): String {
        if (bytes < 0L) return "Unknown"
        if (bytes < 1024L) return "$bytes B"
        var value = bytes.toDouble()
        var unitIndex = -1
        while (value >= 1024.0 && unitIndex < UNITS.lastIndex) {
            value /= 1024.0
            unitIndex++
        }
        return String.format(Locale.US, "%.1f %s", value, UNITS[unitIndex])
    }

    fun formatPercent(percent: Double): String =
        String.format(Locale.US, "%.1f%%", percent.coerceIn(0.0, 100.0))

    fun blockedMessage(availableBytes: Long, plannedBytes: Long): String =
        "Upload blocked: server quota remaining $availableBytes bytes < planned $plannedBytes bytes"

    /**
     * Exact on-wire upload size for a local file, matching engine upload rules:
     * plaintext bytes for unencrypted rules; WDS4 padded ciphertext for
     * encrypted rules with padding enabled and a known plaintext size within
     * [FileCrypto.MAX_PLAIN_SIZE]; WDS3 otherwise. Returns null when the local
     * size is unknown (negative) or the ciphertext size would overflow Long
     * (callers treat that as unknown rather than guessing or wrapping).
     */
    fun uploadWireBytes(localSize: Long, encrypted: Boolean, padEncryptedSizes: Boolean): Long? {
        if (localSize < 0L) return null
        if (!encrypted) return localSize
        if (padEncryptedSizes && localSize <= FileCrypto.MAX_PLAIN_SIZE) {
            return FileCrypto.encryptedSizePadded(localSize)
        }
        // Same layout as FileCrypto.encryptedSize but overflow-safe:
        // 32-byte WDS3 header + 20 bytes per data chunk + plaintext + 20-byte
        // terminal chunk (empty plaintext has zero data chunks).
        val chunks = if (localSize == 0L) 0L else (localSize - 1L) / FileCrypto.CHUNK_SIZE + 1L
        if (chunks > (Long.MAX_VALUE - 52L) / 20L) return null
        val overhead = 32L + chunks * 20L + 20L
        if (localSize > Long.MAX_VALUE - overhead) return null
        return localSize + overhead
    }

    /**
     * Evaluates planned upload bytes. [plannedBytes] is the sum of known
     * planned upload sizes; [allSizesKnown] is false when at least one planned
     * file size is unknown. A known overflow (including a saturated plan sum
     * when [plannedBytesOverflow] is true) still blocks; otherwise unknown
     * sizes fail open. A null/non-positive [plannedBytes] with known sizes
     * allows (zero-byte upload plan).
     */
    fun evaluateUploadPreflight(
        quota: QuotaResult?,
        plannedBytes: Long?,
        allSizesKnown: Boolean = true,
        plannedBytesOverflow: Boolean = false,
    ): QuotaPreflight {
        if (quota == null) return QuotaPreflight.Unknown("quota not fetched")
        if (!quota.supported) {
            return QuotaPreflight.Unknown(quota.error ?: "server does not report quota")
        }
        val available = normalizeBytes(quota.availableBytes)
            ?: return QuotaPreflight.Unknown(quota.error ?: "quota remaining unavailable")
        if (plannedBytes == null || plannedBytes < 0L) {
            return QuotaPreflight.Unknown("planned upload size unknown")
        }
        if (plannedBytesOverflow || plannedBytes > available) {
            return QuotaPreflight.Insufficient(available, plannedBytes)
        }
        if (!allSizesKnown) {
            return QuotaPreflight.Unknown("one or more planned upload sizes unknown")
        }
        return QuotaPreflight.Allowed(available, plannedBytes)
    }

    /**
     * True when a rule run should attempt a fresh quota PROPFIND before upload
     * planning. Avoids extra requests when the persisted report explicitly
     * says quota is unsupported, or when there are no upload actions.
     */
    fun shouldFetchForPreflight(
        profileLastCapabilities: ServerCapabilities?,
        hasPlannedUploads: Boolean,
    ): Boolean {
        if (!hasPlannedUploads) return false
        return profileLastCapabilities?.quotaSupported != false
    }
}
