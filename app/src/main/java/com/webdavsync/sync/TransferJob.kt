package com.webdavsync.sync

import java.security.MessageDigest
import java.util.Locale

/**
 * ARCH-03 Slice A pure job/graph primitives (no Android, no engine wiring).
 *
 * The planner already returns sorted per-action lists; this model gives those
 * actions an explicit, validated, deterministic representation:
 * `PathKey` (account/root/path/local-identity binding) -> `TransferJob` ->
 * `AtomicJobGroup` (the unit of concurrency and per-path exclusion) ->
 * `JobGraph` (phase-ordered DAG).
 *
 * Safety and trust rules:
 * - No credentials or plaintext secrets are accepted or stored. `PathKey`
 *   binds an opaque profile/account token (use [JobKeys.accountBinding] to
 *   hash an account identity) and a normalized remote root plus validated
 *   relative path. Path validation delegates to [SafetyPaths] rather than
 *   duplicating its edge-case rules.
 * - Untrusted data is validated through structured [JobValidationError]s.
 *   [JobGraphBuilder.build] returns a [Result] whose failure is a
 *   [JobValidationException] carrying the full error list; it never throws
 *   for invalid input shapes. Models expose [AtomicJobGroup.validate] /
 *   [TransferJob.validate] / [JobGraph.validate] for the same structured
 *   checks.
 * - `PhaseGroup` order is fixed and matches the current sequential engine
 *   action loops exactly: uploads, downloads, replaceUploads,
 *   replaceDownloads, deleteRemotes, deleteLocals, conflicts, expiry.
 *   Within each phase paths are sorted deterministically; duplicate paths
 *   (within or across phases) and duplicate dedupe keys are rejected.
 * - Composite operations are represented as a single [AtomicJobGroup] with
 *   an ordered stage list, e.g. conflict keep-both = copy local + upload
 *   conflict copy + verify + restore canonical (backup/temp/verify/promote)+
 *   commit; replace upload = trash + upload + verify + commit; replace
 *   download = backup + temp download + verify + promote + commit. Scheduler
 *   execution holds path locks and stage sequencing for the whole group.
 * - `JobStage` is the per-job lifecycle state machine (distinct from the
 *   executable [StageSpec] steps in a group). Transitions are strictly
 *   validated by [JobStateMachine].
 */
enum class JobPhase(val order: Int) {
    UPLOADS(1),
    DOWNLOADS(2),
    REPLACE_UPLOADS(3),
    REPLACE_DOWNLOADS(4),
    DELETE_REMOTES(5),
    DELETE_LOCALS(6),
    CONFLICTS(7),
    EXPIRY(8),
}

/** Which bounded scheduler worker pool (if any) a job kind uses. */
enum class JobLane {
    UPLOAD,
    DOWNLOAD,
    /** Deletes, conflict keep-both and expiry execute as serial barriers. */
    SERIAL,
}

enum class JobKind(
    val phaseGroup: JobPhase,
    /** Destructive operations must be counted by the engine safety brake. */
    val destructive: Boolean,
    val lane: JobLane,
) {
    UPLOAD(JobPhase.UPLOADS, destructive = false, lane = JobLane.UPLOAD),
    DOWNLOAD(JobPhase.DOWNLOADS, destructive = false, lane = JobLane.DOWNLOAD),
    REPLACE_UPLOAD(JobPhase.REPLACE_UPLOADS, destructive = true, lane = JobLane.UPLOAD),
    REPLACE_DOWNLOAD(JobPhase.REPLACE_DOWNLOADS, destructive = true, lane = JobLane.DOWNLOAD),
    DELETE_REMOTE(JobPhase.DELETE_REMOTES, destructive = true, lane = JobLane.SERIAL),
    DELETE_LOCAL(JobPhase.DELETE_LOCALS, destructive = true, lane = JobLane.SERIAL),
    CONFLICT_COPY(JobPhase.CONFLICTS, destructive = true, lane = JobLane.SERIAL),
    EXPIRE_LOCAL(JobPhase.EXPIRY, destructive = true, lane = JobLane.SERIAL),
}

/**
 * Per-job lifecycle state. Terminal states ([DONE], [FAILED], [SKIPPED],
 * [CANCELLED], [BLOCKED]) have no outgoing transitions.
 */
enum class JobStage {
    DISCOVERED,
    PREFLIGHT,
    READY,
    RUNNING,
    VERIFYING,
    COMMITTING,
    DONE,
    FAILED,
    SKIPPED,
    CANCELLED,
    BLOCKED,
}

/** Pure validated state machine for [JobStage]. */
object JobStateMachine {
    private val allowed: Map<JobStage, Set<JobStage>> = mapOf(
        JobStage.DISCOVERED to setOf(
            JobStage.PREFLIGHT, JobStage.READY, JobStage.SKIPPED,
            JobStage.CANCELLED, JobStage.BLOCKED,
        ),
        JobStage.PREFLIGHT to setOf(
            JobStage.READY, JobStage.FAILED, JobStage.SKIPPED,
            JobStage.CANCELLED, JobStage.BLOCKED,
        ),
        JobStage.READY to setOf(
            JobStage.RUNNING, JobStage.FAILED, JobStage.SKIPPED,
            JobStage.CANCELLED, JobStage.BLOCKED,
        ),
        JobStage.RUNNING to setOf(
            JobStage.VERIFYING, JobStage.COMMITTING, JobStage.DONE,
            JobStage.FAILED, JobStage.CANCELLED,
        ),
        JobStage.VERIFYING to setOf(
            JobStage.COMMITTING, JobStage.DONE, JobStage.FAILED, JobStage.CANCELLED,
        ),
        JobStage.COMMITTING to setOf(
            JobStage.DONE, JobStage.FAILED, JobStage.CANCELLED,
        ),
        JobStage.DONE to emptySet(),
        JobStage.FAILED to emptySet(),
        JobStage.SKIPPED to emptySet(),
        JobStage.CANCELLED to emptySet(),
        JobStage.BLOCKED to emptySet(),
    )

    fun isTerminal(stage: JobStage): Boolean = allowed.getValue(stage).isEmpty()

    fun canTransition(from: JobStage, to: JobStage): Boolean = to in allowed.getValue(from)

    fun nextStages(from: JobStage): Set<JobStage> = allowed.getValue(from)

