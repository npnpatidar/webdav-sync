package com.webdavsync.sync

import android.content.Context
import androidx.core.net.toUri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLDecoder

/**
 * Abstraction over local file access so SyncEngine's logic (transfers,
 * expiry, record bookkeeping) is testable on the JVM with a fake, while
 * [SafLocalFs] provides the real Storage Access Framework implementation.
 */
interface FsNode {
    val uri: String
    val name: String?
    val isDirectory: Boolean
    val isFile: Boolean
    val size: Long
    val lastModified: Long
    fun exists(): Boolean
}

interface LocalFs {
    /** Root of a persisted SAF tree, or null when unavailable. */
    fun tree(treeUri: String): FsNode?

    /** Document for a single document URI (from a synced record). */
    fun single(uri: String): FsNode?

    fun canRead(node: FsNode): Boolean
    fun children(dir: FsNode): List<FsNode>
    fun openInput(node: FsNode): InputStream?
    fun openOutput(node: FsNode, mode: String): OutputStream?
    fun createFile(parent: FsNode, mime: String, name: String): FsNode?
    fun createDirectory(parent: FsNode, name: String): FsNode?

    /** True when the provider deleted the document. */
    fun delete(node: FsNode): Boolean

    /**
     * Renames [node] to [newName]. Returns true only on success; callers
     * must re-list the parent and verify the resulting display name.
     */
    fun rename(node: FsNode, newName: String): Boolean

    /**
     * Best-effort URI of the document named [name] in the same parent as
     * [node] within [treeUri]. Null when it cannot be derived.
     */
    fun siblingUri(treeUri: String, node: FsNode, name: String): String?

    /** App-private temp file used to spool encrypted/unknown-size uploads. */
    fun spoolFile(prefix: String, suffix: String): File

    /**
     * Optional user-facing guidance when [treeUri] is known but the local
     * filesystem cannot access it (for example Android 14+ partial MediaStore
     * selection). Null falls back to the caller's generic message.
     */
    fun accessHint(treeUri: String): String? = null
}

/** Real SAF implementation backed by [DocumentFile] + ContentResolver. */
class SafLocalFs(context: Context) : LocalFs {

    private val appContext = context.applicationContext
    private val resolver get() = appContext.contentResolver

    private class SafNode(val doc: DocumentFile) : FsNode {
        override val uri: String get() = doc.uri.toString()
        override val name: String? get() = doc.name
        override val isDirectory: Boolean get() = doc.isDirectory
        override val isFile: Boolean get() = doc.isFile
        override val size: Long get() = doc.length()
        override val lastModified: Long get() = doc.lastModified()
        override fun exists(): Boolean = doc.exists()
    }

    private fun FsNode.doc(): DocumentFile = (this as SafNode).doc

    override fun tree(treeUri: String): FsNode? =
        runCatching { DocumentFile.fromTreeUri(appContext, treeUri.toUri()) }.getOrNull()?.let(::SafNode)

    override fun single(uri: String): FsNode? =
        runCatching { DocumentFile.fromSingleUri(appContext, uri.toUri()) }.getOrNull()?.let(::SafNode)

    override fun canRead(node: FsNode): Boolean = runCatching { node.doc().canRead() }.getOrDefault(false)

    override fun children(dir: FsNode): List<FsNode> =
        try {
            dir.doc().listFiles().map(::SafNode)
        } catch (e: Exception) {
            throw IOException(
                "Cannot list local folder '${dir.name ?: dir.uri}': ${e.message ?: e.javaClass.simpleName}",
                e,
            )
        }

    override fun openInput(node: FsNode): InputStream? =
        runCatching { resolver.openInputStream(node.uri.toUri()) }.getOrNull()

    override fun openOutput(node: FsNode, mode: String): OutputStream? =
        runCatching { resolver.openOutputStream(node.uri.toUri(), mode) }.getOrNull()

    override fun createFile(parent: FsNode, mime: String, name: String): FsNode? =
        runCatching { parent.doc().createFile(mime, name) }.getOrNull()?.let(::SafNode)

    override fun createDirectory(parent: FsNode, name: String): FsNode? =
        runCatching { parent.doc().createDirectory(name) }.getOrNull()?.let(::SafNode)

    override fun delete(node: FsNode): Boolean {
        // SYNC-15: never delete a blank/unsafe name or the rule tree root
        // itself, even if a corrupted record/URI reaches this layer.
        if (!SafetyPaths.isSafeLocalDeleteUri(node.uri, node.name)) return false
        return runCatching { node.doc().delete() }.getOrDefault(false)
    }

    override fun rename(node: FsNode, newName: String): Boolean =
        runCatching { node.doc().renameTo(newName) }.getOrDefault(false)

    override fun siblingUri(treeUri: String, node: FsNode, name: String): String? = runCatching {
        val docId = DocumentsContract.getDocumentId(node.uri.toUri())
        val parent = docId.substringBeforeLast('/', "")
        val newId = if (parent.isEmpty()) name else "$parent/$name"
        DocumentsContract.buildDocumentUriUsingTree(treeUri.toUri(), newId).toString()
    }.getOrNull()

