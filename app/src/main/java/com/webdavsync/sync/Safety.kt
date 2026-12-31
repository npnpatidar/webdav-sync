package com.webdavsync.sync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import com.webdavsync.data.MediaStoreSource
import com.webdavsync.data.SyncedFileRecord
import java.security.MessageDigest
import java.util.Locale

/** Why a rule run was allowed or blocked by SYNC-11/SYNC-15 safety checks. */
enum class SafetyReason {
    ALLOWED,
    /** Target is blank/the root itself ("", ".", "./", "/"): never delete the root. */
    ROOT_PROTECTED,
    /** Target contains traversal/control/absolute/duplicate-separator/unsafe segments. */
    UNSAFE_PATH,
    /** One side has 0 visible items while the other side/tracked records are non-empty. */
    EMPTY_SIDE,
    /** Planned destructive operations exceed the absolute per-run count limit. */
    MASS_DELETE_COUNT,
    /** Planned destructive operations exceed the percentage limit past the floor. */
    MASS_DELETE_PERCENT,
    /** A one-shot approval was supplied but is stale, for another rule or another plan. */
    APPROVAL_MISMATCH,
    /** A one-shot approval was supplied again after it was already consumed by a run. */
    APPROVAL_REPLAY,
}

/** Non-confirmable local/remote listing path/root safety failure before planning. */
class SafetyPathException(
    val reason: SafetyReason,
    val detail: String,
) : java.io.IOException(detail)

/** Kind of destructive operation counted/fingerprinted by the safety brake. */
enum class SafetyDirection {
    LOCAL_DELETE,
    REMOTE_DELETE,
    REPLACE_LOCAL,
    REPLACE_REMOTE,
    EXPIRY_LOCAL,
}

/**
 * One destructive target relative to the rule root. [relativePath] must pass
 * [SafetyPaths.validateRelativePath]; it is validated before any mutation.
 */
data class SafetyTarget(val relativePath: String, val direction: SafetyDirection)

/**
 * One-shot user approval for an exact destructive plan (never persisted).
 * It authorizes only [ruleId] + [fingerprint] + [nonce] until
 * [expiresAtEpochMs] (inclusive), with a bounded lifetime (at most
 * [MAX_TTL_MS]). [nonce] is freshly generated for every user confirmation so
 * one approval can be tracked as consumed by [SafetyApprovalRegistry].
 *
 * Limitation: the consumed registry is process-local (in memory). WorkManager
 * retries reuse the same input Data, so within one process a replay is blocked
 * as [SafetyReason.APPROVAL_REPLAY]; after a process restart the registry is
 * empty again, but the short TTL bound still limits the approval lifetime.
 */
data class SafetyApproval(
    val ruleId: String,
    val fingerprint: String,
    val expiresAtEpochMs: Long,
    val nonce: String,
) {
    companion object {
        const val DEFAULT_TTL_MS: Long = 5L * 60L * 1000L
        /** Hard upper bound for any approval lifetime; longer/forged values fail closed. */
        const val MAX_TTL_MS: Long = 5L * 60L * 1000L
        const val MAX_RULE_ID_CHARS: Int = 200
        const val MAX_FINGERPRINT_CHARS: Int = 128
        const val MAX_NONCE_CHARS: Int = 128

        /**
         * Strict parser/bounds check for approval values from worker input or
         * another untrusted boundary. Rejects blank/missing nonce, oversized
         * fields, expired approvals and lifetimes above [MAX_TTL_MS].
         */
        fun parse(
            ruleId: String?,
            fingerprint: String?,
            expiresAtEpochMs: Long,
            nonce: String?,
            nowMs: Long,
        ): SafetyApproval? {
            val rule = ruleId?.trim().orEmpty()
            val fp = fingerprint?.trim().orEmpty()
            val n = nonce?.trim().orEmpty()
            if (rule.isEmpty() || rule.length > MAX_RULE_ID_CHARS) return null
            if (fp.isEmpty() || fp.length > MAX_FINGERPRINT_CHARS) return null
            if (n.isEmpty() || n.length > MAX_NONCE_CHARS) return null
            if (nowMs < 0L || expiresAtEpochMs <= 0L || expiresAtEpochMs <= nowMs) return null
            if (expiresAtEpochMs - nowMs > MAX_TTL_MS) return null
            return SafetyApproval(rule, fp, expiresAtEpochMs, n)
        }
    }
}