    /** Returns success with [to] when legal, else failure (no untrusted throw). */
    fun transition(from: JobStage, to: JobStage): Result<JobStage> =
        if (canTransition(from, to)) {
            Result.success(to)
        } else {
            Result.failure(JobTransitionException(from, to))
        }

    /** Throws [JobTransitionException] on an illegal transition. */
    fun requireTransition(from: JobStage, to: JobStage): JobStage =
        transition(from, to).getOrThrow()
}

class JobTransitionException(val from: JobStage, val to: JobStage) :
    IllegalStateException("Illegal job stage transition: $from -> $to")

enum class StageKind {
    PREFLIGHT,
    COPY_LOCAL,
    UPLOAD,
    VERIFY_UPLOAD,
    TRASH_REMOTE,
    BACKUP_LOCAL,
    DOWNLOAD,
    VERIFY_DOWNLOAD,
    PROMOTE_LOCAL,
    TRASH_LOCAL,
    DELETE_LOCAL,
    VERIFY_BASELINE,
    COMMIT,
}

/** One executable stage inside an [AtomicJobGroup]'s ordered stage list. */
data class StageSpec(
    val kind: StageKind,
    val label: String? = null,
)

/** Canonical bounded stage plans per job kind (composite groups stay atomic). */
object JobStages {
    private fun pre() = StageSpec(StageKind.PREFLIGHT)
    private fun commit() = StageSpec(StageKind.COMMIT)

    fun forKind(kind: JobKind): List<StageSpec> = when (kind) {
        JobKind.UPLOAD -> listOf(
            pre(), StageSpec(StageKind.UPLOAD), StageSpec(StageKind.VERIFY_UPLOAD), commit(),
        )
        JobKind.DOWNLOAD -> listOf(
            pre(), StageSpec(StageKind.DOWNLOAD), StageSpec(StageKind.VERIFY_DOWNLOAD), commit(),
        )
        JobKind.REPLACE_UPLOAD -> listOf(
            pre(), StageSpec(StageKind.TRASH_REMOTE), StageSpec(StageKind.UPLOAD),
            StageSpec(StageKind.VERIFY_UPLOAD), commit(),
        )
        JobKind.REPLACE_DOWNLOAD -> listOf(
            pre(), StageSpec(StageKind.BACKUP_LOCAL), StageSpec(StageKind.DOWNLOAD),
            StageSpec(StageKind.VERIFY_DOWNLOAD), StageSpec(StageKind.PROMOTE_LOCAL), commit(),
        )
        JobKind.DELETE_REMOTE -> listOf(
            pre(), StageSpec(StageKind.VERIFY_BASELINE), StageSpec(StageKind.TRASH_REMOTE), commit(),
        )
        JobKind.DELETE_LOCAL -> listOf(
            pre(), StageSpec(StageKind.VERIFY_BASELINE), StageSpec(StageKind.TRASH_LOCAL), commit(),
        )
        // Keep-both conflict: copy local conflict copy, upload it, verify, then
        // backup/download-temp/verify/promote the canonical remote copy, then
        // commit atomically as one group.
        JobKind.CONFLICT_COPY -> listOf(
            pre(), StageSpec(StageKind.COPY_LOCAL), StageSpec(StageKind.UPLOAD),
            StageSpec(StageKind.VERIFY_UPLOAD), StageSpec(StageKind.BACKUP_LOCAL),
            StageSpec(StageKind.DOWNLOAD), StageSpec(StageKind.VERIFY_DOWNLOAD),
            StageSpec(StageKind.PROMOTE_LOCAL), commit(),
        )
        JobKind.EXPIRE_LOCAL -> listOf(
            pre(), StageSpec(StageKind.VERIFY_BASELINE), StageSpec(StageKind.DELETE_LOCAL), commit(),
        )
    }

    fun validate(stages: List<StageSpec>): List<JobValidationError> {
        val errors = mutableListOf<JobValidationError>()
        if (stages.isEmpty()) {
            errors += JobValidationError(
                JobValidationCode.INVALID_STAGE_LIST,
                "stage list must not be empty",
            )
            return errors
        }
        if (stages.size > TransferJobLimits.MAX_STAGES) {
            errors += JobValidationError(
                JobValidationCode.INVALID_STAGE_LIST,
                "stage list exceeds ${TransferJobLimits.MAX_STAGES} stages",
            )
        }
        stages.forEachIndexed { index, stage ->
            val label = stage.label
            if (label != null && (label.isBlank() || !JobPaths.isBoundedText(
                    label, TransferJobLimits.MAX_STAGE_LABEL_CHARS,
                ))
            ) {
                errors += JobValidationError(
                    JobValidationCode.INVALID_STAGE_LABEL,
                    "stage[$index] label is blank or exceeds bounds/control characters",
                )
            }
        }
        val preflights = stages.count { it.kind == StageKind.PREFLIGHT }
        if (preflights != 1 || stages.first().kind != StageKind.PREFLIGHT) {
            errors += JobValidationError(
                JobValidationCode.INVALID_STAGE_LIST,
                "stage list must start with exactly one PREFLIGHT stage",
            )
        }
        val commits = stages.count { it.kind == StageKind.COMMIT }
        if (commits != 1 || stages.last().kind != StageKind.COMMIT) {
            errors += JobValidationError(
                JobValidationCode.INVALID_STAGE_LIST,
                "stage list must end with exactly one COMMIT stage",
            )
        }
        return errors
    }
}

object TransferJobLimits {
    const val MAX_ID_CHARS = 128
    const val MAX_ACCOUNT_TOKEN_CHARS = 128
    const val MAX_PATH_CHARS = 4096
    const val MAX_LOCAL_IDENTITY_CHARS = 4096
    const val MAX_DEDUPE_KEY_CHARS = 128
    const val MAX_STAGES = 16
    const val MAX_STAGE_LABEL_CHARS = 128
    const val MAX_JOBS_PER_GROUP = 8
    const val MAX_PATHS_PER_GROUP = 16
    const val MAX_DEPENDENCIES = 256
    const val MAX_ETAG_CHARS = 512
    const val MAX_HASH_CHARS = 128
}

