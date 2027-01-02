package com.webdavsync

import com.webdavsync.data.AppState
import com.webdavsync.data.FolderRule
import com.webdavsync.data.LocalHashCacheEntry
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.data.SyncMode
import com.webdavsync.data.SyncStore
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.sync.EngineClock
import com.webdavsync.sync.EngineDeps
import com.webdavsync.sync.EncryptedNames
import com.webdavsync.sync.FsNode
import com.webdavsync.sync.HeadResult
import com.webdavsync.sync.HttpStatusException
import com.webdavsync.data.JournalUpdateResult
import com.webdavsync.data.TransferJournalStore
import com.webdavsync.sync.JournalCompletion
import com.webdavsync.sync.JournalCompletionResult
import com.webdavsync.sync.JournalEncodeResult
import com.webdavsync.sync.JournalMerge
import com.webdavsync.sync.JournalMergeStatus
import com.webdavsync.sync.JournalRuleBinding
import com.webdavsync.sync.JournalState
import com.webdavsync.sync.LocalHashCache
import com.webdavsync.sync.TransferJournal
import com.webdavsync.sync.TransferJournalCodec
import com.webdavsync.sync.TransferJournalHooks
import com.webdavsync.sync.SyncMetrics
import com.webdavsync.sync.LocalFs
import com.webdavsync.sync.PropfindEntry
import com.webdavsync.sync.PutResult
import com.webdavsync.sync.QuotaResult
import com.webdavsync.sync.RangeGetResult
import com.webdavsync.sync.RemoteApi
import com.webdavsync.sync.RemoteStat
import com.webdavsync.sync.ResumeKeyProvider
import com.webdavsync.sync.SecretCrypto
import com.webdavsync.sync.ServerChecksum
import com.webdavsync.sync.SyncLevel
import com.webdavsync.sync.SyncCollectionLimits
import com.webdavsync.sync.SyncCollectionReportResult
import com.webdavsync.sync.SyncCollectionFallbackReason
import com.webdavsync.sync.SyncTokenFetchResult
import com.webdavsync.sync.SyncTokenUnavailableReason
import com.webdavsync.sync.SyncListingBinding
import com.webdavsync.sync.SyncListingCodec
import com.webdavsync.sync.SyncListingDecodeResult
import com.webdavsync.sync.SyncListingIdentity
import com.webdavsync.sync.SyncListingState
import com.webdavsync.sync.SyncListingStoreCodec
import com.webdavsync.sync.WebDavPaths
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.buffer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLDecoder
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.SecretKey

/** URL-encodes every byte like Android's DocumentsContract ids (spaces => %20). */
fun pctEncode(value: String): String =
    value.toByteArray(Charsets.UTF_8).joinToString("") { "%${"%02X".format(it.toInt() and 0xFF)}" }

fun pctDecode(value: String): String =
    runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)

/**
 * In-memory SAF-like local filesystem for engine tests. Node URIs mirror real
 * external-storage document URIs so EngineRules identity logic is exercised.
 */
class FakeLocalFs : LocalFs {
    inner class Node(
        val treeId: String,
        override var name: String,
        var parent: Node?,
        var isDirectoryFlag: Boolean,
        var existsFlag: Boolean = true,
    ) : FsNode {
        var content: ByteArray = ByteArray(0)
        var sizeUnknown: Boolean = false
        var reportedSize: Long? = null
        var reportedModified: Long? = null
        var modified: Long = 1_000L

        val docId: String
            get() {
                val p = parent
                return if (p == null) treeId else "${p.docId}/$name"
            }

        override val uri: String
            get() = treeUriFor(treeId) + "/document/" + pctEncode(docId)
        override val isDirectory: Boolean get() = isDirectoryFlag && existsFlag
        override val isFile: Boolean get() = !isDirectoryFlag && existsFlag
        override val size: Long
            get() = when {
                !existsFlag -> 0L
                isDirectoryFlag -> 0L
                reportedSize != null -> reportedSize!!
                sizeUnknown -> -1L
                else -> content.size.toLong()
            }
        override val lastModified: Long get() = reportedModified ?: modified
        override fun exists(): Boolean = existsFlag
    }

    val allNodes = ArrayList<Node>()
    val roots = LinkedHashMap<String, Node>()
    /** Optional provider clock for mtime of newly created files. */
    var nowProvider: (() -> Long)? = null
    var canReadTrees = true
    var renameSupported = true
    var autoRenameOnClash = false
    var deleteFailsForNames = mutableSetOf<String>()
    var createFileFailsForNames = mutableSetOf<String>()
    var failOpenInputForNames = mutableSetOf<String>()
    var failOpenOutputForNames = mutableSetOf<String>()
    var renameOverride: ((FsNode, String) -> Boolean?)? = null
    var treeAvailable = true
    /** Optional hook to simulate a local provider children() listing failure. */
    var childrenError: ((Node) -> Exception?)? = null
    /** Simulates a SAF provider appending an extension for non-octet MIME creates. */
    var appendExtensionForNonOctetMime = false
    /** Requested (name, mime) pairs passed to createFile in call order. */
    val createdFileMimes = mutableListOf<Pair<String, String>>()
    /** Runs after an output stream closes and writes content to [Node]. */
    var afterOutputClosed: ((Node) -> Unit)? = null
    /** Simulates a SAF provider that ignores "wa" and always truncates on write. */
    var ignoreAppendMode = false
    /** Simulates a local disk/write failure when opening any `.wds-part-*` temp. */
    var failOpenOutputForTemp = false
    /** Optional hook: return true to fail opening an output stream for (node, mode). */
    var openOutputPredicate: ((Node, String) -> Boolean)? = null
    /** Optional hook invoked after opening an input stream for [node]. */
    var onOpenInput: ((Node) -> Unit)? = null
    /** Optional hook invoked just before a local node delete (expiry/sweep tests). */
    var beforeDelete: ((Node) -> Unit)? = null
    /** Simulates provider lookup exceptions from single(uri) (expiry tests). */
    val singleErrorsByUri = mutableMapOf<String, Exception>()
    /** Optional hook: return true to fail opening an input stream for [node]. */
    var openInputPredicate: ((Node) -> Boolean)? = null
    /** Simulates a provider that renames every newly created file to this non-temp prefix. */
    var alwaysRenameCreatedFilesPrefix: String? = null
    /** Simulates a provider reporting unknown (-1) size for newly created temps. */
    var reportUnknownSizeForTemps = false
    /** Optional deterministic openInput failure by 1-based call count. */
    var openInputCallCount: Int = 0
    /** Number of openInput attempts per node display name (including failed opens). */
    val openInputAttemptsByName = mutableMapOf<String, Int>()
    var failOpenInputOnCall: Int? = null
    val createdDirNames = mutableListOf<String>()
    /** Names passed to [createFile] that look like engine download temps. */
    val createdTempNames = mutableListOf<String>()
    /** Node references returned by [createFile] for engine download temps. */
    val createdTempNodes = mutableListOf<Node>()
    private inner class TrackedInput(data: ByteArray) : ByteArrayInputStream(data) {
        var closed = false
            private set
        override fun close() {
            closed = true
            super.close()
        }
    }
    private val openedInputs = mutableListOf<TrackedInput>()
    fun unclosedInputCount(): Int = openedInputs.count { !it.closed }
    private val tempDir: File = Files.createTempDirectory("wds-fake-fs").toFile().also { it.deleteOnExit() }

