package com.webdavsync.sync

import com.webdavsync.data.SyncMode

/** size < 0 means "unknown" (SAF -1 or a server omitting getcontentlength). */
data class LocalEntry(val relativePath: String, val size: Long)

data class RemoteEntry(val relativePath: String, val size: Long)

data class SyncPlan(
    val uploads: List<String> = emptyList(),
    val downloads: List<String> = emptyList(),
    /** Relative paths present on both sides with differing known sizes. */
    val conflicts: List<String> = emptyList(),
)

/**
 * Pure diff between local and remote listings (unit-testable on the JVM).
 *
 * Relative paths use '/' separators and logical (decrypted) names.
 * Filtered-out files never appear in the plan in any mode. A file present
 * on both sides with a different known size is a conflict and is never
 * moved: with several devices on one account, silently overwriting would
 * lose someone's edit. Unknown sizes (negative) never create a conflict.
 *
 * Encrypted rules compare the remote size against the set of acceptable
 * on-wire sizes ([FileCrypto.encryptedSizes] — current WDS3 and legacy
 * WDS2) when the local size is known; otherwise presence alone counts as
 * in sync. For tombstones (local copy expired-deleted) the download is
 * suppressed only while the remote size is unknown-or-equal to the size
 * recorded at deletion; a changed remote size re-downloads.
 */
object Planner {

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
         * Encrypted rules: acceptable on-wire sizes per local path (WDS3 and
         * legacy WDS2). A remote file whose known size is not acceptable is
         * a conflict (edited since upload).
         */
        expectedRemoteSizes: Map<String, List<Long>> = emptyMap(),
    ): SyncPlan {
        fun visible(path: String): Boolean =
            ExtensionFilter.matches(path, includeExtensions, excludeExtensions)

        val localMap = locals.filter { visible(it.relativePath) }
            .associateBy { it.relativePath }
        val remoteMap = remotes.filter { visible(it.relativePath) }
            .associateBy { it.relativePath }

        val conflicts = mutableListOf<String>()
        for ((path, local) in localMap) {
            val remote = remoteMap[path] ?: continue
            val expected = expectedRemoteSizes[path]
            val isConflict = when {
                encrypted && expected != null -> remote.size >= 0 && remote.size !in expected
                encrypted -> false // encrypted without expectation: presence = in sync
                local.size < 0 || remote.size < 0 -> false // unknown: presence = in sync
                else -> local.size != remote.size
            }
            if (isConflict) conflicts += path
        }
        val conflictSet = conflicts.toSet()

        val uploads = if (mode == SyncMode.DOWNLOAD_ONLY) emptyList() else
            localMap.keys.filter { it !in remoteMap && it !in conflictSet }.sorted()

        val downloads = if (mode == SyncMode.UPLOAD_ONLY) emptyList() else
            remoteMap.keys.filter { path ->
                if (path in localMap || path in conflictSet) return@filter false
                // Expired tombstone: don't re-download the just-deleted copy
                // while the remote file is unchanged (or its size is unknown).
                // A known size that differs means another device wrote a new
                // version: download it.
                val tombstoneSize = tombstones[path]
                val remoteSize = remoteMap[path]?.size ?: -1L
                if (tombstoneSize != null && (remoteSize < 0 || tombstoneSize == remoteSize)) {
                    return@filter false
                }
                true
            }.sorted()

        return SyncPlan(
            uploads = uploads,
            downloads = downloads,
            conflicts = conflicts.sorted(),
        )
    }
}
