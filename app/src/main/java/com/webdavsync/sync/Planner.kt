package com.webdavsync.sync

import com.webdavsync.crypto.FileCrypto
import com.webdavsync.data.SyncMode
import com.webdavsync.data.SyncedFileRecord

/** size < 0 means "unknown" (SAF -1 or a server omitting getcontentlength). */
data class LocalEntry(
    val relativePath: String,
    val size: Long,
    val lastModifiedMs: Long = 0L,
    /** Optional SHA-256 hex of the local content (null = unavailable/not hashed). */
    val contentHash: String? = null,
)

data class RemoteEntry(
    val relativePath: String,
    val size: Long,
    val lastModifiedMs: Long = 0L,
    val etag: String? = null,
    val checksum: ServerChecksum? = null,
)

data class SyncPlan(
    val uploads: List<String> = emptyList(),
    val downloads: List<String> = emptyList(),
    /** Relative paths present on both sides with differing known sizes. */
    val conflicts: List<String> = emptyList(),
    /** Opt-in edit propagation: replacing an unchanged remote copy (delete then upload). */
    val replaceUploads: List<String> = emptyList(),
    /** Opt-in edit propagation: replacing an unchanged local copy (delete then download). */
    val replaceDownloads: List<String> = emptyList(),
    /** Opt-in deletion propagation: remote file gone, delete unchanged local copy. */
    val deleteLocals: List<String> = emptyList(),
    /** Opt-in deletion propagation: local file gone, delete unchanged remote copy. */
    val deleteRemotes: List<String> = emptyList(),
)

/**
 * Pure diff between local and remote listings (unit-testable on the JVM).
 *
 * Relative paths use '/' separators and logical (decrypted) names.
 * Filtered-out files never appear in the plan in any mode. Extensions and
 * advanced path filters ([fileFilter]: globs/regex) are evaluated on the
 * logical relative path. Size/modified-time bounds are then evaluated as
 * follows:
 * - Unencrypted rules: symmetrically on each side that has the path (local
 *   metadata for local, remote metadata for remote). If either present side
 *   fails a metadata filter, the path is removed from BOTH sides before any
 *   conflict/transfer/delete planning.
 * - Encrypted rules: local size is plaintext and local mtime is local file
 *   time while remote size is ciphertext and remote mtime is the server
 *   upload time. When a local copy exists, metadata filters are evaluated
 *   against LOCAL metadata only and remote wire metadata is ignored; if the
 *   local copy fails bounds the path is removed from BOTH sides (remote left
 *   untouched). A remote-only path (no local copy) skips metadata bounds
 *   (included/downloaded) until a local copy exists; on later runs local
 *   metadata governs and a now-out-of-range path becomes hidden without
 *   being deleted.
 * Excluded paths are invisible and never cause uploads, downloads,
 * conflicts, replacement, or deletion propagation. A file present on both
 * sides with a different known size is a conflict and is never moved: with
 * several devices on one account, silently overwriting would lose someone's
 * edit. Unknown sizes (negative) never create a conflict.
 *
 * Encrypted rules compare the remote size against the set of acceptable
 * on-wire sizes (built with [expectedEncryptedSizes] — current WDS3, legacy
 * WDS2, plus WDS4 when size padding is enabled by the engine) when the local
 * size is known; otherwise presence alone counts as in sync. For tombstones
 * (local copy expired-deleted) the download is suppressed only while the
 * remote size is unknown-or-equal to the size recorded at deletion; a changed
 * remote size re-downloads.
 *
 * With [propagateEdits], a remote ETag mismatch (when both baseline and
 * listing ETags are known) counts as a remote-side change even if size/mtime
 * look unchanged. It only becomes a conflict when the local side also changed
 * (including unverifiable local size/mtime) or when the rule direction cannot
 * propagate that change (e.g. upload-only cannot replace a local copy from the
 * server). Deletion propagation still treats an ETag mismatch as "remote
 * changed" and refuses to delete the remote copy.
 *
 * Records with [SyncedFileRecord.integrityMismatch] (a prior upload checksum
 * failure) are never treated as in sync or baselined: both-sides and
 * remote-only markers become conflicts; a local-only marker (remote gone) is
 * re-uploaded when the mode allows, and never triggers local deletion.
 *
 * With [verifyContents], a local [LocalEntry.contentHash] differing from the
 * recorded [SyncedFileRecord.localHash] counts as a local-side change even when
 * size and mtime look unchanged (same-size/same-mtime edits). A missing hash on
 * either side falls back to metadata comparison so legacy records and unreadable
 * files never cause false replacements. This comparison requires
 * [propagateEdits]; with propagateEdits off, verifyContents has no effect (and
 * the engine skips the pre-hash pass entirely).
 */