    fun treeUriFor(treeId: String): String =
        "content://com.android.externalstorage.documents/tree/" + pctEncode(treeId)

    fun addTree(treeId: String): Node {
        val root = Node(treeId, "root", null, isDirectoryFlag = true)
        roots[treeUriFor(treeId)] = root
        allNodes += root
        return root
    }

    fun addDir(parent: Node, name: String): Node {
        val dir = Node(parent.treeId, name, parent, isDirectoryFlag = true)
        allNodes += dir
        return dir
    }

    fun addFile(
        parent: Node,
        name: String,
        content: ByteArray = ByteArray(0),
        modified: Long? = null,
    ): Node {
        val file = Node(parent.treeId, name, parent, isDirectoryFlag = false)
        file.content = content
        if (modified != null) file.modified = modified
        allNodes += file
        return file
    }

    fun find(uri: String): Node? = allNodes.firstOrNull { it.uri == uri }

    private fun uniqueName(parent: Node, name: String): String {
        if (allNodes.none { it.parent === parent && it.existsFlag && it.name == name }) return name
        var i = 1
        while (allNodes.any { it.parent === parent && it.existsFlag && it.name == "$name ($i)" }) i++
        return "$name ($i)"
    }

    override fun tree(treeUri: String): FsNode? = if (treeAvailable) roots[treeUri] else null

    override fun single(uri: String): FsNode? {
        singleErrorsByUri[uri]?.let { throw it }
        find(uri)?.let { return it }
        // Real SAF returns a DocumentFile for unknown URIs that reports exists()=false.
        return object : FsNode {
            override val uri: String = uri
            override val name: String? = null
            override val isDirectory: Boolean = false
            override val isFile: Boolean = false
            override val size: Long = 0
            override val lastModified: Long = 0
            override fun exists(): Boolean = false
        }
    }

    override fun canRead(node: FsNode): Boolean = canReadTrees
    override fun children(dir: FsNode): List<FsNode> {
        (dir as? Node)?.let { childrenError?.invoke(it) }?.let { throw it }
        return allNodes.filter { it.parent === dir && it.existsFlag }
    }

    override fun openInput(node: FsNode): InputStream? {
        val n = node as? Node ?: return null
        openInputCallCount++
        n.name?.let { openInputAttemptsByName[it] = (openInputAttemptsByName[it] ?: 0) + 1 }
        if (openInputCallCount == failOpenInputOnCall) return null
        if (!n.existsFlag || n.isDirectoryFlag) return null
        if (n.name in failOpenInputForNames) return null
        if (openInputPredicate?.invoke(n) == true) return null
        val input = TrackedInput(n.content).also { openedInputs += it }
        onOpenInput?.invoke(n)
        return input
    }

    override fun openOutput(node: FsNode, mode: String): OutputStream? {
        val n = node as? Node ?: return null
        if (!n.existsFlag || n.isDirectoryFlag) return null
        if (n.name in failOpenOutputForNames) return null
        if (failOpenOutputForTemp && n.name?.startsWith(".wds-part-") == true) return null
        if (openOutputPredicate?.invoke(n, mode) == true) return null
        val append = (mode == "wa" || mode == "a") && !ignoreAppendMode
        val initial = if (append) n.content else ByteArray(0)
        return object : ByteArrayOutputStream() {
            init {
                if (initial.isNotEmpty()) write(initial, 0, initial.size)
            }

            override fun close() {
                super.close()
                n.content = toByteArray()
                afterOutputClosed?.invoke(n)
            }
        }
    }

    private fun extensionForMime(mime: String): String = when (mime) {
        "text/plain" -> ".txt"
        "image/jpeg" -> ".jpg"
        "application/pdf" -> ".pdf"
        "application/json" -> ".json"
        else -> ".bin"
    }

    override fun createFile(parent: FsNode, mime: String, name: String): FsNode? {
        val p = parent as? Node ?: return null
        createdFileMimes += name to mime
        if (name in createFileFailsForNames) return null
        val clash = allNodes.any { it.parent === p && it.existsFlag && it.name == name }
        if (clash && !autoRenameOnClash && alwaysRenameCreatedFilesPrefix == null) return null
        val renamePrefix = alwaysRenameCreatedFilesPrefix
        val baseActual = when {
            renamePrefix != null -> uniqueName(p, "$renamePrefix-${allNodes.size + 1}")
            clash -> uniqueName(p, name)
            else -> name
        }
        val actual = if (appendExtensionForNonOctetMime && mime != "application/octet-stream") {
            "$baseActual${extensionForMime(mime)}"
        } else {
            baseActual
        }
        val node = addFile(p, actual).also {
            it.content = ByteArray(0)
            nowProvider?.invoke()?.let { now -> it.modified = now }
        }
        if (name.startsWith(".wds-part-")) {
            createdTempNames += name
            createdTempNodes += node
            if (reportUnknownSizeForTemps) node.reportedSize = -1L
        }
        return node
    }

    override fun createDirectory(parent: FsNode, name: String): FsNode? {
        val p = parent as? Node ?: return null
        val existing = allNodes.firstOrNull { it.parent === p && it.existsFlag && it.name == name && it.isDirectoryFlag }
        if (existing != null) return existing
        val clash = allNodes.any { it.parent === p && it.existsFlag && it.name == name }
        if (clash && !autoRenameOnClash) return null
        val actual = if (clash) uniqueName(p, name) else name
        createdDirNames += actual
        return addDir(p, actual)
    }

    override fun delete(node: FsNode): Boolean {
        val n = node as? Node ?: return false
        beforeDelete?.invoke(n)
        if (n.name in deleteFailsForNames) return false
        n.existsFlag = false
        return true
    }

    override fun rename(node: FsNode, newName: String): Boolean {
        val n = node as? Node ?: return false
        renameOverride?.invoke(n, newName)?.let { return it }
        if (!renameSupported) return false
        val parent = n.parent ?: return false
        val clash = allNodes.any { it.parent === parent && it.existsFlag && it !== n && it.name == newName }
        if (clash) {
            if (!autoRenameOnClash) return false
            n.name = uniqueName(parent, newName)
            return true
        }
        n.name = newName
        return true
    }