/**
 * Process-local, bounded, synchronized registry of consumed one-shot approvals.
 * Expired entries are purged before every operation; the oldest entry is
 * evicted when the registry reaches [MAX_ENTRIES]. Consumption is only for the
 * exact approval (rule, plan fingerprint, expiry and nonce).
 */
object SafetyApprovalRegistry {
    private const val MAX_ENTRIES = 128
    private val consumed = LinkedHashMap<String, Long>()

    private fun key(approval: SafetyApproval): String =
        "${approval.ruleId}\u0000${approval.fingerprint}\u0000${approval.expiresAtEpochMs}\u0000${approval.nonce}"

    @Synchronized
    fun isConsumed(approval: SafetyApproval, nowMs: Long): Boolean {
        purgeLocked(nowMs)
        return consumed.containsKey(key(approval))
    }

    /** Atomically marks [approval] consumed; false when it was already used. */
    @Synchronized
    fun consume(approval: SafetyApproval, nowMs: Long): Boolean {
        purgeLocked(nowMs)
        val k = key(approval)
        if (consumed.containsKey(k)) return false
        while (consumed.size >= MAX_ENTRIES) {
            val oldest = consumed.entries.iterator()
            if (!oldest.hasNext()) break
            oldest.next()
            oldest.remove()
        }
        consumed[k] = approval.expiresAtEpochMs
        return true
    }

    private fun purgeLocked(nowMs: Long) {
        val it = consumed.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (entry.value <= nowMs) it.remove()
        }
    }
}

/** Structured result of [SafetyBrake.evaluate]. */
data class SafetyDecision(
    val allowed: Boolean,
    val reason: SafetyReason,
    /** All destructive operations counted (deletes/trash moves/replacements/expiry). */
    val deleteCount: Int,
    /** max(localVisible, remoteVisible, tracked, 1): documented stable percentage denominator. */
    val totalCount: Int,
    val percent: Double,
    val maxPercent: Int,
    val maxCount: Int,
    val minCountForPercent: Int,
    /** Stable SHA-256 hex of sorted direction+path targets. */
    val fingerprint: String,
    val message: String,
    /** Machine-readable anomaly summary for logs when blocked (null when allowed). */
    val anomaly: String? = null,
    val approvedByOptOut: Boolean = false,
    val approvedByOneShot: Boolean = false,
    val unsafePaths: List<SafetyTarget> = emptyList(),
)

/** Bounds/defaults/validation for SYNC-11 safety settings (pure, shared by codec/UI/engine). */
object SafetyLimits {
    const val DEFAULT_MAX_PERCENT = 25
    const val DEFAULT_MAX_COUNT = 50
    const val DEFAULT_MIN_COUNT_FOR_PERCENT = 5
    const val MAX_PERCENT = 100
    const val MAX_COUNT = 10_000
    const val MAX_MIN_COUNT = 10_000

    fun isValidPercent(value: Int?): Boolean = value != null && value in 1..MAX_PERCENT
    fun isValidCount(value: Int?): Boolean = value != null && value in 1..MAX_COUNT
    fun isValidMinCount(value: Int?): Boolean = value != null && value in 1..MAX_MIN_COUNT

    /** Corrupt/out-of-range persisted/app values fail closed to safe defaults. */
    fun normalizePercent(value: Int?): Int = value?.takeIf(::isValidPercent) ?: DEFAULT_MAX_PERCENT
    fun normalizeCount(value: Int?): Int = value?.takeIf(::isValidCount) ?: DEFAULT_MAX_COUNT
    fun normalizeMinCount(value: Int?): Int =
        value?.takeIf(::isValidMinCount) ?: DEFAULT_MIN_COUNT_FOR_PERCENT

    fun effectiveMaxPercent(rule: FolderRule, settings: AppSettings): Int =
        rule.massDeleteMaxPercent?.takeIf(::isValidPercent)
            ?: normalizePercent(settings.massDeleteMaxPercent)

    fun effectiveMaxCount(rule: FolderRule, settings: AppSettings): Int =
        rule.massDeleteMaxCount?.takeIf(::isValidCount)
            ?: normalizeCount(settings.massDeleteMaxCount)

    fun effectiveMinCount(settings: AppSettings): Int =
        normalizeMinCount(settings.massDeleteMinCountForPercent)

    /** Human-readable validation errors for persisted/programmatic settings. */
    fun validate(settings: AppSettings): List<String> = buildList {
        if (!isValidPercent(settings.massDeleteMaxPercent)) {
            add("Mass-delete max percent must be 1–$MAX_PERCENT.")
        }
        if (!isValidCount(settings.massDeleteMaxCount)) {
            add("Mass-delete max count must be 1–$MAX_COUNT.")
        }
        if (!isValidMinCount(settings.massDeleteMinCountForPercent)) {
            add("Mass-delete percent floor must be 1–$MAX_MIN_COUNT.")
        }
    }