object Planner {

    /**
     * Acceptable on-wire sizes for an encrypted file of [plainSize] bytes, or
     * null when the size is unknown (negative) — unknown sizes never conflict.
     * With [padded] true and a size within [FileCrypto.MAX_PLAIN_SIZE] the list
     * is `[WDS4, WDS3, WDS2]` so legacy files uploaded without padding stay
     * accepted; otherwise (padding off or size over the WDS4 limit) it is
     * `[WDS3, WDS2]`. Engine uploads should use WDS4 only when [padded] is
     * true and the local size is known and within [FileCrypto.MAX_PLAIN_SIZE],
     * falling back to WDS3 otherwise.
     */
    fun expectedEncryptedSizes(plainSize: Long, padded: Boolean): List<Long>? = when {
        plainSize < 0 -> null
        padded && plainSize <= FileCrypto.MAX_PLAIN_SIZE ->
            FileCrypto.encryptedSizes(plainSize, padded = true)
        else -> FileCrypto.encryptedSizes(plainSize, padded = false)
    }

    fun plan(
        mode: SyncMode,
        locals: List<LocalEntry>,
        remotes: List<RemoteEntry>,
        includeExtensions: List<String>,
        excludeExtensions: List<String>,
        encrypted: Boolean = false,
        /** relativePath -> remote size when the local copy was expired-deleted. */
        tombstones: Map<String, Long> = emptyMap(),
        /**
         * Encrypted rules: acceptable on-wire sizes per local path (build with
         * [expectedEncryptedSizes]; includes WDS3 and legacy WDS2, plus WDS4
         * when padding is enabled). A remote file whose known size is not
         * acceptable is a conflict (edited since upload).
         */
        expectedRemoteSizes: Map<String, List<Long>> = emptyMap(),
        /** Last synced records (non-tombstone) by logical relative path. */
        syncedRecords: Map<String, SyncedFileRecord> = emptyMap(),
        propagateEdits: Boolean = false,
        propagateDeletions: Boolean = false,
        /**
         * Compare [LocalEntry.contentHash] against [SyncedFileRecord.localHash]
         * as well. Only applies when [propagateEdits] is also true.
         */
        verifyContents: Boolean = false,
        /**
         * Advanced rule filter (patterns/regex/size/date), usually
         * [FileFilter.fromRule]. Applied in addition to [includeExtensions]/
         * [excludeExtensions] (AND across categories). Null = no advanced
         * filter, preserving legacy behavior.
         */
        fileFilter: FileFilter? = null,
    ): SyncPlan {
        val advanced = fileFilter ?: FileFilter()

        fun pathVisible(path: String): Boolean =
            ExtensionFilter.matches(path, includeExtensions, excludeExtensions) &&
                advanced.matchesPath(path)

        // ETag baseline mismatch (only when both sides know an ETag) means the
        // remote copy changed even if size/mtime look unchanged. Propagation
        // uses this as a remote-side change; deletion propagation still treats
        // it as "changed" and refuses to delete the remote copy.
        fun etagChanged(record: SyncedFileRecord, remote: RemoteEntry): Boolean {
            val recorded = record.remoteEtag?.trim().orEmpty()
            val current = remote.etag?.trim().orEmpty()
            return recorded.isNotEmpty() && current.isNotEmpty() && recorded != current
        }

        val localByPath = locals.filter { pathVisible(it.relativePath) }
            .associateBy { it.relativePath }
        val remoteByPath = remotes.filter { pathVisible(it.relativePath) }
            .associateBy { it.relativePath }
        val localMap: Map<String, LocalEntry>
        val remoteMap: Map<String, RemoteEntry>
        if (advanced.hasMetadataFilter) {
            // Unencrypted: symmetric metadata filtering (a path must satisfy
            // active size/date bounds on every side where it exists).
            // Encrypted: local metadata (plaintext size/local mtime) governs
            // when local exists; remote-only paths skip bounds until local
            // exists. Excluded paths are removed from BOTH sides (no
            // conflict, transfer, replacement or deletion).
            val visiblePaths = (localByPath.keys + remoteByPath.keys).filterTo(mutableSetOf()) { path ->
                val local = localByPath[path]
                val remote = remoteByPath[path]
                advanced.matchesMetadataForSides(
                    encrypted = encrypted,
                    hasLocal = local != null,
                    localSizeBytes = local?.size ?: -1L,
                    localModifiedMs = local?.lastModifiedMs ?: 0L,
                    hasRemote = remote != null,
                    remoteSizeBytes = remote?.size ?: -1L,
                    remoteModifiedMs = remote?.lastModifiedMs ?: 0L,
                )
            }
            localMap = localByPath.filterKeys { it in visiblePaths }
            remoteMap = remoteByPath.filterKeys { it in visiblePaths }
        } else {
            localMap = localByPath
            remoteMap = remoteByPath
        }

        val conflicts = mutableListOf<String>()
        val replaceUploads = mutableListOf<String>()
        val replaceDownloads = mutableListOf<String>()
        for ((path, local) in localMap) {
            val remote = remoteMap[path] ?: continue
            val record = syncedRecords[path]
            // Persistent upload-integrity failure marker: never treat a
            // possibly-corrupt remote object as synced/baseline. Keep both
            // sides protected as a conflict until the user resolves it (or a
            // later verified upload replaces it after the remote is gone).
            if (record != null && !record.tombstone && record.integrityMismatch) {
                conflicts += path
                continue
            }
            if (propagateEdits && record != null && !record.tombstone) {
                val localChanged = !SyncConstraints.isUnchanged(
                    record.localSize, local.size, record.localModified, local.lastModifiedMs,
                ) || (
                    verifyContents && local.contentHash != null && record.localHash != null &&
                        local.contentHash != record.localHash
                    )
                val remoteChanged = etagChanged(record, remote) ||
                    remote.size != record.remoteSize ||
                    (record.remoteModified > 0 && remote.lastModifiedMs > 0 &&
                        record.remoteModified != remote.lastModifiedMs)
                when {
                    localChanged && !remoteChanged -> {
                        if (mode == SyncMode.DOWNLOAD_ONLY) conflicts += path else replaceUploads += path
                    }
                    !localChanged && remoteChanged -> {
                        if (mode == SyncMode.UPLOAD_ONLY) conflicts += path else replaceDownloads += path
                    }
                    localChanged && remoteChanged -> conflicts += path
                    else -> Unit // in sync
                }
                continue
            }
            val expected = expectedRemoteSizes[path]
            val isConflict = when {
                encrypted && expected != null -> remote.size >= 0 && remote.size !in expected
                encrypted -> false
                local.size < 0 || remote.size < 0 -> false
                else -> local.size != remote.size
            }
            if (isConflict) conflicts += path
        }
        val conflictSet = conflicts.toSet()

        val deleteLocals = mutableListOf<String>()
        val uploads = mutableListOf<String>()
        for ((path, local) in localMap) {
            if (path in remoteMap || path in conflictSet) continue
            val record = syncedRecords[path]
            val integrityMarker = record != null && !record.tombstone && record.integrityMismatch
            // Corrupt-remote markers never authorize deleting the local copy;
            // if the remote is gone, a fresh verified upload may resolve it.
            val localUnchanged = !integrityMarker && propagateDeletions &&
                record != null && !record.tombstone &&
                record.localSize >= 0 && record.localModified > 0 && local.lastModifiedMs > 0 &&
                local.size == record.localSize && local.lastModifiedMs == record.localModified
            if (localUnchanged && mode != SyncMode.UPLOAD_ONLY) {
                deleteLocals += path
            } else if (mode != SyncMode.DOWNLOAD_ONLY) {
                uploads += path
            }
        }

        val deleteRemotes = mutableListOf<String>()
        val downloads = mutableListOf<String>()
        for ((path, remote) in remoteMap) {
            if (path in localMap || path in conflictSet) continue
            val record = syncedRecords[path]
            // A remote-only integrity-failure marker stays protected as a
            // conflict (never auto-downloaded/auto-deleted/baselined).
            if (record != null && !record.tombstone && record.integrityMismatch) {
                conflicts += path
                continue
            }
            val remoteUnchanged = propagateDeletions && record != null && !record.tombstone &&
                !etagChanged(record, remote) &&
                remote.size == record.remoteSize &&
                (record.remoteModified <= 0 || remote.lastModifiedMs <= 0 ||
                    record.remoteModified == remote.lastModifiedMs)
            if (remoteUnchanged && mode != SyncMode.DOWNLOAD_ONLY) {
                deleteRemotes += path
                continue
            }
            if (mode != SyncMode.UPLOAD_ONLY) {
                if (record == null) {
                    val tombstoneSize = tombstones[path]
                    if (tombstoneSize != null && (remote.size < 0 || tombstoneSize == remote.size)) {
                        continue
                    }
                }
                downloads += path
            }
        }

        return SyncPlan(
            uploads = uploads.sorted(),
            downloads = downloads.sorted(),
            conflicts = conflicts.sorted(),
            replaceUploads = replaceUploads.sorted(),
            replaceDownloads = replaceDownloads.sorted(),
            deleteLocals = deleteLocals.sorted(),
            deleteRemotes = deleteRemotes.sorted(),
        )
    }
}