    override fun siblingUri(treeUri: String, node: FsNode, name: String): String? {
        val n = node as? Node ?: return null
        val parent = n.parent ?: return null
        return treeUriFor(n.treeId) + "/document/" + pctEncode("${parent.docId}/$name")
    }

    override fun spoolFile(prefix: String, suffix: String): File =
        File.createTempFile(prefix, suffix, tempDir).also { it.deleteOnExit() }
}

data class MoveCall(val from: String, val to: String, val ifMatchEtag: String?)

/** Recorded openGetRange invocation by [FakeRemote]. */
data class RangeGetCall(
    val path: String,
    val offset: Long,
    val ifMatchEtag: String?,
    val ifRangeEtag: String?,
    val expectedEtag: String? = null,
)

/**
 * ResponseBody that delivers [deliverBytes] bytes of [bytes]; afterwards it
 * throws [error] (mid-stream reset) or returns EOF (clean short stream).
 */
fun scriptedResponseBody(
    bytes: ByteArray,
    deliverBytes: Int = bytes.size,
    error: IOException? = null,
    onRead: ((Long) -> Unit)? = null,
): ResponseBody = object : ResponseBody() {
    override fun contentType() = "application/octet-stream".toMediaType()
    override fun contentLength(): Long = bytes.size.toLong()
    override fun source(): okio.BufferedSource {
        val limit = minOf(deliverBytes, bytes.size)
        val source = object : okio.Source {
            private var position = 0

            override fun read(sink: Buffer, byteCount: Long): Long {
                if (position >= limit) {
                    if (error != null) throw error
                    return -1L
                }
                val n = minOf(byteCount, (limit - position).toLong()).toInt()
                sink.write(bytes, position, n)
                position += n
                onRead?.invoke(position.toLong())
                return n.toLong()
            }

            override fun timeout(): okio.Timeout = okio.Timeout()

            override fun close() {}
        }
        return source.buffer()
    }
}

/** In-memory WebDAV server fake implementing the RemoteApi the engine uses. */
class FakeRemote : RemoteApi {
    val files = LinkedHashMap<String, ByteArray>() // relative to base, e.g. "photos/a.txt"
    val listedSizes = mutableMapOf<String, Long>()
    val lastModified = mutableMapOf<String, Long>()
    val ensuredCalls = mutableListOf<String>()
    val listCalls = mutableListOf<String>()
    val listErrors = mutableMapOf<String, Exception>()
    val getErrors = mutableMapOf<String, Exception>()
    val headOverrides = mutableMapOf<String, HeadResult>()
    val etags = mutableMapOf<String, String>()
    var failPut: ((String) -> Exception?)? = null
    /** Runs after [RequestBody.writeTo] finishes; simulates a lost response after the bytes arrived. */
    var failPutAfterBody: ((String, ByteArray) -> Exception?)? = null
    /** Runs after the body was stored; simulates a lost response with the object present. */
    var failPutAfterStore: ((String, ByteArray) -> Exception?)? = null
    var beforePut: ((String) -> Unit)? = null
    var beforeGet: ((String) -> Unit)? = null
    var failList: ((String) -> Exception?)? = null
    var onList: ((String) -> Unit)? = null
    /** Simulates a proxy/server returning a partial PROPFIND without the collection self-entry. */
    var omitSelfEntry: Boolean = false
    var onEnsure: ((String) -> Unit)? = null
    var onMove: ((String, String) -> Unit)? = null
    /** Optional hook invoked just before a remote delete (trash sweep tests). */
    var beforeDeleteRemote: ((String) -> Unit)? = null
    var failMove: ((String, String) -> Exception?)? = null
    var moveResultOverride: Boolean? = null
    /** DAV-02 S5 request-order log shared by list/token/REPORT calls. */
    val requestOrder = mutableListOf<String>()
    /** DAV-02 S5 token-first fetch calls (normalized path). */
    val syncTokenCalls = mutableListOf<String>()
    var onFetchSyncToken: ((String) -> SyncTokenFetchResult)? = null

    data class ReportCall(
        val remoteRelativePath: String,
        val syncToken: String?,
        val syncLevel: SyncLevel,
        val limit: Int?,
        val initialSync: Boolean,
        val limits: SyncCollectionLimits,
        val origin: String?,
    )

    val reportCalls = mutableListOf<ReportCall>()
    var onReportSyncCollection: ((ReportCall) -> SyncCollectionReportResult)? = null

    override fun fetchSyncToken(
        remoteRelativePath: String,
        limits: SyncCollectionLimits,
    ): SyncTokenFetchResult {
        val normPath = norm(remoteRelativePath)
        syncTokenCalls += normPath
        requestOrder += "token:$normPath"
        onFetchSyncToken?.invoke(normPath)?.let { return it }
        return SyncTokenFetchResult.Unavailable(SyncTokenUnavailableReason.UNSUPPORTED)
    }

    override fun reportSyncCollection(
        remoteRelativePath: String,
        syncToken: String?,
        syncLevel: SyncLevel,
        limit: Int?,
        initialSync: Boolean,
        limits: SyncCollectionLimits,
        origin: String?,
    ): SyncCollectionReportResult {
        val normPath = norm(remoteRelativePath)
        val call = ReportCall(normPath, syncToken, syncLevel, limit, initialSync, limits, origin)
        reportCalls += call
        requestOrder += "report:$normPath"
        return onReportSyncCollection?.invoke(call) ?: SyncCollectionReportResult.Fallback(
            reason = SyncCollectionFallbackReason.UNSUPPORTED_PROTOCOL,
            httpStatus = null,
        )
    }

    /** DAV-02 S5 fake monotonically increasing retry counter (tests set/advance it). */
    var reportedRetryCount: Long = 0L
    override fun requestRetryCount(): Long = reportedRetryCount

    val rangeGetCalls = mutableListOf<RangeGetCall>()
    /** Scripted per-request response; return null to fall back to default range behavior. */
    var openGetRangeHandler: ((RangeGetCall, ByteArray?) -> RangeGetResult?)? = null
    /** Recorded [stat] paths in call order. */
    val statCalls = mutableListOf<String>()
    /** Exceptions thrown by [stat] by normalized path (simulates stat failures). */
    val statErrors = mutableMapOf<String, Exception>()
    /**
     * Explicit [stat] outcomes by normalized path. `containsKey` means even a
     * null override is returned (simulating a missing/unsupported stat).
     */
    val statOverrides = mutableMapOf<String, RemoteStat?>()

