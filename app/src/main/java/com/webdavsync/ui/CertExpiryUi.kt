package com.webdavsync.ui

import com.webdavsync.sync.CertificateInfo
import com.webdavsync.sync.TlsCertificates

/** Expiry status for a configured certificate or chain. */
enum class CertExpiryStatus {
    OK,
    EXPIRING_SOON,
    EXPIRED,
    UNPARSEABLE,
    UNKNOWN,
}

/** Pure expiry evaluation result (never includes certificate bytes/secrets). */
data class CertExpiryResult(
    val status: CertExpiryStatus,
    val expiresAtEpochMs: Long? = null,
    /** Whole days until expiry (rounded up); null when expired/unknown/unparseable. */
    val daysRemaining: Int? = null,
    val certificateCount: Int = 0,
    val subject: String? = null,
) {
    val hasWarning: Boolean
        get() = status == CertExpiryStatus.EXPIRED || status == CertExpiryStatus.EXPIRING_SOON
}

/**
 * SEC-05 certificate expiry/rotation warnings.
 *
 * Parses public certificate metadata through the existing [TlsCertificates]
 * helpers (PEM, DER bytes or bare Base64 DER, plus PKCS#12 client chains) and
 * compares `notAfter` against an injected clock. Malformed/blank input never
 * throws; callers get [CertExpiryStatus.UNPARSEABLE] or
 * [CertExpiryStatus.UNKNOWN].
 *
 * Limits: a pinned server certificate stores only its SHA-256 fingerprint
 * (`ServerProfile.pinnedCertSha256`), so its expiry cannot be computed here
 * and is reported as [CertExpiryStatus.UNKNOWN] (no warning). Rotation is
 * manual: the warnings point users to Server settings, where existing
 * import/replace/remove flows rotate CA/client/pinned certificates.
 */
object CertExpiryUi {
    const val EXPIRING_SOON_DAYS = 30
    const val MILLIS_PER_DAY = 86_400_000L

    const val LABEL_CUSTOM_CA = "Custom CA certificate"
    const val LABEL_CLIENT_CERTIFICATE = "Client certificate"
    const val LABEL_PINNED_CERTIFICATE = "Pinned server certificate"

    private const val MAX_THRESHOLD_DAYS = 3_650_000

    /**
     * Evaluates one certificate's expiry. Expiry is reached at `notAfter`
     * itself (`nowMs >= notAfter`). A positive remaining duration is reported
     * in ceil days; anything within [expirySoonDays] (default 30) is
     * [CertExpiryStatus.EXPIRING_SOON].
     */
    fun evaluateCertificateInfo(
        info: CertificateInfo,
        nowMs: Long = System.currentTimeMillis(),
        expirySoonDays: Int = EXPIRING_SOON_DAYS,
    ): CertExpiryResult = evaluateInfo(info, nowMs, expirySoonDays, certificateCount = 1)

    /**
     * Evaluates a parsed PEM/Base64 certificate or chain (first leaf selected
     * when multiple certificates are present).
     */
    fun evaluatePem(
        pem: String,
        nowMs: Long = System.currentTimeMillis(),
        expirySoonDays: Int = EXPIRING_SOON_DAYS,
    ): CertExpiryResult {
        if (pem.isBlank()) return unknown()
        val infos = runCatching {
            TlsCertificates.parseCustomCaPem(pem).map(TlsCertificates::certificateInfo)
        }.getOrNull() ?: return unparseable()
        return evaluateLeafInfo(infos, nowMs, expirySoonDays)
    }

    /** Evaluates raw DER certificate bytes (or a DER bundle). */
    fun evaluateDer(
        bytes: ByteArray,
        nowMs: Long = System.currentTimeMillis(),
        expirySoonDays: Int = EXPIRING_SOON_DAYS,
    ): CertExpiryResult {
        if (bytes.isEmpty()) return unknown()
        val infos = runCatching {
            TlsCertificates.parseCertificates(bytes).map(TlsCertificates::certificateInfo)
        }.getOrNull() ?: return unparseable()
        return evaluateLeafInfo(infos, nowMs, expirySoonDays)
    }

    /** Evaluates a bare Base64-encoded DER certificate or chain. */
    fun evaluateBase64(
        base64: String,
        nowMs: Long = System.currentTimeMillis(),
        expirySoonDays: Int = EXPIRING_SOON_DAYS,
    ): CertExpiryResult = evaluatePem(base64, nowMs, expirySoonDays)

    /**
     * Evaluates a stored custom CA PEM bundle (PEM/Base64 DER; multiple CAs
     * allowed) using the earliest-expiring certificate so an expiring CA is
     * always warned about.
     */
    fun evaluateCustomCaPem(
        pem: String?,
        nowMs: Long = System.currentTimeMillis(),
        expirySoonDays: Int = EXPIRING_SOON_DAYS,
    ): CertExpiryResult {
        if (pem.isNullOrBlank()) return unknown()
        val infos = runCatching {
            TlsCertificates.customCaInfo(pem)
        }.getOrNull() ?: return unparseable()
        return evaluateCustomCaInfo(infos, nowMs, expirySoonDays)
    }

    /** Earliest-expiry evaluation for an already-parsed CA metadata list. */
    fun evaluateCustomCaInfo(
        infos: List<CertificateInfo>?,
        nowMs: Long = System.currentTimeMillis(),
        expirySoonDays: Int = EXPIRING_SOON_DAYS,
    ): CertExpiryResult {
        if (infos.isNullOrEmpty()) return unknown()
        val earliest = infos.minByOrNull { it.notAfterEpochMs } ?: return unknown()
        return evaluateInfo(earliest, nowMs, expirySoonDays, certificateCount = infos.size)
    }