    /** Human-readable validation errors for per-rule overrides (null = use global). */
    fun validateRule(rule: FolderRule): List<String> = buildList {
        val p = rule.massDeleteMaxPercent
        if (p != null && !isValidPercent(p)) add("Rule mass-delete max percent override must be 1–$MAX_PERCENT.")
        val c = rule.massDeleteMaxCount
        if (c != null && !isValidCount(c)) add("Rule mass-delete max count override must be 1–$MAX_COUNT.")
    }
}

/** Pure SYNC-15 path/root safety helpers (never delete the root or escape the rule root). */
object SafetyPaths {
    fun isRootForm(path: String): Boolean =
        path.isEmpty() || path.isBlank() || path == "." || path == "./" || path == "/"

    /**
     * True for one safe path segment. Legal Android/server filename edge cases
     * are preserved (leading/trailing spaces or dots, Unicode, colon, percent,
     * internal spaces); only genuinely unsafe names are rejected: empty/blank,
     * `.`/`..`, separators (`/` or `\` for Windows-server safety), NUL and
     * ISO control characters.
     */
    fun isSafeSegment(name: String): Boolean {
        if (name.isEmpty() || name.isBlank()) return false
        if (name == "." || name == "..") return false
        if (name.any { it == '/' || it == '\\' || it == '\u0000' || it.isISOControl() }) return false
        return true
    }

    /**
     * Validates a logical relative path used in a destructive target:
     * - blank/root forms ("", ".", "./", "/") => ROOT_PROTECTED
     * - leading/trailing slash, duplicate separators, backslash, "."/".."
     *   segments, NUL/control characters => UNSAFE_PATH
     * - otherwise null (safe). Leading/trailing spaces or dots, Unicode,
     *   colon, percent and internal spaces are legal names and allowed.
     */
    fun validateRelativePath(path: String): SafetyReason? {
        if (isRootForm(path)) return SafetyReason.ROOT_PROTECTED
        if (path.any { it == '\u0000' || it.isISOControl() }) return SafetyReason.UNSAFE_PATH
        if (path.startsWith("/") || path.endsWith("/")) return SafetyReason.UNSAFE_PATH
        if (path.contains("//") || path.contains('\\')) return SafetyReason.UNSAFE_PATH
        val segments = path.split('/')
        if (segments.any { !isSafeSegment(it) }) return SafetyReason.UNSAFE_PATH
        return null
    }

    fun isSafeRelativePath(path: String): Boolean = validateRelativePath(path) == null

    /**
     * Full wire path for a destructive remote operation must be a safe relative
     * path below [remoteRoot] (or a safe relative path at account root when the
     * rule root is empty) and must never equal the rule root itself.
     */
    fun validateRemoteTarget(remoteRoot: String, fullPath: String): SafetyReason? {
        validateRelativePath(fullPath)?.let { return it }
        val root = WebDavPaths.normalizeRemotePath(remoteRoot)
        if (root.isEmpty()) return null
        if (fullPath == root || !fullPath.startsWith("$root/")) return SafetyReason.UNSAFE_PATH
        return null
    }

    fun isSafeRemoteTarget(remoteRoot: String, fullPath: String): Boolean =
        validateRemoteTarget(remoteRoot, fullPath) == null

    /** True for a SAF tree root URI (no /document/ or document id equals tree id). */
    fun isRootOrTreeUri(uri: String): Boolean {
        if (uri.isBlank()) return true
        // AUTO-09: MediaStore virtual roots/folders and non-file media URIs can
        // never be deleted as documents; only a concrete media file URI
        // content://media/external/{images|videos}/media/<id> is deletable.
        if (MediaStoreUris.isMediaUri(uri)) return !MediaStoreUris.isMediaFileUri(uri)
        val marker = "/tree/"
        val idx = uri.indexOf(marker)
        if (idx < 0) return false
        val rest = uri.substring(idx + marker.length)
            .substringBefore('?')
            .substringBefore('#')
        val docMarker = "/document/"
        val docIdx = rest.indexOf(docMarker)
        if (docIdx < 0) return true
        val rawTree = rest.substring(0, docIdx)
        val rawDoc = rest.substring(docIdx + docMarker.length).substringBefore('/')
        fun decode(raw: String): String = runCatching {
            java.net.URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")
        }.getOrDefault(raw)
        val tree = decode(rawTree)
        val doc = decode(rawDoc)
        return tree.isBlank() || doc.isBlank() || doc == tree
    }

