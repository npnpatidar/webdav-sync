package com.webdavsync.sync

import com.webdavsync.data.FolderRule
import com.webdavsync.data.MediaStoreSource
import com.webdavsync.data.ServerProfile
import java.net.URLDecoder

/**
 * Save-time validation for overlapping rules (pure, unit-testable).
 *
 * Two enabled rules conflict when they can move the same file:
 * - local trees that are the same or nested: same SAF tree, or one rule's
 *   tree is an ancestor of the other's and the ancestor rule is recursive
 *   (e.g. /DCIM recursive vs /DCIM/Camera) — with overlapping filters;
 * - same server + same or nested remote directory (ancestor rule recursive)
 *   with overlapping filters — two local files could map to the same
 *   remote object path;
 * - any of the above with overlapping extension filters.
 *
 * The same folder in several rules stays allowed with disjoint filters
 * (e.g. jpg -> /photos, pdf -> /docs). Opaque SAF providers whose tree IDs
 * are not path-like can only be compared for equality.
 *
 * Advanced filters (glob/regex path patterns, size/date bounds) are not
 * analysed for disjointness here: overlap checks stay conservative and only
 * report conflict when extension filters can match the same file. Because
 * extension filtering is ANDed with every advanced filter, two rules with
 * disjoint extensions still cannot move the same file, and rules with
 * overlapping extensions remain flagged even if advanced filters might be
 * disjoint (false positives are safe; no new false negatives are introduced).
 *
 * MediaStore vs SAF overlap limitation: a MediaStore rule covers a virtual
 * photo/video collection while a SAF rule may point at device folders (for
 * example DCIM) containing the same physical files. These are treated as
 * distinct local sources here (no save-time conflict), so the UI documents the
 * limitation and MediaStore delete-after-sync expiry is conservatively skipped
 * while any other enabled rule exists.
 */
object RuleOverlap {

    private fun normalized(list: List<String>): Set<String> =
        list.mapNotNull { ExtensionFilter.normalizeExtension(it) }.toSet()

    /** True when some file name (with or without extension) matches both filters. */
    fun extensionsOverlap(
        aInclude: List<String>, aExclude: List<String>,
        bInclude: List<String>, bExclude: List<String>,
    ): Boolean {
        val aInc = normalized(aInclude)
        val aExc = normalized(aExclude)
        val bInc = normalized(bInclude)
        val bExc = normalized(bExclude)

        // Extensionless files match only when both includes are empty.
        if (aInc.isEmpty() && bInc.isEmpty()) return true

        fun matches(inc: Set<String>, exc: Set<String>, ext: String) =
            ext !in exc && (inc.isEmpty() || ext in inc)

        return when {
            aInc.isEmpty() -> bInc.any { matches(aInc, aExc, it) && matches(bInc, bExc, it) }
            bInc.isEmpty() -> aInc.any { matches(aInc, aExc, it) && matches(bInc, bExc, it) }
            else -> (aInc intersect bInc).any { matches(aInc, aExc, it) && matches(bInc, bExc, it) }
        }
    }

    /** Decoded tree id from a SAF tree URI, e.g. "primary:DCIM". */
    fun treeId(treeUri: String): String? {
        if (treeUri.isBlank()) return null
        val marker = "/tree/"
        val idx = treeUri.indexOf(marker)
        if (idx < 0) return treeUri
        var id = treeUri.substring(idx + marker.length)
        val cutDocument = id.indexOf("/document/")
        val cutChildren = id.indexOf("/children")
        val cut = listOf(cutDocument, cutChildren).filter { it >= 0 }.minOrNull()
        if (cut != null) id = id.substring(0, cut)
        return runCatching {
            URLDecoder.decode(id.replace("+", "%2B"), "UTF-8")
        }.getOrDefault(id)
    }

    /** "" is the root and therefore an ancestor of any non-empty path. */
    private fun isSameOrAncestor(ancestor: String, descendant: String): Boolean =
        ancestor == descendant ||
            ancestor.isEmpty() ||
            descendant.startsWith("$ancestor/")

    private fun looksLikeHierarchyPath(id: String): Boolean = id.contains(':') || id.contains('/')

    /**
     * Account identity for overlap checks: two profiles pointing at the same
     * server URL + username are the same account (two rules through them can
     * write the same remote file), so compare the account, not just profileId.
     */

    /** MediaStore source for a rule (model field, or legacy sentinel tree URI). */
    private fun mediaStoreSourceOf(rule: FolderRule): MediaStoreSource? =
        rule.mediaStoreSource ?: MediaStoreSource.fromTreeUri(rule.localTreeUri)

    /** True when two MediaStore sources share at least one photo/video collection. */
    private fun mediaSourcesOverlap(a: MediaStoreSource, b: MediaStoreSource): Boolean =
        (a.includesImages && b.includesImages) || (a.includesVideos && b.includesVideos)

    private fun accountKey(profileId: String, profiles: List<ServerProfile>): String {
        val profile = profiles.firstOrNull { it.id == profileId } ?: return "id:$profileId"
        return "acct:${profile.baseUrl.trim().trimEnd('/').lowercase()}|${profile.username.trim()}"
    }

    /** True when two profile snapshots point at the same account (URL + username). */
    fun sameProfileAccount(a: ServerProfile, b: ServerProfile): Boolean =
        a.id == b.id &&
            a.baseUrl.trim().trimEnd('/').lowercase() == b.baseUrl.trim().trimEnd('/').lowercase() &&
            a.username.trim() == b.username.trim()

