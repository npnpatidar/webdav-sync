package com.webdavsync.sync

/**
 * ARCH-03 Slice A pure transfer-concurrency resolver (analogous to
 * [Bandwidth.resolve], no Android dependencies, no settings/model wiring yet).
 *
 * Semantics:
 * - Worker counts are bounded to [MIN_WORKERS]..[MAX_WORKERS] (1..4).
 *   [clampWorkers] clamps programmatic/defensive values into that range
 *   (non-positive -> 1, values above max -> max), and [resolve] always
 *   returns values in range. Missing/unknown values (`null`) become the
 *   conservative default 1/1.
 * - Global [TransferConcurrencySettings] defaults to 1 upload worker,
 *   1 download worker and [FailurePolicy.CONTINUE] (matching current
 *   sequential behavior).
 * - A [TransferConcurrencyRuleOverride] field that is non-null overrides the
 *   corresponding global field; a null field inherits the global value.
 *   [FailurePolicy] is resolved the same way (null inherits global default
 *   CONTINUE).
 * - Corrupt persisted values are a codec concern (StateCodec in Slice C):
 *   [sanitizePersistedGlobal] returns the conservative default 1 for anything
 *   null/invalid, and [sanitizePersistedOverride] returns null (inherit) for
 *   anything null/invalid, mirroring the Bandwidth/StateCodec precedent.
 *   The resolver still clamps any in-memory value defensively and never
 *   returns an out-of-range count.
 * - Validation helpers return user-safe error strings; summaries/formatting
 *   are pure and deterministic for UI reuse later.
 */
enum class FailurePolicy {
    CONTINUE,
    FAIL_FAST;

    val label: String
        get() = when (this) {
            CONTINUE -> "Continue on failure"
            FAIL_FAST -> "Fail fast"
        }
}

data class TransferConcurrencySettings(
    val uploadWorkers: Int = TransferConcurrency.DEFAULT_WORKERS,
    val downloadWorkers: Int = TransferConcurrency.DEFAULT_WORKERS,
    val failurePolicy: FailurePolicy = FailurePolicy.CONTINUE,
)

/** Per-rule overrides; null fields inherit the global setting. */
data class TransferConcurrencyRuleOverride(
    val uploadWorkers: Int? = null,
    val downloadWorkers: Int? = null,
    val failurePolicy: FailurePolicy? = null,
)

data class EffectiveTransferConcurrency(
    val uploadWorkers: Int = TransferConcurrency.DEFAULT_WORKERS,
    val downloadWorkers: Int = TransferConcurrency.DEFAULT_WORKERS,
    val failurePolicy: FailurePolicy = FailurePolicy.CONTINUE,
) {
    val isSequential: Boolean
        get() = uploadWorkers == 1 && downloadWorkers == 1

    val isDefault: Boolean
        get() = uploadWorkers == TransferConcurrency.DEFAULT_WORKERS &&
            downloadWorkers == TransferConcurrency.DEFAULT_WORKERS &&
            failurePolicy == FailurePolicy.CONTINUE
}

object TransferConcurrency {
    const val MIN_WORKERS = 1
    const val MAX_WORKERS = 4
    const val DEFAULT_WORKERS = 1
    val DEFAULT_FAILURE_POLICY: FailurePolicy = FailurePolicy.CONTINUE
    val WORKER_RANGE = MIN_WORKERS..MAX_WORKERS

    fun isValidWorkers(value: Int): Boolean = value in WORKER_RANGE

    /** Clamps any Int into 1..4 (non-positive -> 1, too large -> 4). */
    fun clampWorkers(value: Int): Int = value.coerceIn(MIN_WORKERS, MAX_WORKERS)

    /** Null/unknown values conservatively resolve to 1; others clamp to 1..4. */
    fun normalizeWorkers(value: Int?): Int =
        if (value == null) DEFAULT_WORKERS else clampWorkers(value)

    /** Future StateCodec normalization for corrupt persisted global values -> 1. */
    fun sanitizePersistedGlobal(value: Int?): Int =
        value?.takeIf(::isValidWorkers) ?: DEFAULT_WORKERS

    /** Future StateCodec normalization for corrupt persisted rule overrides -> inherit. */
    fun sanitizePersistedOverride(value: Int?): Int? =
        value?.takeIf(::isValidWorkers)

    fun resolve(
        rule: TransferConcurrencyRuleOverride?,
        settings: TransferConcurrencySettings,
    ): EffectiveTransferConcurrency = EffectiveTransferConcurrency(
        uploadWorkers = normalizeWorkers(rule?.uploadWorkers ?: settings.uploadWorkers),
        downloadWorkers = normalizeWorkers(rule?.downloadWorkers ?: settings.downloadWorkers),
        failurePolicy = rule?.failurePolicy ?: settings.failurePolicy ?: DEFAULT_FAILURE_POLICY,
    )

    fun validateSettings(settings: TransferConcurrencySettings): List<String> = buildList {
        if (!isValidWorkers(settings.uploadWorkers)) {
            add("Upload workers must be $MIN_WORKERS–$MAX_WORKERS.")
        }
        if (!isValidWorkers(settings.downloadWorkers)) {
            add("Download workers must be $MIN_WORKERS–$MAX_WORKERS.")
        }
    }

    fun validateRuleOverride(rule: TransferConcurrencyRuleOverride): List<String> = buildList {
        val u = rule.uploadWorkers
        if (u != null && !isValidWorkers(u)) {
            add("Rule upload worker override must be $MIN_WORKERS–$MAX_WORKERS.")
        }
        val d = rule.downloadWorkers
        if (d != null && !isValidWorkers(d)) {
            add("Rule download worker override must be $MIN_WORKERS–$MAX_WORKERS.")
        }
    }

    fun isValidSettings(settings: TransferConcurrencySettings): Boolean =
        validateSettings(settings).isEmpty()

    fun isValidRuleOverride(rule: TransferConcurrencyRuleOverride): Boolean =
        validateRuleOverride(rule).isEmpty()

    fun formatWorkers(workers: Int?): String = when {
        workers == null -> "Inherit"
        normalizeWorkers(workers) == 1 -> "1 worker"
        else -> "${normalizeWorkers(workers)} workers"
    }

    fun summary(effective: EffectiveTransferConcurrency): String =
        "Upload ${formatWorkers(effective.uploadWorkers)} · " +
            "Download ${formatWorkers(effective.downloadWorkers)} · " +
            effective.failurePolicy.label

    fun summary(rule: TransferConcurrencyRuleOverride?, settings: TransferConcurrencySettings): String =
        summary(resolve(rule, settings))

    fun ruleSummary(
        rule: TransferConcurrencyRuleOverride?,
        settings: TransferConcurrencySettings,
    ): String = summary(rule, settings)
}