    /**
     * Best-effort basename derived from a SAF document URI's decoded document
     * id (the last `/` segment). Used only as a fallback when a provider omits
     * a display name; callers that need exact-name verification fail closed
     * when this cannot prove the expected name.
     */
    fun documentBaseName(uri: String): String? {
        if (uri.isBlank()) return null
        val docId = EngineRules.docIdOf(uri)
        if (docId.isBlank()) return null
        return docId.substringAfterLast('/').takeIf { it.isNotBlank() }
    }

    /**
     * Fail-closed guard used by SafLocalFs.delete/moveLocalToTrash before
     * touching a document. A null display name is resolved via the document id
     * basename when possible; if neither yields a nonblank safe segment the
     * target is rejected.
     */
    fun isSafeLocalDeleteUri(uri: String, name: String?): Boolean {
        if (isRootOrTreeUri(uri)) return false
        if (MediaStoreUris.isMediaFileUri(uri)) {
            // Media file display names must be explicitly present and safe;
            // the numeric MediaStore id is not a filename.
            return name != null && name.isNotBlank() && isSafeSegment(name)
        }
        val effectiveName = name ?: documentBaseName(uri) ?: return false
        if (effectiveName.isBlank() || !isSafeSegment(effectiveName)) return false
        return true
    }

    /**
     * True when [childUri] is a resolved descendant document under [rootUri]
     * (never the root itself). Opaque providers can only be checked by
     * authority + distinct document id.
     */
    fun isDescendantDocument(rootUri: String, childUri: String): Boolean {
        if (rootUri.isBlank() || childUri.isBlank() || rootUri == childUri) return false
        // AUTO-09: MediaStore file URIs are descendants of a matching
        // MediaStore source root sentinel (photos/videos/both) and are never
        // descendants of a virtual folder or a different collection.
        if (MediaStoreUris.isMediaFileUri(childUri)) {
            val source = MediaStoreSource.fromTreeUri(rootUri) ?: return false
            val isVideo = MediaStoreUris.isVideoFileUri(childUri) ?: return false
            return if (isVideo) source.includesVideos else source.includesImages
        }
        if (MediaStoreUris.isMediaUri(rootUri) || MediaStoreUris.isMediaUri(childUri)) return false
        val rootDoc = EngineRules.docIdOf(rootUri)
        val childDoc = EngineRules.docIdOf(childUri)
        if (childDoc.isEmpty() || childDoc == rootDoc) return false
        if (rootDoc.contains(':') || rootDoc.contains('/')) {
            if (!childDoc.startsWith("$rootDoc/")) return false
            val suffix = childDoc.removePrefix("$rootDoc/")
            if (suffix.isEmpty() || suffix.split('/').any { it.isEmpty() || it == "." || it == ".." }) {
                return false
            }
            return true
        }
        val rootAuth = runCatching { java.net.URI(rootUri).authority }.getOrNull().orEmpty()
        val childAuth = runCatching { java.net.URI(childUri).authority }.getOrNull().orEmpty()
        return rootAuth == childAuth
    }
}

/** Pure SYNC-11 mass-delete/mass-change safety brake evaluation. */
object SafetyBrake {

    fun fingerprint(targets: List<SafetyTarget>): String {
        val canonical = targets
            .map { "${it.direction.name}\u0000${it.relativePath}" }
            .sorted()
            .joinToString("\n")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
        return ContentHash.hex(digest)
    }

    fun formatPercent(percent: Double): String {
        val rounded = String.format(Locale.US, "%.1f", percent).removeSuffix(".0")
        return "$rounded%"
    }