enum class JobValidationCode {
    INVALID_ACCOUNT_BINDING,
    INVALID_REMOTE_ROOT,
    INVALID_RELATIVE_PATH,
    ROOT_PATH_NOT_ALLOWED,
    PATH_TOO_LONG,
    INVALID_LOCAL_IDENTITY,
    INVALID_GROUP_ID,
    INVALID_JOB_ID,
    INVALID_DEDUPE_KEY,
    INVALID_BASELINE_SIZE,
    INVALID_BASELINE_TIME,
    INVALID_BASELINE_ETAG,
    INVALID_BASELINE_HASH,
    INVALID_STAGE_LIST,
    INVALID_STAGE_LABEL,
    INVALID_PHASE,
    INVALID_GROUP_KIND,
    INVALID_DESTRUCTIVE_FLAG,
    INVALID_JOB_LIST,
    INVALID_PATH_GROUP,
    INVALID_DEPENDENCY,
    SELF_DEPENDENCY,
    EMPTY_GROUP,
    DUPLICATE_PATH,
    DUPLICATE_PATH_KEY,
    DUPLICATE_DEDUPE_KEY,
    DUPLICATE_GROUP_ID,
    DUPLICATE_JOB_ID,
    PHASE_ORDER_VIOLATION,
    MISSING_DEPENDENCY,
    DEPENDENCY_CYCLE,
}

data class JobValidationError(
    val code: JobValidationCode,
    val detail: String,
    val groupId: String? = null,
    val jobId: String? = null,
    val phaseGroup: JobPhase? = null,
    val index: Int? = null,
) {
    fun withContext(
        groupId: String? = this.groupId,
        jobId: String? = this.jobId,
        phaseGroup: JobPhase? = this.phaseGroup,
        index: Int? = this.index,
    ): JobValidationError = copy(
        groupId = groupId, jobId = jobId, phaseGroup = phaseGroup, index = index,
    )
}

class JobValidationException(val errors: List<JobValidationError>) :
    IllegalArgumentException(formatErrors(errors)) {
    val codes: List<JobValidationCode> get() = errors.map { it.code }

    companion object {
        private fun formatErrors(errors: List<JobValidationError>): String {
            val first = errors.firstOrNull() ?: return "Job validation failed"
            val more = if (errors.size > 1) " (+${errors.size - 1} more)" else ""
            return "Job validation failed: ${first.code} ${first.detail}$more"
        }
    }
}

/** Pure path/canonicalization/token helpers (no credentials, bounded lengths). */
object JobPaths {
    private fun isSafeTokenChar(c: Char): Boolean =
        c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '_' || c == '.' || c == ':'

    fun isBoundedText(value: String, maxChars: Int): Boolean =
        value.isNotEmpty() &&
            value.length <= maxChars &&
            value.none { it == '\u0000' || it.isISOControl() }

    fun isValidToken(value: String, maxChars: Int): Boolean =
        value.isNotEmpty() && value.length <= maxChars && value.all(::isSafeTokenChar)

    fun validateAccountToken(value: String): JobValidationError? =
        if (isValidToken(value, TransferJobLimits.MAX_ACCOUNT_TOKEN_CHARS)) {
            null
        } else {
            JobValidationError(
                JobValidationCode.INVALID_ACCOUNT_BINDING,
                "profileAccount must be an opaque token of 1.." +
                    "${TransferJobLimits.MAX_ACCOUNT_TOKEN_CHARS} safe characters (no plaintext credentials)",
            )
        }

    fun validateLocalIdentity(value: String?): JobValidationError? = when {
        value == null -> null
        value.isBlank() || !isBoundedText(value, TransferJobLimits.MAX_LOCAL_IDENTITY_CHARS) ->
            JobValidationError(
                JobValidationCode.INVALID_LOCAL_IDENTITY,
                "localIdentity must be nonblank bounded text without control characters",
            )
        else -> null
    }

    fun validateDedupeKey(value: String?): JobValidationError? = when {
        value == null -> null
        value.isBlank() || !isBoundedText(value, TransferJobLimits.MAX_DEDUPE_KEY_CHARS) ->
            JobValidationError(
                JobValidationCode.INVALID_DEDUPE_KEY,
                "dedupeKey must be nonblank and at most ${TransferJobLimits.MAX_DEDUPE_KEY_CHARS} chars without control characters",
            )
        else -> null
    }

    fun validateId(value: String, group: Boolean): JobValidationError? =
        if (isValidToken(value, TransferJobLimits.MAX_ID_CHARS)) {
            null
        } else {
            JobValidationError(
                if (group) JobValidationCode.INVALID_GROUP_ID else JobValidationCode.INVALID_JOB_ID,
                "${if (group) "group" else "job"} id must be 1..${TransferJobLimits.MAX_ID_CHARS} safe token characters",
            )
        }

    /**
     * Canonicalizes a logical relative path used inside a rule. Paths must
     * already be relative '/'-separated logical names; traversal, absolute
     * forms, duplicate/backslash separators, NUL/control chars and root forms
     * are rejected. Legal Android/server edge names (leading/trailing spaces
     * or dots, Unicode, colon, percent) are preserved and delegated to
     * [SafetyPaths.validateRelativePath].
     */
    fun normalizeRelativePath(raw: String): Result<String> {
        if (raw.length > TransferJobLimits.MAX_PATH_CHARS) {
            return Result.failure(
                JobValidationException(
                    listOf(
                        JobValidationError(
                            JobValidationCode.PATH_TOO_LONG,
                            "relative path exceeds ${TransferJobLimits.MAX_PATH_CHARS} chars",
                        ),
                    ),
                ),
            )
        }
        return when (val reason = SafetyPaths.validateRelativePath(raw)) {
            null -> Result.success(raw)
            SafetyReason.ROOT_PROTECTED -> Result.failure(
                JobValidationException(
                    listOf(
                        JobValidationError(
                            JobValidationCode.ROOT_PATH_NOT_ALLOWED,
                            "relative path must not be blank or a root form",
                        ),
                    ),
                ),
            )
            else -> Result.failure(
                JobValidationException(
                    listOf(
                        JobValidationError(
                            JobValidationCode.INVALID_RELATIVE_PATH,
                            "relative path rejected by path safety (${reason.name})",
                        ),
                    ),
                ),
            )
        }
    }