    /** DAV-08 fresh quota returned by [fetchQuota]; null means the fake has no quota support. */
    var quotaResult: QuotaResult? = null
    var quotaCalls: Int = 0
    /** DAV-09 listing checksum per normalized path. */
    val checksums = mutableMapOf<String, ServerChecksum>()
    val malformedChecksumPaths = mutableSetOf<String>()
    /** Optional DAV-09 response checksum providers (path, stored/wire bytes). */
    var putResponseChecksum: ((String, ByteArray) -> ServerChecksum?)? = null
    var putReplaceResponseChecksum: ((String, ByteArray) -> ServerChecksum?)? = null
    var headResponseChecksum: ((String, ByteArray) -> ServerChecksum?)? = null
    var getResponseChecksum: ((String, ByteArray) -> ServerChecksum?)? = null
    var putWithChecksumCalls: Int = 0
    var putReplaceWithChecksumCalls: Int = 0

    fun addFile(path: String, content: ByteArray, modified: Long? = null, modifiedMs: Long? = null) {
        val p = WebDavPaths.normalizeRelativePath(path)
        files[p] = content
        val stamp = modified ?: modifiedMs
        if (stamp != null) lastModified[p] = stamp
    }
    val modifiedTimes: MutableMap<String, Long> get() = lastModified

    private fun norm(p: String) = WebDavPaths.normalizeRelativePath(p)

    override fun list(remoteRelativePath: String): List<PropfindEntry> {
        val dir = norm(remoteRelativePath)
        listCalls += dir
        requestOrder += "list:$dir"
        onList?.invoke(dir)
        failList?.invoke(dir)?.let { throw it }
        listErrors[dir]?.let { throw it }
        val prefix = if (dir.isEmpty()) "" else "$dir/"
        val entries = mutableListOf<PropfindEntry>()
        if (!omitSelfEntry) {
            entries += PropfindEntry(if (dir.isEmpty()) "/" else "/$dir/", -1L, isCollection = true)
        }
        val dirs = LinkedHashSet<String>()
        for (path in files.keys) {
            if (!path.startsWith(prefix)) continue
            val rest = path.removePrefix(prefix)
            if (rest.isEmpty()) continue
            val first = rest.substringBefore('/')
            if ('/' in rest) {
                dirs += first
            } else {
                entries += PropfindEntry(
                    "/$path",
                    listedSizes[path] ?: files[path]!!.size.toLong(),
                    lastModifiedEpochMs = lastModified[path],
                    etag = etags[path],
                    checksum = checksums[path],
                    checksumMalformed = path in malformedChecksumPaths,
                )
            }
        }
        for (d in dirs) entries += PropfindEntry("/$prefix$d/", -1L, isCollection = true)
        return entries
    }

    override fun fetchQuota(): QuotaResult? {
        quotaCalls++
        return quotaResult
    }

    override fun ensureCollection(remoteRelativePath: String) {
        val path = norm(remoteRelativePath)
        onEnsure?.invoke(path)
        if (path.isNotEmpty()) ensuredCalls += path
    }

    override fun put(remoteRelativePath: String, body: RequestBody) {
        val path = norm(remoteRelativePath)
        beforePut?.invoke(path)
        failPut?.invoke(path)?.let { throw it }
        if (files.containsKey(path)) throw IOException("PUT 412 for $path (If-None-Match failed)")
        val buffer = Buffer()
        body.writeTo(buffer)
        val written = buffer.readByteArray()
        failPutAfterBody?.invoke(path, written)?.let { throw it }
        files[path] = written
        failPutAfterStore?.invoke(path, written)?.let { throw it }
    }

    override fun putWithChecksum(remoteRelativePath: String, body: RequestBody): ServerChecksum? {
        putWithChecksumCalls++
        put(remoteRelativePath, body)
        val path = norm(remoteRelativePath)
        return putResponseChecksum?.invoke(path, files[path] ?: ByteArray(0))
    }

    override fun putWithProgressAndChecksum(
        remoteRelativePath: String,
        body: RequestBody,
        onProgress: (Long) -> Unit,
    ): ServerChecksum? {
        putWithChecksumCalls++
        putWithProgress(remoteRelativePath, body, onProgress)
        val path = norm(remoteRelativePath)
        return putResponseChecksum?.invoke(path, files[path] ?: ByteArray(0))
    }

    override fun head(remoteRelativePath: String): HeadResult {
        val path = norm(remoteRelativePath)
        headOverrides[path]?.let { return it }
        val bytes = files[path] ?: return HeadResult.Failed(404, "HTTP 404")
        return HeadResult.Size(bytes.size.toLong(), headResponseChecksum?.invoke(path, bytes))
    }

    override fun stat(remoteRelativePath: String): RemoteStat? {
        val path = norm(remoteRelativePath)
        statCalls += path
        statErrors[path]?.let { throw it }
        if (statOverrides.containsKey(path)) return statOverrides[path]
        val bytes = files[path] ?: return null
        return RemoteStat(
            size = bytes.size.toLong(),
            lastModifiedEpochMs = lastModified[path],
            etag = etags[path],
        )
    }

    override fun openGet(remoteRelativePath: String): ResponseBody {
        val path = norm(remoteRelativePath)
        beforeGet?.invoke(path)
        getErrors[path]?.let { throw it }
        val bytes = files[path] ?: throw IOException("GET 404 for $path")
        return bytes.toResponseBody("application/octet-stream".toMediaType())
    }

    override fun openGetRange(
        remoteRelativePath: String,
        offset: Long,
        ifMatchEtag: String?,
        ifRangeEtag: String?,
        expectedEtag: String?,
    ): RangeGetResult {
        require(offset >= 0L) { "offset must be >= 0" }
        val path = norm(remoteRelativePath)
        val call = RangeGetCall(path, offset, ifMatchEtag, ifRangeEtag, expectedEtag)
        rangeGetCalls += call
        beforeGet?.invoke(path)
        val bytesAtCall = files[path]
        openGetRangeHandler?.invoke(call, bytesAtCall)?.let { return it }
        getErrors[path]?.let { throw it }
        val bytes = files[path]
        if (bytes == null) throw HttpStatusException(404, "GET 404 for $path")
        val knownEtag = etags[path]
        if (!ifMatchEtag.isNullOrBlank() && knownEtag != null && knownEtag != ifMatchEtag) {
            return RangeGetResult.PreconditionFailed("GET $path: remote file changed since listing (412)")
        }
        val checksumFor = getResponseChecksum?.invoke(path, bytes)
        if (offset == 0L) {
            return RangeGetResult.Full(bytes.toResponseBody("application/octet-stream".toMediaType()), checksumFor)
        }
        if (ifRangeEtag != null) {
            val strong = ifRangeEtag.length >= 3 &&
                ifRangeEtag.startsWith("\"") &&
                ifRangeEtag.endsWith("\"") &&
                ifRangeEtag.indexOf('"', 1) == ifRangeEtag.length - 1
            if (!strong || knownEtag != ifRangeEtag) {
                return RangeGetResult.Full(
                    bytes.toResponseBody("application/octet-stream".toMediaType()),
                    checksumFor,
                )
            }
        }
        if (offset >= bytes.size) {
            return RangeGetResult.Unsatisfiable(
                total = bytes.size.toLong(),
                message = "GET $path: requested range is not satisfiable (416)",
            )
        }
        val slice = bytes.copyOfRange(offset.toInt(), bytes.size)
        return RangeGetResult.Partial(
            body = slice.toResponseBody("application/octet-stream".toMediaType()),
            start = offset,
            endInclusive = bytes.size - 1L,
            total = bytes.size.toLong(),
        )
    }