    /**
     * Leaf-selection evaluation for a client certificate chain: the end-entity
     * certificate (the one whose subject is not another certificate's issuer)
     * determines expiry, falling back to the first certificate for degenerate
     * chains.
     */
    fun evaluateLeafInfo(
        infos: List<CertificateInfo>?,
        nowMs: Long = System.currentTimeMillis(),
        expirySoonDays: Int = EXPIRING_SOON_DAYS,
    ): CertExpiryResult {
        if (infos.isNullOrEmpty()) return unknown()
        val leaf = selectLeafInfo(infos) ?: return unknown()
        return evaluateInfo(leaf, nowMs, expirySoonDays, certificateCount = infos.size)
    }

    /** Selects the end-entity leaf from parsed certificate metadata, if any. */
    fun selectLeafInfo(infos: List<CertificateInfo>): CertificateInfo? {
        if (infos.isEmpty()) return null
        if (infos.size == 1) return infos.single()
        val issuerOfOther = BooleanArray(infos.size) { index ->
            val subject = infos[index].subject
            infos.indices.any { other ->
                other != index && infos[other].issuer == subject
            }
        }
        return infos.indices.firstOrNull { !issuerOfOther[it] }?.let(infos::get) ?: infos.first()
    }

    /** Safe expiry evaluation for a PKCS#12 client certificate. */
    fun evaluateClientP12(
        base64: String?,
        password: String,
        nowMs: Long = System.currentTimeMillis(),
        expirySoonDays: Int = EXPIRING_SOON_DAYS,
    ): CertExpiryResult {
        if (base64.isNullOrBlank()) return unknown()
        val infos = runCatching {
            TlsCertificates.clientCertificateInfo(base64, password)
        }.getOrNull() ?: return unparseable()
        return evaluateLeafInfo(infos, nowMs, expirySoonDays)
    }

    /**
     * A pinned server certificate stores only its SHA-256 fingerprint, so its
     * expiry is not available without the certificate bytes. Always reports
     * [CertExpiryStatus.UNKNOWN] (and therefore no expiry warning).
     */
    @Suppress("UNUSED_PARAMETER")
    fun evaluatePinnedCertificate(
        pinnedSha256: String?,
        nowMs: Long = System.currentTimeMillis(),
        expirySoonDays: Int = EXPIRING_SOON_DAYS,
    ): CertExpiryResult = unknown()

    /**
     * User-facing rotation warning for expired/expiring certificates, or null
     * for OK/unknown/unparseable states. Informational only: saving is not
     * blocked and rotation remains a manual import/replace/remove flow.
     */
    fun warningMessage(result: CertExpiryResult, label: String): String? = when (result.status) {
        CertExpiryStatus.EXPIRED -> {
            val on = result.expiresAtEpochMs?.let { " on ${ServerSettingsUi.formatEpoch(it)}" }.orEmpty()
            "$label expired$on. Import or rotate a new certificate in Server settings."
        }
        CertExpiryStatus.EXPIRING_SOON -> {
            val days = (result.daysRemaining ?: 1).coerceAtLeast(1)
            val unit = if (days == 1) "day" else "days"
            val on = result.expiresAtEpochMs?.let { " (on ${ServerSettingsUi.formatEpoch(it)})" }.orEmpty()
            "$label expires in $days $unit$on. Import or rotate a new certificate in Server settings."
        }
        CertExpiryStatus.OK,
        CertExpiryStatus.UNPARSEABLE,
        CertExpiryStatus.UNKNOWN -> null
    }

    private fun evaluateInfo(
        info: CertificateInfo,
        nowMs: Long,
        expirySoonDays: Int,
        certificateCount: Int,
    ): CertExpiryResult {
        val expiresAt = info.notAfterEpochMs
        if (nowMs >= expiresAt) {
            return CertExpiryResult(
                status = CertExpiryStatus.EXPIRED,
                expiresAtEpochMs = expiresAt,
                daysRemaining = null,
                certificateCount = certificateCount,
                subject = info.subject,
            )
        }
        val remaining = if (nowMs < 0 && expiresAt > Long.MAX_VALUE + nowMs) {
            Long.MAX_VALUE
        } else {
            expiresAt - nowMs
        }
        val thresholdMs = expirySoonDays.coerceIn(0, MAX_THRESHOLD_DAYS).toLong() * MILLIS_PER_DAY
        val days = ceilDays(remaining)
        val status = if (remaining <= thresholdMs) {
            CertExpiryStatus.EXPIRING_SOON
        } else {
            CertExpiryStatus.OK
        }
        return CertExpiryResult(
            status = status,
            expiresAtEpochMs = expiresAt,
            daysRemaining = days,
            certificateCount = certificateCount,
            subject = info.subject,
        )
    }

    private fun ceilDays(remainingMs: Long): Int {
        if (remainingMs <= 0L) return 0
        val days = remainingMs / MILLIS_PER_DAY + if (remainingMs % MILLIS_PER_DAY == 0L) 0L else 1L
        return days.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private fun unknown() = CertExpiryResult(status = CertExpiryStatus.UNKNOWN)

    private fun unparseable() = CertExpiryResult(status = CertExpiryStatus.UNPARSEABLE)
}