    /**
     * Canonicalizes a remote rule root: blank becomes "" (account root);
     * surrounding whitespace and leading/trailing '/' are trimmed; traversal,
     * duplicate separators, backslash, control chars and overlong values are
     * rejected (never silently "fixed" by dropping `..` segments).
     */
    fun normalizeRemoteRoot(raw: String): Result<String> {
        val trimmed = raw.trim().trimStart('/').trimEnd('/')
        if (trimmed.isEmpty()) return Result.success("")
        if (trimmed.length > TransferJobLimits.MAX_PATH_CHARS) {
            return Result.failure(
                JobValidationException(
                    listOf(
                        JobValidationError(
                            JobValidationCode.PATH_TOO_LONG,
                            "remote root exceeds ${TransferJobLimits.MAX_PATH_CHARS} chars",
                        ),
                    ),
                ),
            )
        }
        return when (val reason = SafetyPaths.validateRelativePath(trimmed)) {
            null -> Result.success(trimmed)
            SafetyReason.ROOT_PROTECTED -> Result.success("")
            else -> Result.failure(
                JobValidationException(
                    listOf(
                        JobValidationError(
                            JobValidationCode.INVALID_REMOTE_ROOT,
                            "remote root rejected by path safety (${reason.name})",
                        ),
                    ),
                ),
            )
        }
    }
}

/** Pure opaque binding/hash helpers; never accepts or stores plaintext credentials. */
object JobKeys {
    fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        val digits = "0123456789abcdef"
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = digits[v ushr 4]
            out[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(out)
    }

    /**
     * Deterministic opaque account token from an account identity string
     * (e.g. canonical base URL + username). Only the hash is returned; callers
     * must never pass passwords or tokens here.
     */
    fun accountBinding(accountIdentity: String): String = sha256Hex(accountIdentity)

    fun accountBinding(baseUrl: String, username: String): String {
        val canonicalBase = baseUrl.trim().trimEnd('/').lowercase(Locale.ROOT)
        val canonicalUser = username.trim()
        return sha256Hex("$canonicalBase\n$canonicalUser")
    }
}

/**
 * Canonical path identity used for job identity, graph dedupe and per-path
 * locks. Equality/hash/ordering compare all four canonical components;
 * [profileAccount] is an opaque token (use [JobKeys.accountBinding]) and
 * never a plaintext credential. [localIdentity] is the optional local
 * document/logical identity (e.g. SAF document URI) for local-side lock
 * binding.
 */