    override fun decodedServerPath(remoteRelativePath: String): String {
        val dir = norm(remoteRelativePath)
        return if (dir.isEmpty()) "/" else "/$dir"
    }

    override fun deleteRemote(remoteRelativePath: String): Boolean {
        val path = norm(remoteRelativePath)
        beforeDeleteRemote?.invoke(path)
        return files.remove(path) != null
    }

    var beforePutReplace: ((String, String?) -> Unit)? = null
    var putReplaceResult: Boolean? = null
    val putReplaceCalls = mutableListOf<Pair<String, String?>>()
    val deleteConditionalCalls = mutableListOf<Pair<String, String?>>()

    override fun putReplace(remoteRelativePath: String, body: RequestBody, ifMatchEtag: String?): Boolean {
        val path = norm(remoteRelativePath)
        putReplaceCalls += path to ifMatchEtag
        beforePutReplace?.invoke(path, ifMatchEtag)
        putReplaceResult?.let { if (!it) return false }
        val buffer = Buffer(); body.writeTo(buffer); files[path] = buffer.readByteArray()
        return true
    }

    override fun putReplaceWithChecksum(
        remoteRelativePath: String,
        body: RequestBody,
        ifMatchEtag: String?,
    ): PutResult {
        putReplaceWithChecksumCalls++
        val ok = putReplace(remoteRelativePath, body, ifMatchEtag)
        if (!ok) return PutResult(false)
        val path = norm(remoteRelativePath)
        return PutResult(true, putReplaceResponseChecksum?.invoke(path, files[path] ?: ByteArray(0)))
    }

    override fun putReplaceWithProgressAndChecksum(
        remoteRelativePath: String,
        body: RequestBody,
        ifMatchEtag: String?,
        onProgress: (Long) -> Unit,
    ): PutResult {
        putReplaceWithChecksumCalls++
        val ok = putReplaceWithProgress(remoteRelativePath, body, ifMatchEtag, onProgress)
        if (!ok) return PutResult(false)
        val path = norm(remoteRelativePath)
        return PutResult(true, putReplaceResponseChecksum?.invoke(path, files[path] ?: ByteArray(0)))
    }

    override fun deleteRemoteConditional(remoteRelativePath: String, ifMatchEtag: String?): Boolean {
        val path = norm(remoteRelativePath)
        deleteConditionalCalls += path to ifMatchEtag
        return files.remove(path) != null
    }

    val moveCalls = mutableListOf<MoveCall>()
    val moveRemoteCalls: List<MoveCall> get() = moveCalls

    override fun moveRemote(fromRelative: String, toRelative: String, ifMatchEtag: String?): Boolean {
        val from = norm(fromRelative)
        val to = norm(toRelative)
        moveCalls += MoveCall(from, to, ifMatchEtag)
        onMove?.invoke(from, to)
        failMove?.invoke(from, to)?.let { throw it }
        moveResultOverride?.let { if (!it) return false }
        val content = files[from] ?: throw IOException("MOVE 404 for $from")
        val knownEtag = etags[from]
        if (ifMatchEtag != null && knownEtag != null && knownEtag != ifMatchEtag) return false
        if (files.containsKey(to)) return false
        files[to] = content
        etags.remove(from)?.let { etags[to] = it }
        lastModified.remove(from)?.let { lastModified[to] = it }
        listedSizes.remove(from)?.let { listedSizes[to] = it }
        files.remove(from)
        return true
    }
}

class InMemorySyncStore(initial: AppState = AppState()) : SyncStore {
    var state: AppState = initial
    var loadCount = 0
    var onLoad: ((Int) -> Unit)? = null
    /** Optional hook invoked just after a log entry is appended. */
    var onAppendLog: ((SyncLogEntry) -> Unit)? = null
    /** Optional observation/crash hooks around rule-scoped record merges. */
    var beforeUpdateSyncedIfRule: ((String) -> Unit)? = null
    var afterUpdateSyncedIfRule: ((String, Boolean) -> Unit)? = null

    override suspend fun load(): AppState {
        loadCount++
        onLoad?.invoke(loadCount)
        return state
    }

    override suspend fun updateSynced(
        transform: (List<SyncedFileRecord>) -> List<SyncedFileRecord>,
    ): List<SyncedFileRecord> {
        val next = transform(state.syncedFiles)
        state = state.copy(syncedFiles = next)
        return next
    }

    /** Optional one-shot exception for persistence-failure/mid-run tests. */
    var updateSyncedIfRuleError: Exception? = null
    /** Optional one-shot false return (zero errors, merge rejected) test hook. */
    var updateSyncedIfRuleReturnFalseOnce: Boolean = false
    /** Optional one-shot false return for S5 atomic listing+record commits. */
    var commitSyncListingAndSyncedIfRuleReturnFalseOnce: Boolean = false

    override suspend fun updateSyncedIfRule(
        ruleId: String,
        ruleMatches: (FolderRule?, List<ServerProfile>) -> Boolean,
        transform: (List<SyncedFileRecord>) -> List<SyncedFileRecord>,
    ): Boolean {
        beforeUpdateSyncedIfRule?.invoke(ruleId)
        updateSyncedIfRuleError?.let { error ->
            updateSyncedIfRuleError = null
            throw error
        }
        if (updateSyncedIfRuleReturnFalseOnce) {
            updateSyncedIfRuleReturnFalseOnce = false
            return false
        }
        val fresh = state.rules.firstOrNull { it.id == ruleId }
        if (!ruleMatches(fresh, state.profiles)) {
            afterUpdateSyncedIfRule?.invoke(ruleId, false)
            return false
        }
        state = state.copy(syncedFiles = transform(state.syncedFiles))
        afterUpdateSyncedIfRule?.invoke(ruleId, true)
        return true
    }

    override suspend fun appendLog(entry: SyncLogEntry) {
        state = state.copy(logs = state.logs + entry)
        onAppendLog?.invoke(entry)
    }

    override suspend fun recordSyncObservability(
        diagnostics: List<com.webdavsync.data.TransferDiagnosticEntry>,
        history: List<com.webdavsync.data.SyncRunMetric>,
    ) {
        val evicted = SyncMetrics.evictedDiagnosticsCount(state.transferDiagnostics, diagnostics)
        val historyWithOmitted = SyncMetrics.addDiagnosticsOmitted(history, evicted)
        state = state.copy(
            transferDiagnostics = SyncMetrics.mergeDiagnostics(
                state.transferDiagnostics,
                diagnostics,
            ),
            runMetrics = SyncMetrics.mergeHistory(state.runMetrics, historyWithOmitted),
        )
    }