    fun evaluate(
        rule: FolderRule,
        settings: AppSettings,
        localVisibleCount: Int,
        remoteVisibleCount: Int,
        trackedCount: Int,
        targets: List<SafetyTarget>,
        approval: SafetyApproval? = null,
        nowMs: Long = 0L,
        approvalAlreadyConsumed: Boolean = false,
    ): SafetyDecision {
        val maxPercent = SafetyLimits.effectiveMaxPercent(rule, settings)
        val maxCount = SafetyLimits.effectiveMaxCount(rule, settings)
        val minCount = SafetyLimits.effectiveMinCount(settings)
        val deleteCount = targets.size
        val totalCount = maxOf(localVisibleCount, remoteVisibleCount, trackedCount, 1)
        val percent = deleteCount * 100.0 / totalCount
        val fp = fingerprint(targets)
        val local = localVisibleCount.coerceAtLeast(0)
        val remote = remoteVisibleCount.coerceAtLeast(0)
        val tracked = trackedCount.coerceAtLeast(0)
        val countSummary = "$deleteCount deletion${if (deleteCount == 1) "" else "s"} " +
            "(${formatPercent(percent)} of $totalCount items)"

        fun blocked(
            reason: SafetyReason,
            detail: String,
            unsafe: List<SafetyTarget> = emptyList(),
        ) = SafetyDecision(
            allowed = false,
            reason = reason,
            deleteCount = deleteCount,
            totalCount = totalCount,
            percent = percent,
            maxPercent = maxPercent,
            maxCount = maxCount,
            minCountForPercent = minCount,
            fingerprint = fp,
            message = "Sync blocked by safety brake: $countSummary — $detail",
            anomaly = "${reason.name}: deleteCount=$deleteCount totalCount=$totalCount " +
                "percent=${formatPercent(percent)} maxPercent=$maxPercent maxCount=$maxCount " +
                "minCountForPercent=$minCount local=$local remote=$remote tracked=$tracked " +
                "fingerprint=${fp.take(16)}",
            unsafePaths = unsafe,
        )

        // Path/root safety can never be bypassed by opt-out or one-shot approval.
        val unsafeTargets = targets.filter { SafetyPaths.validateRelativePath(it.relativePath) != null }
        if (unsafeTargets.isNotEmpty()) {
            val first = unsafeTargets.first()
            val issue = SafetyPaths.validateRelativePath(first.relativePath) ?: SafetyReason.UNSAFE_PATH
            val reason = if (issue == SafetyReason.ROOT_PROTECTED) {
                SafetyReason.ROOT_PROTECTED
            } else {
                SafetyReason.UNSAFE_PATH
            }
            val detail = if (reason == SafetyReason.ROOT_PROTECTED) {
                "refusing to delete/move the root or a blank/root target (${first.direction.name})"
            } else {
                "unsafe deletion target rejected (${first.direction.name}); path traversal/absolute/control/separator violation"
            }
            return blocked(reason, detail, unsafeTargets)
        }

        val emptySide = deleteCount > 0 && (
            (local == 0 && (remote > 0 || tracked > 0)) ||
                (remote == 0 && (local > 0 || tracked > 0))
            )
        val countExceeded = deleteCount > maxCount
        val percentExceeded = deleteCount >= minCount && percent > maxPercent
        val brakeReason: SafetyReason? = when {
            emptySide -> SafetyReason.EMPTY_SIDE
            countExceeded -> SafetyReason.MASS_DELETE_COUNT
            percentExceeded -> SafetyReason.MASS_DELETE_PERCENT
            else -> null
        }
        if (brakeReason == null) {
            return SafetyDecision(
                allowed = true,
                reason = SafetyReason.ALLOWED,
                deleteCount = deleteCount,
                totalCount = totalCount,
                percent = percent,
                maxPercent = maxPercent,
                maxCount = maxCount,
                minCountForPercent = minCount,
                fingerprint = fp,
                message = "Safety check passed: $countSummary",
            )
        }
        val detail = when (brakeReason) {
            SafetyReason.EMPTY_SIDE ->
                "empty-side guard triggered (local=$local, remote=$remote, tracked=$tracked); " +
                    "one side is empty while files/records exist"
            SafetyReason.MASS_DELETE_COUNT ->
                "exceeds the per-run limit of $maxCount destructive operation${if (maxCount == 1) "" else "s"}"
            SafetyReason.MASS_DELETE_PERCENT ->
                "exceeds the ${formatPercent(maxPercent.toDouble())} limit " +
                    "(floor $minCount operations; $deleteCount planned)"
            else -> "blocked"
        }

        if (rule.allowMassDeletes) {
            return SafetyDecision(
                allowed = true,
                reason = SafetyReason.ALLOWED,
                deleteCount = deleteCount,
                totalCount = totalCount,
                percent = percent,
                maxPercent = maxPercent,
                maxCount = maxCount,
                minCountForPercent = minCount,
                fingerprint = fp,
                message = "Safety brake bypassed by per-rule 'Allow mass deletes' opt-in: $countSummary",
                approvedByOptOut = true,
            )
        }

        if (approval != null) {
            val nonceValid = approval.nonce.isNotBlank() &&
                approval.nonce.length <= SafetyApproval.MAX_NONCE_CHARS
            val ruleIdValid = approval.ruleId.isNotBlank() &&
                approval.ruleId.length <= SafetyApproval.MAX_RULE_ID_CHARS
            val fingerprintValid = approval.fingerprint == fp &&
                approval.fingerprint.length <= SafetyApproval.MAX_FINGERPRINT_CHARS
            val ttlValid = approval.expiresAtEpochMs > 0L &&
                approval.expiresAtEpochMs >= nowMs &&
                approval.expiresAtEpochMs - nowMs <= SafetyApproval.MAX_TTL_MS
            val matches = ruleIdValid && approval.ruleId == rule.id &&
                nonceValid && fingerprintValid && ttlValid
            if (matches) {
                if (approvalAlreadyConsumed) {
                    return blocked(
                        SafetyReason.APPROVAL_REPLAY,
                        "one-shot approval was already used (replay blocked); $detail",
                    )
                }
                return SafetyDecision(
                    allowed = true,
                    reason = SafetyReason.ALLOWED,
                    deleteCount = deleteCount,
                    totalCount = totalCount,
                    percent = percent,
                    maxPercent = maxPercent,
                    maxCount = maxCount,
                    minCountForPercent = minCount,
                    fingerprint = fp,
                    message = "Safety brake bypassed by one-shot approval for this exact plan: $countSummary",
                    approvedByOneShot = true,
                )
            }
            val mismatch = when {
                !ruleIdValid || approval.ruleId != rule.id -> "approval is for another rule"
                !nonceValid -> "approval is missing or has an invalid nonce"
                approval.expiresAtEpochMs <= 0L || approval.expiresAtEpochMs < nowMs ->
                    "approval has expired"
                approval.expiresAtEpochMs - nowMs > SafetyApproval.MAX_TTL_MS ->
                    "approval lifetime is out of bounds"
                else -> "deletion plan changed since approval (fingerprint mismatch)"
            }
            return blocked(
                SafetyReason.APPROVAL_MISMATCH,
                "$mismatch; $detail",
            )
        }

        return blocked(brakeReason, detail)
    }