    override fun spoolFile(prefix: String, suffix: String): File =
        File.createTempFile(prefix, suffix, appContext.cacheDir)
}

/** Minimal pure extension → MIME map for created local files (JVM-testable). */
object MimeTypes {
    fun of(fileName: String): String = when (ExtensionFilter.extensionOf(fileName)) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "heic", "heif" -> "image/heic"
        "avif" -> "image/avif"
        "bmp" -> "image/bmp"
        "tif", "tiff" -> "image/tiff"
        "svg" -> "image/svg+xml"
        "pdf" -> "application/pdf"
        "txt", "log", "md" -> "text/plain"
        "json" -> "application/json"
        "xml" -> "application/xml"
        "zip" -> "application/zip"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "mp4", "m4v" -> "video/mp4"
        "mov" -> "video/quicktime"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "3gp" -> "video/3gpp"
        "3g2" -> "video/3gpp2"
        "mts", "m2ts" -> "video/mp2t"
        "csv" -> "text/csv"
        else -> "application/octet-stream"
    }
}

/**
 * Pure document-identity / record-membership helpers (no Android imports, so
 * unit-testable on the JVM).
 */
object EngineRules {

    /** Decoded document id from a SAF URI: after "/document/" (or the last segment). */
    fun docIdOf(uriString: String): String {
        val marker = "/document/"
        val raw = if (marker in uriString) uriString.substringAfterLast(marker) else uriString.substringAfterLast('/')
        return runCatching { URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrDefault(raw)
    }

    /**
     * Identity of the physical document behind a local URI. Path-like SAF
     * ids ("primary:DCIM/Camera/x.jpg") are identical no matter which tree
     * grant the URI was built from, so records from two rules covering
     * nested folders resolve to the same identity. Opaque providers fall
     * back to the full URI.
     */
    fun docIdentity(localUri: String): String {
        val docId = docIdOf(localUri)
        if (docId.contains(':') || docId.contains('/')) return "doc:$docId"
        // Opaque provider document id: include the provider authority but
        // NOT the tree grant, so the same document reached through nested
        // tree grants still resolves to one identity.
        val authority = runCatching { java.net.URI(localUri).authority }.getOrNull().orEmpty()
        return "uri:$authority|$docId"
    }

    /**
     * Does [record] still belong to [rule] (folder, extension/glob/regex path
     * filters, recursion)? Used to prune stale records; only drops when a
     * path-based mismatch is certain (opaque SAF ids that cannot be compared
     * are kept). Size/modified-time filters are not evaluated against the
     * historical record snapshot: the planner applies those per run and
     * filtered-out records stay untouched/inert (filter edits change
     * [RuleIdentity] and clear records at save time).
     */
    fun recordBelongsToRule(record: com.webdavsync.data.SyncedFileRecord, rule: com.webdavsync.data.FolderRule): Boolean =
        recordBelongsToRule(record, rule, FileFilter.fromRule(rule))

    /** Same as above with a prebuilt filter (avoids recompiling patterns per record). */
    fun recordBelongsToRule(
        record: com.webdavsync.data.SyncedFileRecord,
        rule: com.webdavsync.data.FolderRule,
        filter: FileFilter,
    ): Boolean {
        if (!filter.matchesPath(record.relativePath)) {
            return false
        }
        if (!rule.recursive && record.relativePath.contains('/')) return false
        if (record.localUri == rule.localTreeUri) return true
        val treeId = RuleOverlap.treeId(rule.localTreeUri)
        if (treeId != null && rule.localTreeUri.contains("/tree/") &&
            (treeId.contains(':') || treeId.contains('/'))
        ) {
            val docId = docIdOf(record.localUri)
            return docId == treeId || docId.startsWith("$treeId/")
        }
        // Opaque provider: cannot tell — keep the record.
        return true
    }

    /** Another enabled rule (not a tombstone) still references the same physical document. */
    fun otherRuleNeedsDocument(
        record: com.webdavsync.data.SyncedFileRecord,
        ruleId: String,
        synced: List<com.webdavsync.data.SyncedFileRecord>,
        allRules: List<com.webdavsync.data.FolderRule>,
        nowMs: Long,
    ): Boolean {
        val identity = docIdentity(record.localUri)
        return synced.any { other ->
            other.ruleId != ruleId &&
                !other.tombstone &&
                docIdentity(other.localUri) == identity &&
                run {
                    val otherRule = allRules.firstOrNull { it.id == other.ruleId }
                    otherRule != null && otherRule.enabled &&
                        (otherRule.deleteAfterDays <= 0 ||
                            !SyncConstraints.isExpired(other.syncedAtEpochMs, otherRule.deleteAfterDays, nowMs))
                }
        }
    }
}