    /** Optional hook to simulate local hash cache storage failures/observations. */
    var onUpdateLocalHashCache: ((List<LocalHashCacheEntry>, Set<String>) -> Unit)? = null

    override suspend fun updateLocalHashCache(
        ruleId: String,
        scope: String,
        entries: List<LocalHashCacheEntry>,
        removals: Set<String>,
    ): Boolean {
        if (!state.settings.localHashCacheEnabled) return false
        val rule = state.rules.firstOrNull { it.id == ruleId } ?: return false
        if (!rule.enabled) return false
        val profile = state.profiles.firstOrNull { it.id == rule.profileId } ?: return false
        if (LocalHashCache.scopeFor(rule, profile) != scope) return false
        val validEntries = entries.filter {
            it.ruleId == ruleId && it.scope == scope && LocalHashCache.isValidEntry(it)
        }
        onUpdateLocalHashCache?.invoke(validEntries, removals)
        state = state.copy(
            localHashCache = LocalHashCache.applyUpdate(
                state.localHashCache, ruleId, validEntries, removals, scope,
            ),
        )
        return true
    }

    override suspend fun removeLocalHashCachePaths(ruleId: String, relativePaths: Set<String>) {
        if (relativePaths.isEmpty()) return
        state = state.copy(
            localHashCache = LocalHashCache.remove(state.localHashCache, ruleId, relativePaths),
        )
    }

    // DAV-02 S3 parity with Store (bounded/normalized map, fresh identity
    // checks, atomic records+listing commit, clear APIs).
    private fun decodedListingStates(): Map<String, String> =
        SyncListingStoreCodec.normalize(state.syncListingStates).states

    override suspend fun loadSyncListingState(ruleId: String): SyncListingState? {
        val encoded = decodedListingStates()[ruleId] ?: return null
        val listing = (SyncListingCodec.decode(encoded) as? SyncListingDecodeResult.Ok)?.state
            ?: return null
        if (listing.identity.ruleId != ruleId) return null
        val rule = state.rules.firstOrNull { it.id == ruleId } ?: return null
        val profile = state.profiles.firstOrNull { it.id == rule.profileId } ?: return null
        val expected = SyncListingBinding.identityFor(rule, profile) ?: return null
        return listing.takeIf { it.identity == expected }
    }

    override suspend fun loadSyncListingStates(): Map<String, SyncListingState> {
        val rulesById = state.rules.associateBy { it.id }
        val profilesById = state.profiles.associateBy { it.id }
        val result = LinkedHashMap<String, SyncListingState>()
        for ((ruleId, encoded) in decodedListingStates()) {
            val listing = (SyncListingCodec.decode(encoded) as? SyncListingDecodeResult.Ok)?.state
                ?: continue
            if (listing.identity.ruleId != ruleId) continue
            val rule = rulesById[ruleId] ?: continue
            val profile = profilesById[rule.profileId] ?: continue
            val expected = SyncListingBinding.identityFor(rule, profile) ?: continue
            if (listing.identity == expected) result[ruleId] = listing
        }
        return result
    }

    override suspend fun saveSyncListingState(
        ruleId: String,
        expectedIdentity: SyncListingIdentity,
        encodedListingState: String,
    ): Boolean {
        val canonical = SyncListingStoreCodec.canonicalForRule(
            ruleId, expectedIdentity, encodedListingState,
        ) ?: return false
        val rule = state.rules.firstOrNull { it.id == ruleId } ?: return false
        if (!rule.enabled) return false
        val profile = state.profiles.firstOrNull { it.id == rule.profileId } ?: return false
        if (SyncListingBinding.identityFor(rule, profile) != expectedIdentity) return false
        val freshRuleIds = state.rules.mapTo(HashSet()) { it.id }
        val next = LinkedHashMap<String, String>()
        for ((id, encoded) in decodedListingStates()) {
            if (id in freshRuleIds) next[id] = encoded
        }
        next[ruleId] = canonical
        val encoded = SyncListingStoreCodec.encode(next, protectedRuleId = ruleId)
        if (ruleId !in encoded.states) return false
        state = state.copy(syncListingStates = encoded.states)
        return true
    }

    override suspend fun commitSyncListingAndSyncedIfRule(
        ruleId: String,
        expectedIdentity: SyncListingIdentity,
        encodedListingState: String?,
        recordsTransform: (List<SyncedFileRecord>) -> List<SyncedFileRecord>?,
        ruleMatches: ((FolderRule?, List<ServerProfile>) -> Boolean)?,
    ): Boolean {
        if (commitSyncListingAndSyncedIfRuleReturnFalseOnce) {
            commitSyncListingAndSyncedIfRuleReturnFalseOnce = false
            return false
        }
        val canonical: String? = if (encodedListingState != null) {
            SyncListingStoreCodec.canonicalForRule(
                ruleId, expectedIdentity, encodedListingState,
            ) ?: return false
        } else {
            null
        }
        val rule = state.rules.firstOrNull { it.id == ruleId } ?: return false
        if (!rule.enabled) return false
        val profile = state.profiles.firstOrNull { it.id == rule.profileId } ?: return false
        if (SyncListingBinding.identityFor(rule, profile) != expectedIdentity) return false
        if (ruleMatches != null && !ruleMatches(rule, state.profiles)) return false
        val nextSynced = recordsTransform(state.syncedFiles) ?: return false
        val freshRuleIds = state.rules.mapTo(HashSet()) { it.id }
        val next = LinkedHashMap<String, String>()
        for ((id, encoded) in decodedListingStates()) {
            if (id in freshRuleIds) next[id] = encoded
        }
        if (canonical != null) next[ruleId] = canonical else next.remove(ruleId)
        val encoded = SyncListingStoreCodec.encode(
            next,
            protectedRuleId = if (canonical != null) ruleId else null,
        )
        if (canonical != null && ruleId !in encoded.states) return false
        state = state.copy(syncedFiles = nextSynced, syncListingStates = encoded.states)
        return true
    }

    override suspend fun clearSyncListingState(ruleId: String) {
        val current = decodedListingStates()
        if (ruleId !in current) return
        val next = current - ruleId
        state = state.copy(syncListingStates = SyncListingStoreCodec.encode(next).states)
    }

    override suspend fun clearAllSyncListingStates() {
        state = state.copy(syncListingStates = emptyMap())
    }