    /**
     * Pure expiry-delete precomputation for the safety brake: returns targets
     * that [SyncEngine.applyExpiry] would actually delete under the same
     * strict unchanged/remote-confirmed/other-rule checks. Run before any
     * mutation so expiry deletions count toward the per-run brake.
     *
     * Callers must pass the exact same [nowMs] cutoff and state/rules snapshot
     * (including [otherRuleBlocked]) that execution uses later in the run, so
     * records crossing the delete-after age boundary during transfers or
     * other-rule edits mid-run can never become extra unapproved deletions.
     */
    fun plannedExpiryTargets(
        rule: FolderRule,
        records: List<SyncedFileRecord>,
        localSizesByPath: Map<String, Pair<Long, Long>>,
        remoteSizesByPath: Map<String, Long>,
        filteredOutPaths: Set<String>,
        protectedPaths: Set<String>,
        otherRuleBlocked: (SyncedFileRecord) -> Boolean,
        nowMs: Long,
    ): List<SafetyTarget> {
        if (rule.deleteAfterDays <= 0) return emptyList()
        return records.asSequence()
            .filter { it.ruleId == rule.id && !it.tombstone }
            .filter { it.relativePath !in filteredOutPaths && it.relativePath !in protectedPaths }
            .filter { SyncConstraints.isExpired(it.syncedAtEpochMs, rule.deleteAfterDays, nowMs) }
            .filter { rec ->
                // Corrupt/root traversal targets are included even when local
                // metadata cannot match, so the brake blocks the run with an
                // anomaly before any mutation rather than silently skipping.
                if (SafetyPaths.validateRelativePath(rec.relativePath) != null) {
                    return@filter true
                }
                val local = localSizesByPath[rec.relativePath]
                val localUnchanged = local != null &&
                    SyncConstraints.isUnchanged(rec.localSize, local.first, rec.localModified, local.second)
                SyncConstraints.expiryDecision(
                    remoteListingSize = remoteSizesByPath[rec.relativePath],
                    recordedRemoteSize = rec.remoteSize,
                    protectedThisRun = false,
                    blockedByOtherRule = otherRuleBlocked(rec),
                    localUnchanged = localUnchanged,
                ) == ExpiryDecision.DELETE
            }
            .map { SafetyTarget(it.relativePath, SafetyDirection.EXPIRY_LOCAL) }
            .toList()
    }
}