class PathKey private constructor(
    val profileAccount: String,
    val remoteRoot: String,
    val relativePath: String,
    val localIdentity: String?,
) : Comparable<PathKey> {
    /** Unambiguous canonical encoding for deterministic IDs/hashes. */
    fun canonicalString(): String =
        "$profileAccount\u0000$remoteRoot\u0000$relativePath\u0000${localIdentity ?: ""}"

    override fun compareTo(other: PathKey): Int {
        var cmp = profileAccount.compareTo(other.profileAccount)
        if (cmp != 0) return cmp
        cmp = remoteRoot.compareTo(other.remoteRoot)
        if (cmp != 0) return cmp
        cmp = relativePath.compareTo(other.relativePath)
        if (cmp != 0) return cmp
        return (localIdentity ?: "").compareTo(other.localIdentity ?: "")
    }

    override fun equals(other: Any?): Boolean =
        other is PathKey &&
            profileAccount == other.profileAccount &&
            remoteRoot == other.remoteRoot &&
            relativePath == other.relativePath &&
            localIdentity == other.localIdentity

    override fun hashCode(): Int {
        var result = profileAccount.hashCode()
        result = 31 * result + remoteRoot.hashCode()
        result = 31 * result + relativePath.hashCode()
        result = 31 * result + (localIdentity?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String {
        val local = localIdentity?.let { " local=${it.take(48)}" } ?: ""
        return "PathKey(account=$profileAccount, root=$remoteRoot, path=$relativePath$local)"
    }

    companion object {
        fun create(
            profileAccount: String,
            remoteRoot: String = "",
            relativePath: String,
            localIdentity: String? = null,
        ): Result<PathKey> {
            val errors = mutableListOf<JobValidationError>()
            JobPaths.validateAccountToken(profileAccount)?.let { errors += it }
            val root = JobPaths.normalizeRemoteRoot(remoteRoot)
            val canonicalRoot = root.getOrNull()
            root.exceptionOrNull()?.let { ex ->
                if (ex is JobValidationException) errors += ex.errors else errors += JobValidationError(
                    JobValidationCode.INVALID_REMOTE_ROOT, "remote root is invalid",
                )
            }
            val path = JobPaths.normalizeRelativePath(relativePath)
            path.exceptionOrNull()?.let { ex ->
                if (ex is JobValidationException) errors += ex.errors else errors += JobValidationError(
                    JobValidationCode.INVALID_RELATIVE_PATH, "relative path is invalid",
                )
            }
            JobPaths.validateLocalIdentity(localIdentity)?.let { errors += it }
            if (errors.isNotEmpty()) return Result.failure(JobValidationException(errors))
            return Result.success(
                PathKey(
                    profileAccount = profileAccount,
                    remoteRoot = canonicalRoot ?: "",
                    relativePath = path.getOrThrow(),
                    localIdentity = localIdentity,
                ),
            )
        }

        fun accountBinding(accountIdentity: String): String = JobKeys.accountBinding(accountIdentity)
    }
}

/** Opaque account/root/local binding for one rule's plan graph. */
data class JobScope(
    val profileAccount: String,
    val remoteRoot: String = "",
    val localIdentity: String? = null,
)

/** Expected metadata/content baseline captured at planning time. */
data class JobBaseline(
    val expectedLocalSize: Long? = null,
    val expectedLocalModifiedMs: Long? = null,
    val expectedLocalHash: String? = null,
    val expectedRemoteSize: Long? = null,
    val expectedRemoteModifiedMs: Long? = null,
    val expectedRemoteEtag: String? = null,
    val expectedRemoteHash: String? = null,
    val integrityMismatch: Boolean = false,
) {
    fun validate(): List<JobValidationError> {
        val errors = mutableListOf<JobValidationError>()
        if (expectedLocalSize != null && expectedLocalSize < 0L) {
            errors += JobValidationError(
                JobValidationCode.INVALID_BASELINE_SIZE, "expected local size must be >= 0 or null",
            )
        }
        if (expectedRemoteSize != null && expectedRemoteSize < 0L) {
            errors += JobValidationError(
                JobValidationCode.INVALID_BASELINE_SIZE, "expected remote size must be >= 0 or null",
            )
        }
        if (expectedLocalModifiedMs != null && expectedLocalModifiedMs < 0L) {
            errors += JobValidationError(
                JobValidationCode.INVALID_BASELINE_TIME, "expected local mtime must be >= 0 or null",
            )
        }
        if (expectedRemoteModifiedMs != null && expectedRemoteModifiedMs < 0L) {
            errors += JobValidationError(
                JobValidationCode.INVALID_BASELINE_TIME, "expected remote mtime must be >= 0 or null",
            )
        }
        validateBoundedString(
            expectedRemoteEtag, "expectedRemoteEtag", TransferJobLimits.MAX_ETAG_CHARS,
            JobValidationCode.INVALID_BASELINE_ETAG, errors,
        )
        validateBoundedString(
            expectedLocalHash, "expectedLocalHash", TransferJobLimits.MAX_HASH_CHARS,
            JobValidationCode.INVALID_BASELINE_HASH, errors,
        )
        validateBoundedString(
            expectedRemoteHash, "expectedRemoteHash", TransferJobLimits.MAX_HASH_CHARS,
            JobValidationCode.INVALID_BASELINE_HASH, errors,
        )
        return errors
    }

    private fun validateBoundedString(
        value: String?,
        field: String,
        maxChars: Int,
        code: JobValidationCode,
        errors: MutableList<JobValidationError>,
    ) {
        if (value == null) return
        if (value.isBlank() || !JobPaths.isBoundedText(value, maxChars)) {
            errors += JobValidationError(
                code, "$field must be nonblank, <= $maxChars chars and free of control characters",
            )
        }
    }
}

/** One path operation. Stage lists live on the enclosing [AtomicJobGroup]. */
data class TransferJob(
    val id: String,
    val kind: JobKind,
    val pathKey: PathKey,
    val phaseGroup: JobPhase = kind.phaseGroup,
    val destructive: Boolean = kind.destructive,
    val dedupeKey: String? = null,
    val baseline: JobBaseline = JobBaseline(),
    val dependencies: List<String> = emptyList(),
) {
    fun validate(): List<JobValidationError> {
        val errors = mutableListOf<JobValidationError>()
        JobPaths.validateId(id, group = false)?.let { errors += it.withContext(jobId = id) }
        if (phaseGroup != kind.phaseGroup) {
            errors += JobValidationError(
                JobValidationCode.INVALID_PHASE,
                "job phaseGroup ${phaseGroup.name} does not match kind ${kind.name}",
                jobId = id, phaseGroup = phaseGroup,
            )
        }
        if (destructive != kind.destructive) {
            errors += JobValidationError(
                JobValidationCode.INVALID_DESTRUCTIVE_FLAG,
                "destructive flag must match job kind ${kind.name} (${kind.destructive})",
                jobId = id, phaseGroup = phaseGroup,
            )
        }
        JobPaths.validateDedupeKey(dedupeKey)?.let { errors += it.withContext(jobId = id) }
        baseline.validate().forEach { errors += it.withContext(jobId = id, phaseGroup = phaseGroup) }
        if (dependencies.size > TransferJobLimits.MAX_DEPENDENCIES) {
            errors += JobValidationError(
                JobValidationCode.INVALID_DEPENDENCY,
                "too many job dependencies (max ${TransferJobLimits.MAX_DEPENDENCIES})",
                jobId = id,
            )
        }
        val seen = HashSet<String>()
        for (dep in dependencies) {
            if (JobPaths.validateId(dep, group = false) != null) {
                errors += JobValidationError(
                    JobValidationCode.INVALID_DEPENDENCY,
                    "job dependency id is invalid",
                    jobId = id,
                )
            }
            if (dep == id) {
                errors += JobValidationError(
                    JobValidationCode.SELF_DEPENDENCY,
                    "job must not depend on itself",
                    jobId = id,
                )
            }
            if (!seen.add(dep)) {
                errors += JobValidationError(
                    JobValidationCode.INVALID_DEPENDENCY,
                    "duplicate job dependency",
                    jobId = id,
                )
            }
        }
        return errors
    }
}

/**
 * Atomic execution unit and unit of per-path exclusion. Stages execute in
 * order without interleaving inside the group; path locks for [pathKeys] are
 * held for the entire group. A shared path group may contain multiple jobs
 * with the same [PathKey]; separate groups may not share a [PathKey].
 */
data class AtomicJobGroup(
    val id: String,
    val kind: JobKind,
    val phaseGroup: JobPhase = kind.phaseGroup,
    val jobs: List<TransferJob>,
    val stages: List<StageSpec> = JobStages.forKind(kind),
    val destructive: Boolean = kind.destructive,
    val dedupeKey: String? = null,
    val dependencies: List<String> = emptyList(),
    val extraPathKeys: List<PathKey> = emptyList(),
) {
    /** Deterministic canonical sorted union of all paths touched by this group. */
    val pathKeys: List<PathKey>
        get() = (jobs.map { it.pathKey } + extraPathKeys).distinct().sorted()

    val primaryJob: TransferJob get() = jobs.first()

    fun validate(): List<JobValidationError> {
        val errors = mutableListOf<JobValidationError>()
        JobPaths.validateId(id, group = true)?.let { errors += it.withContext(groupId = id) }
        if (phaseGroup != kind.phaseGroup) {
            errors += JobValidationError(
                JobValidationCode.INVALID_PHASE,
                "group phaseGroup ${phaseGroup.name} does not match kind ${kind.name}",
                groupId = id, phaseGroup = phaseGroup,
            )
        }
        if (jobs.isEmpty()) {
            errors += JobValidationError(
                JobValidationCode.EMPTY_GROUP,
                "atomic job group must contain at least one job",
                groupId = id, phaseGroup = phaseGroup,
            )
        }
        if (jobs.size > TransferJobLimits.MAX_JOBS_PER_GROUP) {
            errors += JobValidationError(
                JobValidationCode.INVALID_JOB_LIST,
                "atomic job group exceeds ${TransferJobLimits.MAX_JOBS_PER_GROUP} jobs",
                groupId = id, phaseGroup = phaseGroup,
            )
        }
        if (jobs.isNotEmpty()) {
            if (jobs.first().kind != kind) {
                errors += JobValidationError(
                    JobValidationCode.INVALID_GROUP_KIND,
                    "group kind must match its primary job kind",
                    groupId = id, phaseGroup = phaseGroup,
                )
            }
            if (jobs.any { it.phaseGroup != phaseGroup }) {
                errors += JobValidationError(
                    JobValidationCode.INVALID_PHASE,
                    "all jobs in a group must share the group's phaseGroup",
                    groupId = id, phaseGroup = phaseGroup,
                )
            }
        }
        val expectedDestructive = jobs.any { it.destructive }
        if (destructive != expectedDestructive) {
            errors += JobValidationError(
                JobValidationCode.INVALID_DESTRUCTIVE_FLAG,
                "group destructive flag must equal the OR of its jobs' destructive flags",
                groupId = id, phaseGroup = phaseGroup,
            )
        }
        jobs.forEach { errors += it.validate().map { e -> e.withContext(groupId = id) } }
        JobStages.validate(stages).forEach {
            errors += it.withContext(groupId = id, phaseGroup = phaseGroup)
        }
        JobPaths.validateDedupeKey(dedupeKey)?.let { errors += it.withContext(groupId = id) }
        if (dependencies.size > TransferJobLimits.MAX_DEPENDENCIES) {
            errors += JobValidationError(
                JobValidationCode.INVALID_DEPENDENCY,
                "too many group dependencies (max ${TransferJobLimits.MAX_DEPENDENCIES})",
                groupId = id,
            )
        }
        val seenDeps = HashSet<String>()
        for (dep in dependencies) {
            if (JobPaths.validateId(dep, group = true) != null) {
                errors += JobValidationError(
                    JobValidationCode.INVALID_DEPENDENCY,
                    "group dependency id is invalid",
                    groupId = id,
                )
            }
            if (dep == id) {
                errors += JobValidationError(
                    JobValidationCode.SELF_DEPENDENCY,
                    "group must not depend on itself",
                    groupId = id,
                )
            }
            if (!seenDeps.add(dep)) {
                errors += JobValidationError(
                    JobValidationCode.INVALID_DEPENDENCY,
                    "duplicate group dependency",
                    groupId = id,
                )
            }
        }
        if (extraPathKeys.size > TransferJobLimits.MAX_PATHS_PER_GROUP ||
            extraPathKeys.distinct().size != extraPathKeys.size
        ) {
            errors += JobValidationError(
                JobValidationCode.INVALID_PATH_GROUP,
                "extraPathKeys must be distinct and bounded by ${TransferJobLimits.MAX_PATHS_PER_GROUP}",
                groupId = id, phaseGroup = phaseGroup,
            )
        }
        if (pathKeys.size > TransferJobLimits.MAX_PATHS_PER_GROUP) {
            errors += JobValidationError(
                JobValidationCode.INVALID_PATH_GROUP,
                "group touches more than ${TransferJobLimits.MAX_PATHS_PER_GROUP} paths",
                groupId = id, phaseGroup = phaseGroup,
            )
        }
        return errors
    }
}

/** Deterministic phase-ordered DAG of atomic job groups. */
data class JobGraph(val groups: List<AtomicJobGroup> = emptyList()) {
    val groupIds: List<String> get() = groups.map { it.id }

    fun summary(): JobGraphSummary = JobGraphSummary(
        groupCount = groups.size,
        jobCount = groups.sumOf { it.jobs.size },
        destructiveGroupCount = groups.count { it.destructive },
        phaseCounts = groups.groupingBy { it.phaseGroup }.eachCount().toSortedMap { a, b -> a.order - b.order },
    )

    fun validate(): List<JobValidationError> {
        val errors = mutableListOf<JobValidationError>()
        val groupIds = HashMap<String, Int>()
        val jobIds = HashMap<String, Int>()
        val pathsByKey = HashMap<PathKey, String>()
        val dedupeOwners = HashMap<String, String>()
        var previousPhase: JobPhase? = null

        groups.forEachIndexed { groupIndex, group ->
            errors += group.validate().map { e -> e.withContext(index = groupIndex) }
            val prevGroupIndex = groupIds.putIfAbsent(group.id, groupIndex)
            if (prevGroupIndex != null) {
                errors += JobValidationError(
                    JobValidationCode.DUPLICATE_GROUP_ID,
                    "duplicate group id (also at index $prevGroupIndex)",
                    groupId = group.id, index = groupIndex,
                )
            }
            val prevPhase = previousPhase
            if (prevPhase != null && group.phaseGroup.order < prevPhase.order) {
                errors += JobValidationError(
                    JobValidationCode.PHASE_ORDER_VIOLATION,
                    "group phase ${group.phaseGroup.name} appears after ${prevPhase.name}",
                    groupId = group.id, phaseGroup = group.phaseGroup, index = groupIndex,
                )
            }
            previousPhase = group.phaseGroup

            for (job in group.jobs) {
                val prevJobIndex = jobIds.putIfAbsent(job.id, groupIndex)
                if (prevJobIndex != null) {
                    errors += JobValidationError(
                        JobValidationCode.DUPLICATE_JOB_ID,
                        "duplicate job id (also at group index $prevJobIndex)",
                        groupId = group.id, jobId = job.id, index = groupIndex,
                    )
                }
            }
            for (pathKey in group.pathKeys) {
                val owner = pathsByKey[pathKey]
                if (owner != null && owner != group.id) {
                    errors += JobValidationError(
                        JobValidationCode.DUPLICATE_PATH_KEY,
                        "path key is shared by more than one group (also group $owner)",
                        groupId = group.id, phaseGroup = group.phaseGroup, index = groupIndex,
                    )
                } else {
                    pathsByKey[pathKey] = group.id
                }
            }
            group.dedupeKey?.let { key ->
                val owner = dedupeOwners.putIfAbsent(key, "group ${group.id}")
                if (owner != null) {
                    errors += JobValidationError(
                        JobValidationCode.DUPLICATE_DEDUPE_KEY,
                        "duplicate dedupeKey (already used by $owner)",
                        groupId = group.id, index = groupIndex,
                    )
                }
            }
            for (job in group.jobs) {
                job.dedupeKey?.let { key ->
                    val owner = dedupeOwners.putIfAbsent(key, "job ${job.id}")
                    if (owner != null) {
                        errors += JobValidationError(
                            JobValidationCode.DUPLICATE_DEDUPE_KEY,
                            "duplicate dedupeKey (already used by $owner)",
                            groupId = group.id, jobId = job.id, index = groupIndex,
                        )
                    }
                }
            }
        }

        // Group dependency validation (DAG, no missing/self/cycles).
        val groupById = groups.associateBy { it.id }
        for (group in groups) {
            for (dep in group.dependencies) {
                if (dep == group.id) continue // reported by group.validate
                if (dep !in groupById) {
                    errors += JobValidationError(
                        JobValidationCode.MISSING_DEPENDENCY,
                        "group dependency $dep does not exist",
                        groupId = group.id,
                    )
                }
            }
        }
        detectCycles(
            nodes = groups.map { it.id },
            edges = { id -> groupById[id]?.dependencies.orEmpty().filter { it in groupById } },
            onCycle = { id ->
                errors += JobValidationError(
                    JobValidationCode.DEPENDENCY_CYCLE,
                    "group dependency cycle detected involving $id",
                    groupId = id,
                )
            },
        )

        // Job dependency validation (global job id namespace).
        val jobById = HashMap<String, TransferJob>()
        for (group in groups) for (job in group.jobs) jobById[job.id] = job
        for (group in groups) {
            for (job in group.jobs) {
                for (dep in job.dependencies) {
                    if (dep == job.id) continue // reported by job.validate
                    if (dep !in jobById) {
                        errors += JobValidationError(
                            JobValidationCode.MISSING_DEPENDENCY,
                            "job dependency $dep does not exist",
                            groupId = group.id, jobId = job.id,
                        )
                    }
                }
            }
        }
        detectCycles(
            nodes = jobById.keys.toList(),
            edges = { id -> jobById[id]?.dependencies.orEmpty().filter { it in jobById } },
            onCycle = { id ->
                errors += JobValidationError(
                    JobValidationCode.DEPENDENCY_CYCLE,
                    "job dependency cycle detected involving $id",
                    jobId = id,
                )
            },
        )
        return errors
    }

    companion object {
        private fun detectCycles(
            nodes: List<String>,
            edges: (String) -> List<String>,
            onCycle: (String) -> Unit,
        ) {
            val state = HashMap<String, Int>() // 0 unvisited, 1 visiting, 2 done
            val reported = HashSet<String>()
            fun visit(node: String) {
                state[node] = 1
                for (next in edges(node)) {
                    when (state[next] ?: 0) {
                        0 -> visit(next)
                        1 -> if (reported.add(node)) onCycle(node)
                    }
                }
                state[node] = 2
            }
            for (node in nodes) {
                if ((state[node] ?: 0) == 0) visit(node)
            }
        }
    }
}

data class JobGraphSummary(
    val groupCount: Int,
    val jobCount: Int,
    val destructiveGroupCount: Int,
    val phaseCounts: Map<JobPhase, Int>,
)

/**
 * Pure DTO mirroring the current Planner/SyncPlan action lists plus the
 * engine's conflict/keep-both and expiry inputs. The engine maps its plan to
 * this DTO in Slice B; tests can construct it directly.
 *
 * `baselines` / `localIdentities` / `dedupeKeys` are keyed by logical
 * relative path. Unknown map keys are ignored. `conflicts` and
 * `lateConflicts` are combined and sorted (matching the engine); duplicate
 * paths across any phase list are rejected as a defense-in-depth contract.
 */
data class JobPlanInput(
    val uploads: List<String> = emptyList(),
    val downloads: List<String> = emptyList(),
    val replaceUploads: List<String> = emptyList(),
    val replaceDownloads: List<String> = emptyList(),
    val deleteRemotes: List<String> = emptyList(),
    val deleteLocals: List<String> = emptyList(),
    val conflicts: List<String> = emptyList(),
    val lateConflicts: List<String> = emptyList(),
    val expiryPaths: List<String> = emptyList(),
    val keepBothConflictCopies: Boolean = false,
    val baselines: Map<String, JobBaseline> = emptyMap(),
    val localIdentities: Map<String, String> = emptyMap(),
    val dedupeKeys: Map<String, String> = emptyMap(),
)

/**
 * Builds a validated, deterministic [JobGraph] from a [JobPlanInput].
 *
 * Contract:
 * - Scope (account token, normalized remote root, local identity) and every
 *   path/baseline/dedupe key are validated; errors are returned as a failed
 *   [Result] carrying [JobValidationException] with all structured errors.
 * - Group order is the current engine action-loop phase order, and paths
 *   within each phase are natural-sorted (Planner lists are already sorted;
 *   conflicts/lateConflicts combine and sort like the engine).
 * - Duplicate paths within/across phases, invalid paths, duplicate dedupe
 *   keys, duplicate IDs and dependency errors are rejected, never silently
 *   merged (except conflicts+lateConflicts would be combined, but an
 *   overlapping path is rejected rather than deduped).
 * - `keepBothConflictCopies = false` validates conflict paths but emits no
 *   executable conflict group (current engine leaves them unresolved).
 * - Composite kinds carry their full stage list in one [AtomicJobGroup]
 *   with the canonical path key as its exclusion key.
 */
object JobGraphBuilder {
    val phaseOrder: List<JobPhase> = JobPhase.entries.sortedBy { it.order }

    fun build(input: JobPlanInput, scope: JobScope): Result<JobGraph> = build(scope, input)

    fun build(scope: JobScope, input: JobPlanInput): Result<JobGraph> {
        val errors = mutableListOf<JobValidationError>()

        val accountErr = JobPaths.validateAccountToken(scope.profileAccount)
        if (accountErr != null) errors += accountErr
        val canonicalRoot = JobPaths.normalizeRemoteRoot(scope.remoteRoot)
        canonicalRoot.exceptionOrNull()?.let { ex ->
            if (ex is JobValidationException) errors += ex.errors else errors += JobValidationError(
                JobValidationCode.INVALID_REMOTE_ROOT, "remote root is invalid",
            )
        }
        JobPaths.validateLocalIdentity(scope.localIdentity)?.let { errors += it }
        if (errors.isNotEmpty()) return Result.failure(JobValidationException(errors))
        val root = canonicalRoot.getOrThrow()

        data class Spec(
            val phase: JobPhase,
            val kind: JobKind,
            val paths: List<String>,
            val enabled: Boolean,
        )

        val specs = listOf(
            Spec(JobPhase.UPLOADS, JobKind.UPLOAD, input.uploads, enabled = true),
            Spec(JobPhase.DOWNLOADS, JobKind.DOWNLOAD, input.downloads, enabled = true),
            Spec(JobPhase.REPLACE_UPLOADS, JobKind.REPLACE_UPLOAD, input.replaceUploads, enabled = true),
            Spec(JobPhase.REPLACE_DOWNLOADS, JobKind.REPLACE_DOWNLOAD, input.replaceDownloads, enabled = true),
            Spec(JobPhase.DELETE_REMOTES, JobKind.DELETE_REMOTE, input.deleteRemotes, enabled = true),
            Spec(JobPhase.DELETE_LOCALS, JobKind.DELETE_LOCAL, input.deleteLocals, enabled = true),
            Spec(
                JobPhase.CONFLICTS, JobKind.CONFLICT_COPY,
                input.conflicts + input.lateConflicts,
                enabled = input.keepBothConflictCopies,
            ),
            Spec(JobPhase.EXPIRY, JobKind.EXPIRE_LOCAL, input.expiryPaths, enabled = true),
        )

        data class Entry(
            val phase: JobPhase,
            val kind: JobKind,
            val path: String,
            val pathKey: PathKey,
            val baseline: JobBaseline,
            val dedupeKey: String?,
        )

        val entriesByPhase = LinkedHashMap<JobPhase, MutableList<Entry>>()
        specs.forEach { entriesByPhase[it.phase] = mutableListOf() }
        val seenPaths = HashMap<String, JobPhase>()

        for (spec in specs) {
            spec.paths.forEachIndexed { index, path ->
                // 1. Validate safety/relative path.
                val pathResult = JobPaths.normalizeRelativePath(path)
                val normalizedPath = pathResult.getOrNull()
                pathResult.exceptionOrNull()?.let { ex ->
                    val validationErrors = if (ex is JobValidationException) ex.errors else listOf(
                        JobValidationError(
                            JobValidationCode.INVALID_RELATIVE_PATH, "relative path is invalid",
                        ),
                    )
                    validationErrors.forEach { e ->
                        errors += e.withContext(phaseGroup = spec.phase, index = index)
                    }
                }
                if (normalizedPath == null) return@forEachIndexed

                // 2. Duplicate path detection across all phases and within a list.
                val seenPhase = seenPaths[path]
                if (seenPhase != null) {
                    errors += JobValidationError(
                        JobValidationCode.DUPLICATE_PATH,
                        "duplicate path in ${spec.phase.name} (already present in ${seenPhase.name})",
                        phaseGroup = spec.phase, index = index,
                    )
                    return@forEachIndexed
                }
                seenPaths[path] = spec.phase

                // 3. Baseline validation.
                val baseline = input.baselines[path] ?: JobBaseline()
                baseline.validate().forEach { e ->
                    errors += e.withContext(phaseGroup = spec.phase, index = index)
                }

                // 4. Optional dedupe key validation.
                val dedupeKey = input.dedupeKeys[path]
                JobPaths.validateDedupeKey(dedupeKey)?.let { e ->
                    errors += e.withContext(phaseGroup = spec.phase, index = index)
                }

                // 5. Canonical PathKey.
                val localIdentity = if (input.localIdentities.containsKey(path)) {
                    input.localIdentities[path]
                } else {
                    scope.localIdentity
                }
                val keyResult = PathKey.create(
                    profileAccount = scope.profileAccount,
                    remoteRoot = root,
                    relativePath = normalizedPath,
                    localIdentity = localIdentity,
                )
                val pathKey = keyResult.getOrNull()
                keyResult.exceptionOrNull()?.let { ex ->
                    val validationErrors = if (ex is JobValidationException) ex.errors else listOf(
                        JobValidationError(
                            JobValidationCode.INVALID_RELATIVE_PATH, "path key is invalid",
                        ),
                    )
                    validationErrors.forEach { e ->
                        errors += e.withContext(phaseGroup = spec.phase, index = index)
                    }
                }
                if (pathKey == null) return@forEachIndexed

                entriesByPhase.getValue(spec.phase).add(
                    Entry(
                        phase = spec.phase,
                        kind = spec.kind,
                        path = normalizedPath,
                        pathKey = pathKey,
                        baseline = baseline,
                        dedupeKey = dedupeKey,
                    ),
                )
            }
        }

        if (errors.isNotEmpty()) return Result.failure(JobValidationException(errors))

        val groups = mutableListOf<AtomicJobGroup>()
        for (spec in specs) {
            if (!spec.enabled) continue
            val sortedEntries = entriesByPhase.getValue(spec.phase).sortedBy { it.path }
            for (entry in sortedEntries) {
                val hash = JobKeys.sha256Hex(entry.pathKey.canonicalString()).take(24)
                val kindTag = entry.kind.name.lowercase(Locale.ROOT)
                val job = TransferJob(
                    id = "job-$kindTag-$hash",
                    kind = entry.kind,
                    pathKey = entry.pathKey,
                    phaseGroup = entry.phase,
                    destructive = entry.kind.destructive,
                    dedupeKey = null,
                    baseline = entry.baseline,
                    dependencies = emptyList(),
                )
                groups += AtomicJobGroup(
                    id = "grp-$kindTag-$hash",
                    kind = entry.kind,
                    phaseGroup = entry.phase,
                    jobs = listOf(job),
                    stages = JobStages.forKind(entry.kind),
                    destructive = entry.kind.destructive,
                    dedupeKey = entry.dedupeKey,
                    dependencies = emptyList(),
                    extraPathKeys = emptyList(),
                )
            }
        }
        val graph = JobGraph(groups)
        val graphErrors = graph.validate()
        if (graphErrors.isNotEmpty()) return Result.failure(JobValidationException(graphErrors))
        return Result.success(graph)
    }
}