    // XFER-07 S2 parity with Store: generation outside AppState + atomic
    // journal completion merge using the same pure validation/merge rules.
    //
    // InMemory parity limitations (documented): this fake is not durable or
    // transactional, has no corrupt raw DataStore config/synced blobs/backups
    // (so CORRUPT_CONFIG/CORRUPT_SYNCED cannot be exercised here), does not
    // model a separate journal DataStore (callers assert Store behavior), and
    // generation is maintained manually. Persisted negative/corrupt generation
    // values normalize to 0 exactly like Store's parseConfigGeneration, and
    // [journalGenerationReadFailure] simulates Store's read-failure negative
    // sentinel. Apply re-validates the same binding/generation contract and
    // completion guard as Store, but without a real transaction/backup write.
    var journalGeneration: Long = 0L
    var journalGenerationReadFailure: Boolean = false

    override suspend fun currentJournalGeneration(): Long =
        if (journalGenerationReadFailure) {
            TransferJournal.CONFIG_GENERATION_UNAVAILABLE
        } else {
            TransferJournal.normalizeConfigGeneration(journalGeneration)
        }

    override suspend fun applyJournalCompletions(
        ruleId: String,
        expectedBinding: JournalRuleBinding?,
        expectedGeneration: Long?,
        completions: List<JournalCompletion>,
        protectedPaths: Set<String>,
        ruleMatches: ((FolderRule?, List<ServerProfile>) -> Boolean)?,
    ): JournalCompletionResult {
        if (journalGenerationReadFailure) {
            return JournalCompletionResult(
                status = JournalMergeStatus.STALE_GENERATION,
                generation = TransferJournal.CONFIG_GENERATION_UNAVAILABLE,
                rejected = completions.size,
            )
        }
        val generation = TransferJournal.normalizeConfigGeneration(journalGeneration)
        if (expectedBinding == null || expectedGeneration == null) {
            return JournalCompletionResult(
                status = JournalMergeStatus.INVALID_REQUEST,
                generation = generation,
                rejected = completions.size,
            )
        }
        if (expectedGeneration < 0L || generation != expectedGeneration) {
            return JournalCompletionResult(
                status = JournalMergeStatus.STALE_GENERATION,
                generation = generation,
                rejected = completions.size,
            )
        }
        val freshRule = state.rules.firstOrNull { it.id == ruleId }
            ?: return JournalCompletionResult(
                status = JournalMergeStatus.RULE_MISSING,
                generation = generation,
                rejected = completions.size,
            )
        if (!freshRule.enabled) {
            return JournalCompletionResult(
                status = JournalMergeStatus.RULE_DISABLED,
                generation = generation,
                rejected = completions.size,
            )
        }
        val freshProfile = state.profiles.firstOrNull { it.id == freshRule.profileId }
        if (freshProfile == null ||
            expectedBinding.ruleId != ruleId ||
            !expectedBinding.matches(freshRule, freshProfile)
        ) {
            return JournalCompletionResult(
                status = JournalMergeStatus.IDENTITY_MISMATCH,
                generation = generation,
                rejected = completions.size,
            )
        }
        if (ruleMatches != null && !ruleMatches(freshRule, state.profiles)) {
            return JournalCompletionResult(
                status = JournalMergeStatus.IDENTITY_MISMATCH,
                generation = generation,
                rejected = completions.size,
            )
        }
        if (!JournalMerge.areValidForRule(ruleId, completions)) {
            return JournalCompletionResult(
                status = JournalMergeStatus.INVALID_COMPLETIONS,
                generation = generation,
                rejected = completions.size,
            )
        }
        val outcome = JournalMerge.apply(
            records = state.syncedFiles,
            ruleId = ruleId,
            completions = completions,
            protectedPaths = protectedPaths,
        )
        if (outcome.changed > 0) {
            state = state.copy(syncedFiles = outcome.records)
        }
        return JournalCompletionResult(
            status = JournalMergeStatus.APPLIED,
            generation = generation,
            applied = outcome.applied,
            changed = outcome.changed,
            inserted = outcome.inserted,
            updated = outcome.updated,
            removed = outcome.removed,
            rejected = outcome.rejected,
        )
    }

    fun setRules(rules: List<FolderRule>) {
        state = state.copy(rules = rules)
    }

    fun setSynced(records: List<SyncedFileRecord>) {
        state = state.copy(syncedFiles = records)
    }
}

class FakeSecrets : SecretCrypto {
    val unreadable = mutableSetOf<String>()
    override fun decrypt(encoded: String, context: String): String {
        if (encoded in unreadable) throw IllegalStateException("Keystore key lost")
        return encoded
    }
}

/**
 * Deterministic in-memory [TransferJournalStore] for XFER-07 S3a engine tests.
 * Mirrors the fail-closed contract: transforms run atomically, invalid/oversize
 * states are Rejected without replacing state, injected transform failures are
 * Failed (no commit), and [afterTransformFailure] can simulate a storage write
 * failure after the transform produced a valid next state. [onCommitted]
 * observes durable commits for ordering assertions; [beforeTryUpdate] can
 * throw to simulate process death/failure around a journal write.
 */
class FakeJournalStore(
    initial: JournalState = JournalState(),
) : TransferJournalStore {
    var state: JournalState = TransferJournal.normalizeState(initial)
    val calls = mutableListOf<String>()
    val committedStates = mutableListOf<JournalState>()
    var loadError: Exception? = null
    var clearRuleError: Exception? = null
    var clearAllError: Exception? = null
    var beforeTryUpdate: ((JournalState) -> Unit)? = null
    var transformError: ((JournalState) -> Exception?)? = null
    /** If this returns true for the validated canonical next state, commit fails. */
    var afterTransformFailure: ((JournalState) -> Boolean)? = null
    var onCommitted: ((JournalState) -> Unit)? = null

    override suspend fun load(): JournalState {
        calls += "load"
        loadError?.let { throw it }
        return state
    }

    override suspend fun update(transform: (JournalState) -> JournalState): JournalState =
        tryUpdate(transform).state

    override suspend fun tryUpdate(transform: (JournalState) -> JournalState): JournalUpdateResult {
        calls += "tryUpdate"
        beforeTryUpdate?.invoke(state)
        val current = state
        val next = try {
            transform(current)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return JournalUpdateResult.Failed(current)
        }
        transformError?.invoke(next)?.let { return JournalUpdateResult.Failed(current) }
        val canonical = TransferJournal.normalizeState(next)
        val encoded = TransferJournalCodec.encode(canonical)
        val invalid = encoded as? JournalEncodeResult.Invalid
        if (invalid != null) {
            return JournalUpdateResult.Rejected(invalid.reason, current)
        }
        if (encoded !is JournalEncodeResult.Valid) {
            return JournalUpdateResult.Failed(current)
        }
        if (afterTransformFailure?.invoke(canonical) == true) {
            return JournalUpdateResult.Failed(current)
        }
        state = canonical
        committedStates += canonical
        onCommitted?.invoke(canonical)
        return JournalUpdateResult.Committed(canonical)
    }

    override suspend fun clearAll() {
        calls += "clearAll"
        clearAllError?.let { throw it }
        state = JournalState()
    }

    override suspend fun clearRule(ruleId: String) {
        calls += "clearRule:$ruleId"
        clearRuleError?.let { throw it }
        state = TransferJournal.normalizeState(
            TransferJournal.removeRule(state, ruleId),
        )
    }

    override suspend fun corruptBackup(): String? = null
}

