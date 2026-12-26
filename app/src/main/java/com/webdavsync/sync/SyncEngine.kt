package com.webdavsync.sync

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import com.webdavsync.crypto.FileCrypto
import com.webdavsync.crypto.KeystoreCrypto
import com.webdavsync.data.AppState
import com.webdavsync.data.FolderRule
import com.webdavsync.data.Store
import com.webdavsync.data.SyncMode
import com.webdavsync.data.SyncedFileRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okio.BufferedSink
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

data class RunSummary(
    val uploaded: Int = 0,
    val downloaded: Int = 0,
    val conflicts: Int = 0,
    val deletedExpired: Int = 0,
    val errors: Int = 0,
    /** True when a manual run overlapped a running one and was skipped. */
    val skippedBusy: Boolean = false,
    val messages: List<String> = emptyList(),
)

/**
 * Executes folder rules against WebDAV. Transfers stream (never whole files
 * in memory); encrypted and unknown-length uploads spool to a cache temp
 * file. Downloads land in a temp SAF file, are size/tag-verified, then
 * moved into place, so an interrupted transfer never leaves a partial file
 * under the real name. Records are written only after a verified transfer.
 *
 * No remote file is ever deleted by the engine — a failed upload's partial
 * is left for the next run to surface as a logged conflict, because it
 * might be another device's complete copy.
 *
 * Delete-after-sync is deliberately conservative; the local file is
 * deleted only when ALL hold:
 * - the rule's deleteAfterDays > 0 and the record is old enough,
 * - no other enabled rule still needs the document,
 * - this run did not fail, conflict or skip (protected path) on the file,
 * - the remote listing still contains the file with exactly the remote
 *   size recorded at sync time (remote copy confirmed intact),
 * - the local file still matches the size + mtime recorded at sync time.
 * On success the record is kept as a tombstone so download modes do not
 * pull the just-deleted file straight back while the remote is unchanged.
 */