    fun sameAccount(a: FolderRule, b: FolderRule, profiles: List<ServerProfile> = emptyList()): Boolean =
        a.profileId == b.profileId || accountKey(a.profileId, profiles) == accountKey(b.profileId, profiles)

    fun rulesConflict(
        a: FolderRule,
        b: FolderRule,
        profiles: List<ServerProfile> = emptyList(),
    ): Boolean {
        if (a.id == b.id || !a.enabled || !b.enabled) return false
        if (!extensionsOverlap(
                a.includeExtensions, a.excludeExtensions,
                b.includeExtensions, b.excludeExtensions,
            )
        ) {
            return false
        }

        // --- local trees ---
        val aMedia = mediaStoreSourceOf(a)
        val bMedia = mediaStoreSourceOf(b)
        if (aMedia != null || bMedia != null) {
            // MediaStore sources cover virtual photo/video collections; a SAF
            // tree and a MediaStore collection are distinct local sources.
            if (aMedia != null && bMedia != null && mediaSourcesOverlap(aMedia, bMedia)) return true
        } else {
            val aTree = treeId(a.localTreeUri)
            val bTree = treeId(b.localTreeUri)
            if (aTree != null && bTree != null) {
                if (aTree == bTree) return true
                if (looksLikeHierarchyPath(aTree) && looksLikeHierarchyPath(bTree)) {
                    if (isSameOrAncestor(aTree, bTree) && a.recursive) return true
                    if (isSameOrAncestor(bTree, aTree) && b.recursive) return true
                }
            }
        }

        // --- remote directories (same server account) ---
        if (sameAccount(a, b, profiles)) {
            val aRemote = WebDavPaths.normalizeRemotePath(a.remotePath)
            val bRemote = WebDavPaths.normalizeRemotePath(b.remotePath)
            if (aRemote == bRemote) return true
            if (isSameOrAncestor(aRemote, bRemote) && a.recursive) return true
            if (isSameOrAncestor(bRemote, aRemote) && b.recursive) return true
        }
        return false
    }

    /** Names of existing enabled rules that [candidate] would conflict with. */
    fun conflictsWith(
        candidate: FolderRule,
        existing: List<FolderRule>,
        profiles: List<ServerProfile> = emptyList(),
    ): List<String> =
        existing.filter { rulesConflict(candidate, it, profiles) }.map { it.name }
}

/**
 * Identity-defining fields of a rule: changing any of them invalidates the
 * rule's synced-file records/tombstones (folder, account, remote directory,
 * extension/glob/regex/size/date filters, recursion, encryption mode). Glob
 * pattern lists compare as normalized order-insensitive sets (reordering or
 * de-duplicating patterns keeps identity); regex strings compare verbatim.
 * Name, passphrase (handled separately: a new passphrase also clears
 * records), enabled flag, expiry days and transport-only opt-ins such as
 * `FolderRule.useSyncCollection` (RFC 6578 incremental listings; default off;
 * toggling keeps synced records while the Store clears the device-local
 * listing snapshot/token) do not change which files are tracked.
 */
object RuleIdentity {
    /**
     * Normalized order-insensitive pattern sets (leading '/' stripped,
     * duplicates/order ignored; whitespace is significant, and blank-only
     * patterns are kept verbatim so adding one changes identity/fails
     * validation).
     */
    private fun patternSet(patterns: List<String>): Set<String> =
        patterns.map { FileFilter.normalizePattern(it) ?: it }.toSet()

    fun sameIdentity(a: FolderRule, b: FolderRule): Boolean =
        a.profileId == b.profileId &&
            a.localTreeUri == b.localTreeUri &&
            a.mediaStoreSource == b.mediaStoreSource &&
            WebDavPaths.normalizeRemotePath(a.remotePath) == WebDavPaths.normalizeRemotePath(b.remotePath) &&
            a.includeExtensions.mapNotNull { ExtensionFilter.normalizeExtension(it) }.toSet() ==
            b.includeExtensions.mapNotNull { ExtensionFilter.normalizeExtension(it) }.toSet() &&
            a.excludeExtensions.mapNotNull { ExtensionFilter.normalizeExtension(it) }.toSet() ==
            b.excludeExtensions.mapNotNull { ExtensionFilter.normalizeExtension(it) }.toSet() &&
            patternSet(a.includePatterns) == patternSet(b.includePatterns) &&
            patternSet(a.excludePatterns) == patternSet(b.excludePatterns) &&
            a.includeRegex == b.includeRegex &&
            a.excludeRegex == b.excludeRegex &&
            a.minFileSizeBytes == b.minFileSizeBytes &&
            a.maxFileSizeBytes == b.maxFileSizeBytes &&
            a.modifiedAfterEpochMs == b.modifiedAfterEpochMs &&
            a.modifiedBeforeEpochMs == b.modifiedBeforeEpochMs &&
            a.recursive == b.recursive &&
            a.includeHidden == b.includeHidden &&
            a.encryptionEnabled == b.encryptionEnabled &&
            a.encryptFilenames == b.encryptFilenames &&
            a.padEncryptedSizes == b.padEncryptedSizes &&
            a.encryptFolderNames == b.encryptFolderNames &&
            a.encryptedPassphrase == b.encryptedPassphrase
}