/** Deterministic 32-byte HMAC key injected by the JVM engine fixture (SYNC-03). */
val testResumeKey: ByteArray = ByteArray(32) { i -> ((i * 7 + 3) and 0xFF).toByte() }

/** Common fixture helpers for engine tests. */
private val testFolderKeys = ConcurrentHashMap<String, SecretKey>()

/** Derives (once, cached for test speed) the folder-name key for [passphrase]. */
fun testFolderKey(passphrase: String): SecretKey =
    testFolderKeys.computeIfAbsent(passphrase) { EncryptedNames.deriveFolderKey(it) }

private val testFileKeys = ConcurrentHashMap<String, SecretKey>()

/** Derives (once, cached for test speed) the file-name key for [passphrase]. */
fun testFileKey(passphrase: String): SecretKey =
    testFileKeys.computeIfAbsent(passphrase) { EncryptedNames.deriveKey(it) }

/** Encodes each segment of a logical relative folder path with `wdsd1-` tokens. */
fun encodeFolderPath(logicalPath: String, passphrase: String): String {
    val key = testFolderKey(passphrase)
    return WebDavPaths.normalizeRelativePath(logicalPath)
        .split('/')
        .filter { it.isNotEmpty() }
        .joinToString("/") { EncryptedNames.encryptFolderName(it, key) }
}

/** Decodes one `wdsd1-` folder segment; null for non-token/wrong key. */
fun decodeFolderSegment(token: String, passphrase: String): String? =
    EncryptedNames.decryptFolderName(token, testFolderKey(passphrase))

class EngineFixture(
    val fs: FakeLocalFs = FakeLocalFs(),
    val remote: FakeRemote = FakeRemote(),
    val store: InMemorySyncStore = InMemorySyncStore(),
    val secrets: FakeSecrets = FakeSecrets(),
    val resumeKey: ByteArray? = testResumeKey,
    private val resumeKeyProvider: ResumeKeyProvider = ResumeKeyProvider { resumeKey },
    val journalStore: TransferJournalStore? = null,
    val journalHooks: TransferJournalHooks = TransferJournalHooks.NONE,
) {
    var now: Long = 10_000_000_000L
    var monotonicNow: Long = 1_000_000L
    val deps = EngineDeps(
        store = store,
        fs = fs,
        remotes = { _, _ -> remote },
        secrets = secrets,
        clock = EngineClock { now },
        monotonicClockMs = { monotonicNow },
        resumeKeyProvider = resumeKeyProvider,
        journalStore = journalStore,
        journalHooks = journalHooks,
    )
    init {
        // Provider-created files inherit the fixture clock's mtime so
        // 7-day resume-pair age checks behave realistically in tests.
        fs.nowProvider = { now }
    }
    val engine = com.webdavsync.sync.SyncEngine(deps)

    val profile = ServerProfile("p1", "Home", "https://dav.example.com/dav", "me", "pw-password")

    fun tree(treeId: String = "primary:Test"): FakeLocalFs.Node = fs.addTree(treeId)

    fun rule(
        id: String = "r1",
        name: String = "Rule",
        treeId: String = "primary:Test",
        remotePath: String = "sync",
        mode: SyncMode = SyncMode.UPLOAD_ONLY,
        include: List<String> = emptyList(),
        exclude: List<String> = emptyList(),
        recursive: Boolean = true,
        deleteAfterDays: Int = 0,
        trashRetentionDays: Int = 30,
        encryption: Boolean = false,
        encryptFilenames: Boolean = false,
        padEncryptedSizes: Boolean = false,
        encryptFolderNames: Boolean = false,
        propagateEdits: Boolean = false,
        verifyContents: Boolean = false,
        propagateDeletions: Boolean = false,
        allowWeakServerEtags: Boolean = false,
        keepBothConflictCopies: Boolean = false,
        allowMassDeletes: Boolean = false,
        includeHidden: Boolean = false,
        passphrase: String = "",
        enabled: Boolean = true,
        profileId: String = "p1",
        treeUri: String? = null,
        useSyncCollection: Boolean = false,
    ) = FolderRule(
        id = id, profileId = profileId, name = name,
        localTreeUri = treeUri ?: fs.treeUriFor(treeId),
        localLabel = "Test", remotePath = remotePath, mode = mode,
        includeExtensions = include, excludeExtensions = exclude, recursive = recursive,
        deleteAfterDays = deleteAfterDays, trashRetentionDays = trashRetentionDays,
        encryptionEnabled = encryption,
        encryptFilenames = encryptFilenames,
        padEncryptedSizes = padEncryptedSizes,
        encryptFolderNames = encryptFolderNames,
        includeHidden = includeHidden,
        propagateEdits = propagateEdits, verifyContents = verifyContents,
        propagateDeletions = propagateDeletions,
        allowWeakServerEtags = allowWeakServerEtags,
        keepBothConflictCopies = keepBothConflictCopies,
        allowMassDeletes = allowMassDeletes,
        encryptedPassphrase = passphrase, enabled = enabled,
        useSyncCollection = useSyncCollection,
    )

    fun setState(
        rules: List<FolderRule>,
        synced: List<SyncedFileRecord> = emptyList(),
        settings: com.webdavsync.data.AppSettings = com.webdavsync.data.AppSettings(),
        localHashCache: List<LocalHashCacheEntry> = emptyList(),
        profile: ServerProfile = this.profile,
    ) {
        var st = AppState(
            profiles = listOf(profile),
            rules = rules,
            settings = settings,
            syncedFiles = synced,
            localHashCache = localHashCache,
        )
        store.state = st
    }

    fun record(
        rule: FolderRule,
        node: FakeLocalFs.Node,
        relativePath: String? = null,
        syncedAt: Long = 1_000L,
        direction: String = "UPLOAD",
        remoteSize: Long = node.size,
        localSize: Long = node.size,
        localModified: Long = node.lastModified,
        tombstone: Boolean = false,
        remoteModified: Long = 0L,
        remoteEtag: String? = null,
        localHash: String? = null,
        integrityMismatch: Boolean = false,
    ) = SyncedFileRecord(
        localUri = node.uri, ruleId = rule.id,
        relativePath = relativePath ?: node.name!!,
        syncedAtEpochMs = syncedAt, direction = direction,
        localSize = localSize, localModified = localModified,
        remoteSize = remoteSize, tombstone = tombstone,
        remoteModified = remoteModified, remoteEtag = remoteEtag,
        localHash = localHash, integrityMismatch = integrityMismatch,
    )
}