class SyncEngine(
    context: Context,
    private val store: Store,
) {

    private val appContext = context.applicationContext

    /**
     * [ignoredState] is accepted for call-site convenience but deliberately
     * not used: state is reloaded under the single-flight lock, so a manual
     * run can never overwrite records written by a just-finished worker run
     * (or vice versa) with a stale UI snapshot.
     *
     * One shared [SyncedFileRecord] list is carried across all rules of the
     * run and saved after every rule — a per-rule copy of the same snapshot
     * would let a later rule clobber earlier rules' records/tombstones.
     */
    suspend fun runAll(ignoredState: AppState? = null): RunSummary =
        withContext(Dispatchers.IO) {
            if (!runMutex.tryLock()) {
                return@withContext RunSummary(
                    skippedBusy = true,
                    messages = listOf("A sync is already running — this run was skipped."),
                )
            }
            try {
                val state = store.load()
                val synced = state.syncedFiles.toMutableList()
                var total = RunSummary()
                for (rule in state.rules.filter { it.enabled }) {
                    val result = runCatching { runRule(rule, state, synced) }
                        .getOrElse { e ->
                            store.addLog(
                                store.newLog(
                                    title = "Sync failed: ${rule.name}",
                                    message = e.message ?: e.toString(),
                                    success = false,
                                ),
                            )
                            RunSummary(errors = 1, messages = listOf("${rule.name}: ${e.message}"))
                        }
                    total = total.copy(
                        uploaded = total.uploaded + result.uploaded,
                        downloaded = total.downloaded + result.downloaded,
                        conflicts = total.conflicts + result.conflicts,
                        deletedExpired = total.deletedExpired + result.deletedExpired,
                        errors = total.errors + result.errors,
                        messages = total.messages + result.messages,
                    )
                }
                total
            } finally {
                runMutex.unlock()
            }
        }

    private data class LocalFile(
        val relativePath: String,
        val size: Long,
        val uri: Uri,
        val lastModified: Long = 0L,
    )

    /**
     * Defensive pruning of records that no longer belong to the rule's
     * current folder/filters (rule edits also clear records in the UI).
     * Only drops when a mismatch can actually be determined.
     */
    private fun recordBelongsToRule(record: SyncedFileRecord, rule: FolderRule): Boolean {
        if (!ExtensionFilter.matches(
                record.relativePath, rule.includeExtensions, rule.excludeExtensions,
            )
        ) {
            return false
        }
        if (!rule.recursive && record.relativePath.contains('/')) return false
        if (record.localUri == rule.localTreeUri) return true
        val docId = Uri.parse(record.localUri).lastPathSegment
        val treeId = RuleOverlap.treeId(rule.localTreeUri)
        if (docId != null && treeId != null && rule.localTreeUri.contains("/tree/") &&
            (treeId.contains(':') || treeId.contains('/'))
        ) {
            // Path-like SAF ids (e.g. "primary:DCIM/photo.jpg"): must sit under the tree.
            return docId == treeId || docId.startsWith("$treeId/")
        }
        // Opaque provider: cannot tell — keep the record.
        return true
    }

    private suspend fun runRule(
        rule: FolderRule,
        state: AppState,
        synced: MutableList<SyncedFileRecord>,
    ): RunSummary {
        val profile = state.profiles.firstOrNull { it.id == rule.profileId }
            ?: return RunSummary(errors = 1, messages = listOf("${rule.name}: server profile missing"))
        val password = KeystoreCrypto.decrypt(profile.encryptedPassword)
        val passphrase = if (rule.encryptionEnabled) {
            KeystoreCrypto.decrypt(rule.encryptedPassphrase)
        } else ""
        if (rule.encryptionEnabled && passphrase.isBlank()) {
            return RunSummary(errors = 1, messages = listOf("${rule.name}: encryption passphrase missing"))
        }

        // Drop records that no longer belong to this rule before doing anything.
        synced.removeAll { it.ruleId == rule.id && !recordBelongsToRule(it, rule) }

        val client = WebDavClient(profile.baseUrl, profile.username, password)
        // Never MKCOL for download-only rules: the share may be read-only.
        if (rule.mode != SyncMode.DOWNLOAD_ONLY) {
            client.ensureCollection(rule.remotePath)
        }

        val root = DocumentFile.fromTreeUri(appContext, Uri.parse(rule.localTreeUri))
            ?: return RunSummary(errors = 1, messages = listOf("${rule.name}: local folder unavailable"))
        if (!root.canRead()) {
            return RunSummary(
                errors = 1,
                messages = listOf("${rule.name}: local folder not readable (re-pick it)"),
            )
        }

        val locals = collectLocalFiles(root, rule.recursive)
        val remotes = listRemoteFiles(client, rule)
        val remoteByPath = remotes.associate { it.relativePath to it.size }
        val tombstones = synced
            .filter { it.ruleId == rule.id && it.tombstone }
            .associate { it.relativePath to it.remoteSize }
        val plan = Planner.plan(
            mode = rule.mode,
            locals = locals.map { LocalEntry(it.relativePath, it.size) },
            remotes = remotes,
            includeExtensions = rule.includeExtensions,
            excludeExtensions = rule.excludeExtensions,
            encrypted = rule.encryptionEnabled,
            tombstones = tombstones,
            expectedRemoteSizes = if (rule.encryptionEnabled) {
                locals.filter { it.size >= 0 }
                    .associate { it.relativePath to FileCrypto.encryptedSize(it.size) }
            } else {
                emptyMap()
            },
        )

        val localByPath = locals.associateBy { it.relativePath }
        // Prune tombstones whose remote file is gone in this full listing:
        // they no longer need to suppress a re-download.
        val remotePaths = remoteByPath.keys
        synced.removeAll { record ->
            record.ruleId == rule.id && record.tombstone && record.relativePath !in remotePaths
        }

        var uploaded = 0
        var downloaded = 0
        var errors = 0
        val messages = mutableListOf<String>()
        // Paths that must NOT be expiry-deleted after this run.
        val protectedPaths = mutableSetOf<String>()
        protectedPaths += plan.conflicts

        for (relativePath in plan.uploads) {
            val local = localByPath[relativePath] ?: continue
            try {
                val remoteSize = uploadFile(client, rule, local, passphrase)
                upsertSynced(
                    synced, rule, local.relativePath, local.uri.toString(), "UPLOAD",
                    localSize = local.size, localModified = local.lastModified,
                    remoteSize = remoteSize,
                )
                uploaded++
            } catch (e: Exception) {
                errors++
                protectedPaths += relativePath
                messages += "${rule.name}: upload $relativePath failed: ${e.message}"
            }
        }

        for (relativePath in plan.downloads) {
            try {
                val result = downloadFile(
                    client, rule, root, relativePath, passphrase,
                    expectedRemoteSize = remoteByPath[relativePath],
                )
                upsertSynced(
                    synced, rule, relativePath, result.uri.toString(), "DOWNLOAD",
                    localSize = result.localSize, localModified = result.localModified,
                    remoteSize = remoteByPath[relativePath] ?: result.remoteSize,
                )
                downloaded++
            } catch (e: Exception) {
                errors++
                protectedPaths += relativePath
                messages += "${rule.name}: download $relativePath failed: ${e.message}"
            }
        }

        for (relativePath in plan.conflicts) {
            messages += "${rule.name}: conflict (kept both sides) $relativePath"
        }

        val deletedExpired = deleteExpiredLocalFiles(
            rule, synced, messages, state.rules, remoteByPath, protectedPaths,
        )
        store.saveSyncedFiles(synced.toList())

        val summary = RunSummary(
            uploaded = uploaded,
            downloaded = downloaded,
            conflicts = plan.conflicts.size,
            deletedExpired = deletedExpired,
            errors = errors,
            messages = messages,
        )
        store.addLog(
            store.newLog(
                title = "Sync: ${rule.name}",
                message = buildString {
                    append("Uploaded $uploaded, downloaded $downloaded, ")
                    append("conflicts ${plan.conflicts.size}, expired-deleted $deletedExpired, errors $errors")
                    messages.take(5).forEach { append("\n• $it") }
                },
                // Conflicts are surfaced as failures in the log so the
                // Errors filter shows them — they need the user's attention.
                success = errors == 0 && plan.conflicts.isEmpty(),
            ),
        )
        return summary
    }

    // -- local -------------------------------------------------------------

    private fun collectLocalFiles(root: DocumentFile, recursive: Boolean): List<LocalFile> {
        val out = mutableListOf<LocalFile>()
        fun walk(dir: DocumentFile, prefix: String) {
            for (child in dir.listFiles()) {
                val name = child.name ?: continue
                if (name.startsWith(".")) continue // skip hidden files/dirs (same on remote)
                val relative = prefix + name
                when {
                    child.isDirectory -> if (recursive) walk(child, "$relative/")
                    child.isFile -> out += LocalFile(
                        relative, child.length(), child.uri, child.lastModified(),
                    )
                }
            }
        }
        walk(root, "")
        return out
    }

    private fun ensureLocalDir(root: DocumentFile, relativeDir: String): DocumentFile {
        var current = root
        val normalized = WebDavPaths.normalizeRemotePath(relativeDir)
        if (normalized.isEmpty()) return current
        for (segment in normalized.split('/')) {
            val existing = current.listFiles().firstOrNull {
                it.isDirectory && it.name == segment
            }
            current = existing ?: current.createDirectory(segment)
                ?: throw IOException("Cannot create local folder $segment")
        }
        return current
    }

    // -- remote --------------------------------------------------------------

    private fun listRemoteFiles(client: WebDavClient, rule: FolderRule): List<RemoteEntry> {
        val files = mutableListOf<RemoteEntry>()
        val seenDirs = mutableSetOf("")
        val queue = ArrayDeque<String>()
        queue.add("")
        while (queue.isNotEmpty()) {
            val relativeDir = queue.removeFirst()
            val requestedRemote = joinPaths(rule.remotePath, relativeDir)
            val selfPath = client.decodedServerPath(requestedRemote).trimEnd('/')
            for (entry in client.list(requestedRemote)) {
                val entryPath = entry.decodedPath.trimEnd('/')
                // Exact comparison only: a child literally named like the
                // collection ("/photos/photos") must not be mistaken for it.
                if (entryPath == selfPath) continue
                val rawName = entry.fileName
                if (rawName.isEmpty() || rawName.startsWith(".")) continue
                val logicalName = WebDavPaths.logicalFileName(rawName, rule.encryptionEnabled)
                val relativePath = if (relativeDir.isEmpty()) logicalName else "$relativeDir/$logicalName"
                if (entry.isCollection) {
                    if (rule.recursive && relativePath !in seenDirs) {
                        seenDirs += relativePath
                        queue.add(relativePath)
                    }
                } else {
                    files += RemoteEntry(relativePath, entry.size)
                }
            }
        }
        return files.distinctBy { it.relativePath }
    }

    // -- transfers -----------------------------------------------------------

    /** Returns the remote (on-wire) size, after verifying it where possible. */
    private fun uploadFile(
        client: WebDavClient,
        rule: FolderRule,
        local: LocalFile,
        passphrase: String,
    ): Long {
        val dirPart = local.relativePath.substringBeforeLast('/', "")
        val baseName = local.relativePath.substringAfterLast('/')
        val remoteDir = joinPaths(rule.remotePath, dirPart)
        client.ensureCollection(remoteDir)
        val remotePath = joinPaths(
            remoteDir,
            WebDavPaths.remoteFileName(baseName, rule.encryptionEnabled),
        )

        // Encrypted uploads always spool (known ciphertext length); plain
        // uploads spool only when the provider does not report a size.
        val expectedRemoteSize: Long
        if (rule.encryptionEnabled || local.size < 0) {
            val tmp = File.createTempFile("wds-upload-", if (rule.encryptionEnabled) ".enc" else ".bin", appContext.cacheDir)
            try {
                val input = appContext.contentResolver.openInputStream(local.uri)
                    ?: throw IOException("Cannot open ${local.relativePath}")
                if (rule.encryptionEnabled) {
                    input.use { FileOutputStream(tmp).use { out -> FileCrypto.encrypt(it, out, passphrase) } }
                } else {
                    input.use { inp -> FileOutputStream(tmp).use { out -> inp.copyTo(out) } }
                }
                expectedRemoteSize = tmp.length()
                client.put(remotePath, tmp.asRequestBody("application/octet-stream".toMediaTypeOrNull()))
            } finally {
                tmp.delete()
            }
        } else {
            expectedRemoteSize = local.size
            val body = object : RequestBody() {
                override fun contentType() = "application/octet-stream".toMediaTypeOrNull()
                override fun contentLength(): Long = local.size
                override fun writeTo(sink: BufferedSink) {
                    val input = appContext.contentResolver.openInputStream(local.uri)
                        ?: throw IOException("Cannot open ${local.relativePath}")
                    input.use { it.copyTo(sink.outputStream()) }
                }
            }
            client.put(remotePath, body)
        }

        // Verify after PUT. A mismatch must not be recorded as synced; the
        // remote object is deliberately NOT deleted (it may be another
        // device's complete copy that landed after our PUT).
        when (val head = client.head(remotePath)) {
            is HeadResult.Size -> if (head.bytes != expectedRemoteSize) {
                throw IOException(
                    "upload verification failed (remote ${head.bytes}, expected $expectedRemoteSize)",
                )
            }
            is HeadResult.Encoded -> Unit // size untrusted but object is there
            is HeadResult.Unsupported -> Unit // server does not implement HEAD
            is HeadResult.Failed -> throw IOException(
                "upload verification failed (${head.reason})",
            )
        }

        // Changed-during-upload guard: if the file was edited while we were
        // reading it, the remote copy may be a torn mix — don't record it as
        // synced (next run surfaces a conflict). Only possible when the
        // provider reported a size up front (spooled reads are a snapshot).
        if (!rule.encryptionEnabled && local.size >= 0) {
            val after = runCatching {
                DocumentFile.fromSingleUri(appContext, local.uri)
            }.getOrNull()
            if (after == null || !SyncConstraints.isUnchanged(
                    local.size, after.length(), local.lastModified, after.lastModified(),
                )
            ) {
                throw IOException("file changed during upload: ${local.relativePath}")
            }
        }
        return expectedRemoteSize
    }

    private data class DownloadedFile(
        val uri: Uri,
        val localSize: Long,
        val localModified: Long = 0L,
        val remoteSize: Long,
    )

    private fun downloadFile(
        client: WebDavClient,
        rule: FolderRule,
        root: DocumentFile,
        relativePath: String,
        passphrase: String,
        expectedRemoteSize: Long?,
    ): DownloadedFile {
        val dirPart = relativePath.substringBeforeLast('/', "")
        val baseName = relativePath.substringAfterLast('/')
        val remotePath = joinPaths(
            rule.remotePath,
            dirPart,
            WebDavPaths.remoteFileName(baseName, rule.encryptionEnabled),
        )
        val parent = ensureLocalDir(root, dirPart)
        val mime = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(ExtensionFilter.extensionOf(baseName))
            ?: "application/octet-stream"

        // Land in a temp sibling first; only a verified complete file is
        // moved under the real name.
        val tempName = ".wds-part-$baseName"
        parent.listFiles().firstOrNull { it.isFile && it.name == tempName }?.delete()
        val temp = parent.createFile(mime, tempName)
            ?: throw IOException("Cannot create temp file for $baseName")
        try {
            val output = appContext.contentResolver.openOutputStream(temp.uri, "wt")
                ?: throw IOException("Cannot write temp file for $baseName")
            val body = client.openGet(remotePath)
            try {
                output.use { out ->
                    if (rule.encryptionEnabled) {
                        // GCM tag verification happens chunk-by-chunk before
                        // any plaintext is written.
                        FileCrypto.decrypt(body.byteStream(), out, passphrase)
                    } else {
                        body.byteStream().copyTo(out)
                    }
                }
            } finally {
                body.close()
            }

            // Unknown remote size (-1) is not verifiable; encrypted files
            // are verified by their GCM tags/terminal chunk instead.
            if (!rule.encryptionEnabled && expectedRemoteSize != null &&
                expectedRemoteSize >= 0 && temp.length() != expectedRemoteSize
            ) {
                throw IOException("download size mismatch for $baseName")
            }
            val localSize = temp.length()

            // Race guard: the planner only downloads absent files, so a file
            // with the real name appearing now is somebody else's new data.
            // Never delete/overwrite it — abort; temp is removed in catch.
            if (parent.listFiles().any { it.isFile && it.name == baseName }) {
                throw IOException("target appeared during download, kept existing: $baseName")
            }
            val renamed = runCatching { temp.renameTo(baseName) }.getOrDefault(false)
            if (renamed) {
                val moved = parent.listFiles().firstOrNull { it.isFile && it.name == baseName }
                val uri = moved?.uri ?: deriveSiblingUri(rule, temp.uri, baseName)
                return DownloadedFile(
                    uri, localSize, moved?.lastModified() ?: 0L,
                    remoteSize = expectedRemoteSize ?: localSize,
                )
            }
            // Provider refused rename: copy temp -> target, then drop temp.
            val target = parent.createFile(mime, baseName)
                ?: throw IOException("Cannot create local file $baseName")
            if (target.name != baseName) {
                // Provider auto-renamed our just-created empty file to avoid
                // a clash; it is ours and empty — remove it and abort safely.
                runCatching { target.delete() }
                throw IOException("target appeared during download, kept existing: $baseName")
            }
            try {
                val input = appContext.contentResolver.openInputStream(temp.uri)
                    ?: throw IOException("Cannot read temp file for $baseName")
                val out = appContext.contentResolver.openOutputStream(target.uri, "wt")
                    ?: throw IOException("Cannot write local file $baseName")
                input.use { inp -> out.use { inp.copyTo(it) } }
            } catch (e: Exception) {
                // Never leave a partial file under the real name.
                runCatching { target.delete() }
                throw e
            }
            temp.delete()
            return DownloadedFile(
                target.uri, localSize, target.lastModified(),
                remoteSize = expectedRemoteSize ?: localSize,
            )
        } catch (e: Exception) {
            runCatching { temp.delete() }
            throw e
        }
    }

    /** Best-effort URI for the renamed sibling when the provider's re-list misses it. */
    private fun deriveSiblingUri(rule: FolderRule, tempUri: Uri, baseName: String): Uri =
        runCatching {
            val tempDocId = DocumentsContract.getDocumentId(tempUri)
            val parentDocId = tempDocId.substringBeforeLast('/', "")
            val newDocId = if (parentDocId.isEmpty()) baseName else "$parentDocId/$baseName"
            DocumentsContract.buildDocumentUriUsingTree(Uri.parse(rule.localTreeUri), newDocId)
        }.getOrDefault(tempUri)

    // -- records / expiry -----------------------------------------------------

    private fun upsertSynced(
        synced: MutableList<SyncedFileRecord>,
        rule: FolderRule,
        relativePath: String,
        localUri: String,
        direction: String,
        localSize: Long,
        localModified: Long = 0L,
        remoteSize: Long,
    ) {
        val index = synced.indexOfFirst {
            it.ruleId == rule.id && (it.localUri == localUri || it.relativePath == relativePath)
        }
        val record = SyncedFileRecord(
            localUri = localUri,
            ruleId = rule.id,
            relativePath = relativePath,
            syncedAtEpochMs = System.currentTimeMillis(),
            direction = direction,
            localSize = localSize,
            localModified = localModified,
            remoteSize = remoteSize,
            tombstone = false,
        )
        if (index >= 0) synced[index] = record else synced += record
    }

    /**
     * See the class comment for the full deletion preconditions. Runs after
     * every transfer of the rule, with the remote listing of this run.
     */
    private fun deleteExpiredLocalFiles(
        rule: FolderRule,
        synced: MutableList<SyncedFileRecord>,
        messages: MutableList<String>,
        allRules: List<FolderRule>,
        remoteByPath: Map<String, Long>,
        protectedPaths: Set<String>,
    ): Int {
        if (rule.deleteAfterDays <= 0) return 0
        val now = System.currentTimeMillis()
        var deleted = 0
        for (i in synced.indices.reversed()) {
            val record = synced[i]
            if (record.ruleId != rule.id || record.tombstone) continue
            if (!SyncConstraints.isExpired(record.syncedAtEpochMs, rule.deleteAfterDays, now)) continue

            val doc = runCatching {
                DocumentFile.fromSingleUri(appContext, Uri.parse(record.localUri))
            }.getOrNull()
            try {
                if (doc == null || !doc.exists()) {
                    // Already gone (user deleted it): keep it tombstoned so
                    // download modes don't resurrect it while remote is unchanged.
                    synced[i] = record.copy(tombstone = true)
                    continue
                }

                // Another enabled rule also tracks this document and has
                // not expired it (or never deletes): deleting would break it.
                val blockedByOtherRule = synced.any { other ->
                    other.ruleId != rule.id &&
                        (other.localUri == record.localUri || other.relativePath == record.relativePath) &&
                        run {
                            val otherRule = allRules.firstOrNull { it.id == other.ruleId }
                            otherRule != null && otherRule.enabled &&
                                (otherRule.deleteAfterDays <= 0 ||
                                    !SyncConstraints.isExpired(
                                        other.syncedAtEpochMs, otherRule.deleteAfterDays, now,
                                    ))
                        }
                }
                val decision = SyncConstraints.expiryDecision(
                    remoteListingSize = remoteByPath[record.relativePath],
                    recordedRemoteSize = record.remoteSize,
                    protectedThisRun = record.relativePath in protectedPaths,
                    blockedByOtherRule = blockedByOtherRule,
                    localUnchanged = SyncConstraints.isUnchanged(
                        record.localSize, doc.length(),
                        record.localModified, doc.lastModified(),
                    ),
                )
                when (decision) {
                    ExpiryDecision.KEEP_PROTECTED -> {
                        messages += "${rule.name}: kept ${record.relativePath} (not cleanly synced this run)"
                        continue
                    }
                    ExpiryDecision.KEEP_REMOTE_UNCONFIRMED -> {
                        messages += "${rule.name}: kept ${record.relativePath} (remote copy not confirmed unchanged)"
                        continue
                    }
                    ExpiryDecision.KEEP_OTHER_RULE -> continue
                    ExpiryDecision.KEEP_EDITED -> {
                        messages += "${rule.name}: kept edited file ${record.relativePath} (delete-after-sync skipped)"
                        synced.removeAt(i)
                        continue
                    }
                    ExpiryDecision.DELETE -> Unit
                }
                if (doc.delete()) {
                    deleted++
                    synced[i] = record.copy(tombstone = true)
                }
                // On delete failure keep the record untouched; next run retries.
            } catch (e: Exception) {
                messages += "${rule.name}: expiry delete failed for ${record.relativePath}: ${e.message}"
            }
        }
        return deleted
    }

    private fun joinPaths(vararg parts: String): String =
        WebDavPaths.normalizeRemotePath(parts.joinToString("/") { it.trim('/') })

    companion object {
        private val runMutex = Mutex()
    }
}
