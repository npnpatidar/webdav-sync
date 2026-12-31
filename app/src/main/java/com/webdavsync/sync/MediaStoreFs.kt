package com.webdavsync.sync

import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.webdavsync.data.FolderRule
import com.webdavsync.data.MediaStoreSource
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * One MediaStore row (or synthetic test row) used to build the virtual
 * photos/videos tree. Immutable and Android-free so the layout mapping is
 * pure-JVM testable.
 */
data class MediaRow(
    val id: Long,
    val displayName: String,
    /** API 29+ RELATIVE_PATH directory (usually ending with '/'), e.g. "DCIM/Camera/". */
    val relativePath: String? = null,
    /** Legacy (API <= 28) DATA absolute file path, e.g. "/storage/emulated/0/DCIM/Camera/a.jpg". */
    val absolutePath: String? = null,
    val size: Long = 0L,
    val lastModifiedMs: Long = 0L,
    val mimeType: String? = null,
    val isVideo: Boolean = false,
)

sealed interface MediaEntry {
    val path: String
    val name: String
}

data class MediaDirEntry(
    override val path: String,
    override val name: String,
    val dirs: List<MediaDirEntry>,
    val files: List<MediaFileEntry>,
) : MediaEntry

data class MediaFileEntry(
    override val path: String,
    override val name: String,
    val rowId: Long,
    val uri: String,
    val size: Long,
    val lastModifiedMs: Long,
    val mimeType: String?,
    val isVideo: Boolean,
) : MediaEntry

/** Virtual MediaStore tree: root virtual folders/files plus a flat file list. */
data class MediaTree(
    val root: MediaDirEntry,
    val files: List<MediaFileEntry>,
) {
    /** Directory at a relative path ("" = root), or null when absent. */
    fun dirAt(path: String): MediaDirEntry? {
        val normalized = path.trim('/')
        if (normalized.isEmpty()) return root
        var current = root
        for (segment in normalized.split('/')) {
            current = current.dirs.firstOrNull { it.name == segment } ?: return null
        }
        return current
    }

    fun fileAt(path: String): MediaFileEntry? = files.firstOrNull { it.path == path }
}

/**
 * Pure mapping from MediaStore rows to a virtual directory tree (AUTO-09).
 * MediaStore has no real directory entries; relative paths (API 29+) or legacy
 * DATA paths become virtual folders (e.g. DCIM/Camera/photo.jpg ->
 * DCIM, DCIM/Camera, photo.jpg). Rules:
 * - rows are filtered by [MediaStoreSource] (images/videos/both) and rows
 *   whose MIME type contradicts their media flag are skipped;
 * - unsafe/blank path segments or names are skipped fail-closed;
 * - duplicate names in the same virtual folder are deterministically
 *   disambiguated by row id (`name (id).ext`), sorted by name then id, so the
 *   tree has stable unique paths;
 * - output folders/files are sorted by name (Unicode code point order).
 */
object MediaStoreLayout {
    private fun splitSafePath(raw: String): List<String>? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (trimmed.any { it == '\\' || it == '\u0000' || it.isISOControl() }) return null
        val segments = trimmed.trim('/').split('/')
        if (segments.any { it.isEmpty() || !SafetyPaths.isSafeSegment(it) }) return null
        return segments
    }

    private fun legacyDirSegments(absolutePath: String): List<String>? {
        val trimmed = absolutePath.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it == '\\' || it == '\u0000' || it.isISOControl() }) return null
        // Reject empty path segments ("//" anywhere, including leading/trailing
        // doubles) instead of silently collapsing them: legacy DATA values
        // with doubled separators are malformed/ambiguous and fail closed.
        if (trimmed.contains("//")) return null
        val parts = trimmed.trim('/').split('/')
        if (parts.isEmpty() || parts.any { it.isEmpty() || !SafetyPaths.isSafeSegment(it) }) return null
        val prefix = when {
            parts.size >= 3 && parts[0] == "storage" && parts[1] == "emulated" && parts[2] == "0" -> 3
            parts.size >= 3 && parts[0] == "storage" && parts[1] == "self" && parts[2] == "primary" -> 3
            parts.size >= 2 && parts[0] == "storage" -> 2
            parts.size >= 2 && parts[0] == "mnt" && parts[1] == "sdcard" -> 2
            parts[0] == "sdcard" -> 1
            else -> 0
        }
        val relative = parts.drop(prefix)
        if (relative.isEmpty()) return emptyList()
        val dirs = relative.dropLast(1)
        if (dirs.any { !SafetyPaths.isSafeSegment(it) }) return null
        return dirs
    }

    private fun legacyBaseName(absolutePath: String): String? {
        val trimmed = absolutePath.trim().trimEnd('/')
        if (trimmed.isEmpty()) return null
        val base = trimmed.substringAfterLast('/')
        return base.takeIf { SafetyPaths.isSafeSegment(it) }
    }

    private data class Candidate(
        val row: MediaRow,
        val dirSegments: List<String>,
        val dirPath: String,
        val baseName: String,
    )

    private fun mimeContradicts(row: MediaRow): Boolean {
        val mime = row.mimeType?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (mime.isEmpty()) return false
        if (row.isVideo && mime.startsWith("image/")) return true
        if (!row.isVideo && mime.startsWith("video/")) return true
        return false
    }

    private fun acceptsSource(source: MediaStoreSource, row: MediaRow): Boolean = when (source) {
        MediaStoreSource.IMAGES -> !row.isVideo
        MediaStoreSource.VIDEOS -> row.isVideo
        MediaStoreSource.IMAGES_AND_VIDEOS -> true
    }

    private fun uniqueName(baseName: String, id: Long, used: MutableSet<String>): String {
        if (baseName !in used) return baseName
        val dot = baseName.lastIndexOf('.')
        val stem = if (dot > 0) baseName.substring(0, dot) else baseName
        val ext = if (dot > 0) baseName.substring(dot) else ""
        var candidate = if (ext.isNotEmpty()) "$stem ($id)$ext" else "$baseName ($id)"
        var n = 2
        while (candidate in used) {
            candidate = if (ext.isNotEmpty()) "$stem ($id-$n)$ext" else "$baseName ($id-$n)"
            n++
        }
        return candidate
    }

    fun build(source: MediaStoreSource, rows: List<MediaRow>): MediaTree {
        val candidates = mutableListOf<Candidate>()
        for (row in rows) {
            if (!acceptsSource(source, row)) continue
            if (mimeContradicts(row)) continue
            val fromRelative = row.relativePath?.trim().orEmpty()
            val dirSegments: List<String> = (when {
                fromRelative.isNotEmpty() -> splitSafePath(fromRelative)
                !row.absolutePath.isNullOrBlank() -> row.absolutePath?.let(::legacyDirSegments)
                else -> emptyList()
            }) ?: continue
            val dirPath = dirSegments.joinToString("/")
            val rawDisplay = row.displayName.trim()
            val name = when {
                rawDisplay.isNotEmpty() && SafetyPaths.isSafeSegment(rawDisplay) -> rawDisplay
                else -> row.absolutePath?.let(::legacyBaseName) ?: continue
            }
            if (!SafetyPaths.isSafeSegment(name)) continue
            candidates += Candidate(row, dirSegments, dirPath, name)
        }
        candidates.sortWith(
            compareBy<Candidate> { it.dirPath }
                .thenBy { it.baseName }
                .thenBy { it.row.id },
        )

        class MutableDir(val path: String, val name: String) {
            val dirs = LinkedHashMap<String, MutableDir>()
            val files = LinkedHashMap<String, MediaFileEntry>()
            var usedNames = HashSet<String>()
        }

        val root = MutableDir("", "")
        val allDirs = LinkedHashMap<String, MutableDir>()
        allDirs[""] = root
        val elements = mutableListOf<Pair<MutableDir, MediaFileEntry>>()

        fun ensureDir(segments: List<String>): MutableDir {
            var current = root
            var cumulative = ""
            for (segment in segments) {
                cumulative = if (cumulative.isEmpty()) segment else "$cumulative/$segment"
                current = current.dirs.getOrPut(segment) {
                    MutableDir(cumulative, segment).also { allDirs[cumulative] = it }
                }
            }
            return current
        }

        // Create every virtual directory first and reserve its name in each
        // parent before assigning file names. A file with the same name as a
        // virtual folder is deterministically disambiguated (`name (id).ext`)
        // so dirs and files can never share one child path (which would make
        // the remote tree ambiguous / fail remote listing).
        for (candidate in candidates) {
            ensureDir(candidate.dirSegments)
        }
        for (dir in allDirs.values) {
            dir.usedNames.addAll(dir.dirs.keys)
        }
        for (candidate in candidates) {
            val dir = ensureDir(candidate.dirSegments)
            val unique = uniqueName(candidate.baseName, candidate.row.id, dir.usedNames)
            dir.usedNames += unique
            val path = if (candidate.dirPath.isEmpty()) unique else "${candidate.dirPath}/$unique"
            val file = MediaFileEntry(
                path = path,
                name = unique,
                rowId = candidate.row.id,
                uri = MediaStoreUris.fileUri(candidate.row.isVideo, candidate.row.id),
                size = candidate.row.size,
                lastModifiedMs = candidate.row.lastModifiedMs,
                mimeType = candidate.row.mimeType,
                isVideo = candidate.row.isVideo,
            )
            dir.files[unique] = file
            elements += dir to file
        }

        fun freeze(dir: MutableDir): MediaDirEntry {
            val childDirs = dir.dirs.values
                .sortedBy { it.name }
                .map { freeze(it) }
            val files = dir.files.values.sortedBy { it.name }
            return MediaDirEntry(path = dir.path, name = dir.name, dirs = childDirs, files = files)
        }

        val rootEntry = freeze(root)
        val files = elements
            .map { it.second }
            .sortedWith(compareBy<MediaFileEntry> { it.path }.thenBy { it.rowId })
            .toList()
        return MediaTree(root = rootEntry, files = files)
    }
}

/** Pure MediaStore/content URI helpers shared by engine, safety and filesystem. */
object MediaStoreUris {
    const val IMAGES_COLLECTION = "content://media/external/images/media"
    const val VIDEOS_COLLECTION = "content://media/external/videos/media"

    private val FILE_URI = Regex("^content://media/external/(images|videos)/media/(\\d+)$")

    fun collectionUri(isVideo: Boolean): String = if (isVideo) VIDEOS_COLLECTION else IMAGES_COLLECTION

    fun fileUri(isVideo: Boolean, id: Long): String = "${collectionUri(isVideo)}/$id"

    fun isMediaUri(uri: String): Boolean =
        uri.startsWith("content://media/") || uri.startsWith("mediastore://")

    fun isSentinel(uri: String): Boolean = MediaStoreSource.fromTreeUri(uri) != null

    fun isMediaFileUri(uri: String): Boolean = FILE_URI.matches(uri)

    /** True for a video media file URI, false for image, null when not a media file URI. */
    fun isVideoFileUri(uri: String): Boolean? = when {
        !isMediaFileUri(uri) -> null
        uri.startsWith(VIDEOS_COLLECTION + "/") -> true
        else -> false
    }

    fun idOf(uri: String): Long? = FILE_URI.matchEntire(uri)?.groupValues?.getOrNull(2)?.toLongOrNull()
}

/**
 * Pure permission selection helper (JVM-testable). API 33+ uses the granular
 * READ_MEDIA_IMAGES / READ_MEDIA_VIDEO permissions; API 26-32 uses
 * READ_EXTERNAL_STORAGE. READ_MEDIA_VISUAL_USER_SELECTED (API 34+) grants only
 * partial ("selected photos") access. MediaStore sync requires FULL library
 * access: partial selection is detected and rejected fail-closed because
 * syncing only a subset of the library while the full collection is visible to
 * deletion planning could wrongly propagate deletions for unseen media.
 */
object MediaStorePermissions {
    const val READ_MEDIA_IMAGES = "android.permission.READ_MEDIA_IMAGES"
    const val READ_MEDIA_VIDEO = "android.permission.READ_MEDIA_VIDEO"
    const val READ_MEDIA_VISUAL_USER_SELECTED = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
    const val READ_EXTERNAL_STORAGE = "android.permission.READ_EXTERNAL_STORAGE"
    const val API_TIRAMISU = 33
    const val API_UPSIDE_DOWN_CAKE = 34

    const val PERMISSION_ERROR =
        "MediaStore permission required for photos/videos — grant full photo/video library access in the rule"
    const val PARTIAL_PERMISSION_ERROR =
        "MediaStore full photo/video library access required — partial selection is not supported for sync " +
            "(it could propagate deletions for unseen media). Grant full library access in the rule or use a SAF folder."
    const val FULL_ACCESS_GUIDANCE =
        "MediaStore sync needs full photo/video library access. Partial 'selected photos/videos' access is not " +
            "supported for sync; choose full access when prompted or use a SAF folder."
    const val DENIED_GUIDANCE =
        "Photo/video access was not granted. Grant full library access in the rule; if Android no longer shows " +
            "the prompt, open App info / settings and allow Photos and videos."
    const val SETTINGS_BUTTON_LABEL = "Open app settings"

    /** Data URI for ACTION_APPLICATION_DETAILS_SETTINGS (pure helper, JVM-testable). */
    fun appSettingsDataUri(packageName: String): String = "package:${packageName.trim()}"

    /** Permission state for MediaStore sync (full library required). */
    enum class Access { FULL, PARTIAL, DENIED }

    /** Required read permissions for all photos & videos at [apiLevel]. */
    fun required(apiLevel: Int): List<String> = required(apiLevel, MediaStoreSource.IMAGES_AND_VIDEOS)

    /** Required read permissions for [source] at [apiLevel]. */
    fun required(apiLevel: Int, source: MediaStoreSource): List<String> {
        if (apiLevel < API_TIRAMISU) return listOf(READ_EXTERNAL_STORAGE)
        return buildList {
            if (source.includesImages) add(READ_MEDIA_IMAGES)
            if (source.includesVideos) add(READ_MEDIA_VIDEO)
        }
    }

    /**
     * Permissions to request from the user for [source] at [apiLevel].
     * Android 14+ must include READ_MEDIA_VISUAL_USER_SELECTED in the request
     * so the system can present the full/selected choice; the app still only
     * accepts FULL access for sync.
     */
    fun requestPermissions(apiLevel: Int, source: MediaStoreSource): List<String> {
        val base = required(apiLevel, source)
        return if (apiLevel >= API_UPSIDE_DOWN_CAKE) base + READ_MEDIA_VISUAL_USER_SELECTED else base
    }

    private fun granted(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    /** Pure full-access check: every required read permission must be granted. */
    fun hasFullAccess(apiLevel: Int, source: MediaStoreSource, isGranted: (String) -> Boolean): Boolean =
        required(apiLevel, source).all(isGranted)

    /** True when full read access to [source] is granted on this device. */
    fun hasFullAccess(context: Context, source: MediaStoreSource): Boolean =
        hasFullAccess(Build.VERSION.SDK_INT, source) { granted(context, it) }

    /**
     * Pure partial-access check (Android 14+): the required full permissions
     * are missing while READ_MEDIA_VISUAL_USER_SELECTED is granted.
     */
    fun hasPartialAccess(apiLevel: Int, source: MediaStoreSource, isGranted: (String) -> Boolean): Boolean =
        apiLevel >= API_UPSIDE_DOWN_CAKE &&
            !hasFullAccess(apiLevel, source, isGranted) &&
            isGranted(READ_MEDIA_VISUAL_USER_SELECTED)

    fun hasPartialAccess(context: Context, source: MediaStoreSource): Boolean =
        hasPartialAccess(Build.VERSION.SDK_INT, source) { granted(context, it) }

    fun accessState(apiLevel: Int, source: MediaStoreSource, isGranted: (String) -> Boolean): Access = when {
        hasFullAccess(apiLevel, source, isGranted) -> Access.FULL
        hasPartialAccess(apiLevel, source, isGranted) -> Access.PARTIAL
        else -> Access.DENIED
    }

    fun accessState(context: Context, source: MediaStoreSource): Access =
        accessState(Build.VERSION.SDK_INT, source) { granted(context, it) }

    /**
     * True only when full access is available. Android 14+ partial selection
     * is intentionally NOT treated as sufficient for sync.
     */
    fun has(context: Context, source: MediaStoreSource): Boolean = hasFullAccess(context, source)

    /** Clear user guidance for a denied/partial permission state. */
    fun guidance(state: Access): String? = when (state) {
        Access.FULL -> null
        Access.PARTIAL -> FULL_ACCESS_GUIDANCE
        Access.DENIED -> DENIED_GUIDANCE
    }

    /** Guidance for a launcher result where [state] is still not FULL. */
    fun deniedResultMessage(state: Access, permanentlyDenied: Boolean): String? = when (state) {
        Access.FULL -> null
        Access.PARTIAL -> PARTIAL_PERMISSION_ERROR
        Access.DENIED -> if (permanentlyDenied) {
            "$DENIED_GUIDANCE (permission permanently denied — use Open app settings)"
        } else {
            DENIED_GUIDANCE
        }
    }
}

/** Rule/source consistency validation shared by persistence import and runtime. */
object MediaStoreRuleConfig {
    /**
     * Returns an error message when a rule's [FolderRule.mediaStoreSource] and
     * [FolderRule.localTreeUri] disagree, when a `mediastore://` sentinel is
     * unknown/malformed, or when a known sentinel has no source, or null when
     * consistent. SAF tree URIs and empty URIs are unaffected.
     */
    fun validate(rule: FolderRule): String? {
        val source = rule.mediaStoreSource
        val rawUri = rule.localTreeUri.trim()
        val sentinel = MediaStoreSource.fromTreeUri(rule.localTreeUri)
        val looksLikeSentinel = rawUri.startsWith("mediastore://", ignoreCase = true)
        return when {
            looksLikeSentinel && sentinel == null ->
                "Unknown or malformed MediaStore folder URI"
            source != null && sentinel == null ->
                "MediaStore source '${source.name}' does not match the local folder URI"
            source != null && rule.localTreeUri != source.treeUri ->
                "MediaStore source '${source.name}' does not match the local folder URI"
            source == null && sentinel != null ->
                "MediaStore folder URI requires a MediaStore source"
            else -> null
        }
    }
}

/**
 * Pure MediaStore write/MIME/collection policy (JVM-testable).
 *
 * Writes (downloads, rename, delete/trash) require Android 10+ (API 29): on
 * API 26-28 the app has no WRITE_EXTERNAL_STORAGE permission, so writes fail
 * closed with a clear platform message distinct from the read-permission
 * error. Downloads only write under standard MediaStore top-level directories
 * (DCIM/Pictures/Movies/Download) and never coerce unknown MIME types: a
 * target extension must map to an image or video MIME type (PNG stays
 * image/png, MP4 stays video/mp4), and the right collection is chosen from
 * that resolved MIME type.
 */
object MediaStoreWritePolicy {
    const val MIN_WRITE_API = 29
    const val WRITE_UNSUPPORTED_ERROR =
        "Two-way/download writes to MediaStore require Android 10+; use upload-only or a SAF folder"
    val ALLOWED_TOP_LEVEL_DIRS: Set<String> = setOf("DCIM", "Pictures", "Movies", "Download")

    data class ResolvedMediaWrite(val mime: String, val isVideo: Boolean)

    fun supportsWrites(apiLevel: Int): Boolean = apiLevel >= MIN_WRITE_API

    /** True when [relativePath] is a safe relative folder under an allowed top-level MediaStore dir. */
    fun isAllowedRelativeDir(relativePath: String): Boolean {
        val normalized = relativePath.trim().trim('/')
        if (normalized.isEmpty()) return false
        if (normalized.contains('\\') || normalized.any { it == '\u0000' || it.isISOControl() }) return false
        val segments = normalized.split('/')
        if (segments.any { it.isEmpty() || !SafetyPaths.isSafeSegment(it) }) return false
        return segments.first() in ALLOWED_TOP_LEVEL_DIRS
    }

    fun relativeDirError(relativePath: String): String =
        "MediaStore downloads can only write under DCIM, Pictures, Movies or Download — " +
            "refusing unsupported folder '$relativePath' (fail closed)"

    fun isVideoMime(mime: String): Boolean = mime.startsWith("video/", ignoreCase = true)
    fun isImageMime(mime: String): Boolean = mime.startsWith("image/", ignoreCase = true)

    /**
     * Distinct write-path failure message for ownership/consent failures. A
     * RecoverableSecurityException needs interactive user consent and cannot be
     * granted by background sync; a plain SecurityException on a write/delete
     * after read permission was verified is an ownership/auth failure, never
     * reported as a missing read grant.
     */
    fun writeSecurityMessage(recoverable: Boolean, action: String, name: String?): String {
        val label = name ?: "media item"
        return if (recoverable) {
            "MediaStore $action for '$label' needs user consent on this device; " +
                "background sync cannot grant consent — confirm manually or use a SAF folder"
        } else {
            "MediaStore $action blocked for '$label': ownership/consent required " +
                "(not a read-permission problem) — this app does not own the media item; " +
                "use a SAF folder or manage it manually"
        }
    }

    /**
     * Resolves the exact MIME type for a MediaStore write from the target file
     * name first (so extension and MIME always agree), falling back to an
     * explicit image or video hint. Unknown/octet-stream/unsupported types
     * return null (callers reject clearly; no JPEG coercion).
     */
    fun resolveMime(name: String, mimeHint: String?): String? {
        val fromName = MimeTypes.of(name).trim().lowercase(Locale.ROOT)
        if (isImageMime(fromName) || isVideoMime(fromName)) return fromName
        val hint = mimeHint?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (isImageMime(hint) || isVideoMime(hint)) return hint
        return null
    }

    fun resolveForWrite(
        source: MediaStoreSource,
        name: String,
        mimeHint: String?,
    ): ResolvedMediaWrite {
        val mime = resolveMime(name, mimeHint)
            ?: throw IOException(
                "Unsupported media type for MediaStore sync '$name' (hint '${mimeHint.orEmpty()}'): " +
                    "only photo/image and video types are supported; unknown types are rejected, not coerced",
            )
        val isVideo = isVideoMime(mime)
        if (source == MediaStoreSource.IMAGES && isVideo) {
            throw IOException("Cannot download a video into a photos-only MediaStore source")
        }
        if (source == MediaStoreSource.VIDEOS && !isVideo) {
            throw IOException("Cannot download a photo into a videos-only MediaStore source")
        }
        return ResolvedMediaWrite(mime = mime, isVideo = isVideo)
    }
}

/** Pure MediaStore row-cap helper (JVM-testable): fail loudly above the cap. */
object MediaStoreQueryLimits {
    const val MAX_LISTED_ROWS = 50_000

    fun exceedsCap(count: Int): Boolean = count > MAX_LISTED_ROWS

    fun errorForOverflow(collection: String, count: Int): IOException? =
        if (!exceedsCap(count)) {
            null
        } else {
            IOException(
                "MediaStore $collection collection has more than $MAX_LISTED_ROWS items " +
                    "(${count}${if (count > MAX_LISTED_ROWS) "+" else ""}); sync stopped safely instead of " +
                    "silently omitting media — use a SAF folder or filter the library",
            )
        }
}

/**
 * Virtual MediaStore filesystem for photos/videos (AUTO-09).
 *
 * Reads query MediaStore Images/Video collections independently (API 29+
 * RELATIVE_PATH, or legacy DATA on API <= 28), build a cached virtual
 * directory tree once per source per instance (invalidated on local
 * mutations), and stream content through ContentResolver. Each collection is
 * capped at [MAX_LISTED_ROWS]; exceeding the cap fails loudly instead of
 * silently omitting media (images can never starve videos). Full library read
 * access is required: Android 14+ partial selection is rejected fail-closed.
 * SecurityException is translated to a controlled IOException with clear
 * permission/ownership guidance.
 *
 * Downloads/two-way writes require Android 10+ (API 29) because the app holds
 * no WRITE_EXTERNAL_STORAGE; on API 26-28 writes fail with a distinct
 * actionable message. Writes use the exact target MIME type/extension (PNG
 * stays image/png, MP4 stays video/mp4; unknown MIME types are rejected, never
 * coerced) and the matching images/videos collection, only under standard
 * MediaStore top-level directories (DCIM/Pictures/Movies/Download), with
 * IS_PENDING during writes and promotion update of DISPLAY_NAME/RELATIVE_PATH/
 * MIME_TYPE with collision checks. A file at the virtual root cannot be
 * represented safely and is rejected fail-closed. Deleting/renaming other
 * apps' media may require OS user consent (RecoverableSecurityException);
 * background sync reports a controlled per-file ownership/consent failure.
 */
class MediaStoreLocalFs(context: Context) : LocalFs {
    companion object {
        const val MAX_LISTED_ROWS = MediaStoreQueryLimits.MAX_LISTED_ROWS
        const val PERMISSION_ERROR = MediaStorePermissions.PERMISSION_ERROR
    }

    private val appContext = context.applicationContext
    private val resolver get() = appContext.contentResolver
    private val cache = ConcurrentHashMap<MediaStoreSource, MediaTree>()
    private val cacheLock = Any()

    private class MediaNode(
        override val uri: String,
        override val name: String?,
        override val isDirectory: Boolean,
        override val size: Long = 0L,
        override val lastModified: Long = 0L,
        val existsFlag: Boolean = true,
        val mediaSource: MediaStoreSource? = null,
        val relativePath: String = "",
        val rowId: Long = -1L,
        val isVideo: Boolean = false,
        val mimeType: String? = null,
    ) : FsNode {
        override val isFile: Boolean get() = !isDirectory
        override fun exists(): Boolean = existsFlag
    }

    private fun permissionIOException(source: MediaStoreSource): IOException {
        val state = MediaStorePermissions.accessState(appContext, source)
        val message = if (state == MediaStorePermissions.Access.PARTIAL) {
            MediaStorePermissions.PARTIAL_PERMISSION_ERROR
        } else {
            MediaStorePermissions.PERMISSION_ERROR
        }
        return IOException(message)
    }

    private fun requirePermission(source: MediaStoreSource) {
        if (!MediaStorePermissions.hasFullAccess(appContext, source)) throw permissionIOException(source)
    }

    private fun requireWriteSupport() {
        if (!MediaStoreWritePolicy.supportsWrites(Build.VERSION.SDK_INT)) {
            throw IOException(MediaStoreWritePolicy.WRITE_UNSUPPORTED_ERROR)
        }
    }

    /**
     * Maps write-path SecurityExceptions to a controlled IOException with a
     * distinct ownership/consent message (never the missing read-grant text).
     * RecoverableSecurityException (API 29+) requires interactive user consent
     * and cannot be satisfied by background sync.
     */
    private fun writeSecurityIOException(
        e: SecurityException,
        action: String,
        name: String?,
    ): IOException {
        val label = name ?: "media item"
        val recoverable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            e is android.app.RecoverableSecurityException
        val message = MediaStoreWritePolicy.writeSecurityMessage(recoverable, action, label)
        return IOException(message, e)
    }

    private fun sourceForFileUri(uri: String): MediaStoreSource? = when (MediaStoreUris.isVideoFileUri(uri)) {
        true -> MediaStoreSource.VIDEOS
        false -> MediaStoreSource.IMAGES
        null -> null
    }

    private fun requirePermissionForNode(node: FsNode) {
        val media = node as? MediaNode
            ?: throw IOException("Not a MediaStore node: ${node.uri}")
        val source = media.mediaSource ?: sourceForFileUri(node.uri)
            ?: MediaStoreSource.fromTreeUri(node.uri)
            ?: throw IOException(MediaStorePermissions.PERMISSION_ERROR)
        requirePermission(source)
    }

    override fun tree(treeUri: String): FsNode? {
        val source = MediaStoreSource.fromTreeUri(treeUri) ?: return null
        return rootNode(source)
    }

    private fun rootNode(source: MediaStoreSource): MediaNode = MediaNode(
        uri = source.treeUri,
        name = source.displayLabel,
        isDirectory = true,
        mediaSource = source,
        relativePath = "",
    )

    private fun encodeVirtualPath(path: String): String =
        URLEncoder.encode(path, "UTF-8").replace("+", "%20")

    private fun dirNode(source: MediaStoreSource, entry: MediaDirEntry): MediaNode = MediaNode(
        uri = "${source.treeUri}/dir/${encodeVirtualPath(entry.path)}",
        name = entry.name,
        isDirectory = true,
        mediaSource = source,
        relativePath = entry.path,
    )

    private fun fileNode(source: MediaStoreSource, entry: MediaFileEntry): MediaNode = MediaNode(
        uri = entry.uri,
        name = entry.name,
        isDirectory = false,
        size = entry.size,
        lastModified = entry.lastModifiedMs,
        mediaSource = source,
        relativePath = entry.path,
        rowId = entry.rowId,
        isVideo = entry.isVideo,
        mimeType = entry.mimeType,
    )

    private fun invalidateCache() {
        cache.clear()
    }

    private fun projection(): Array<String> {
        val base = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.MIME_TYPE,
        )
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            base + MediaStore.MediaColumns.RELATIVE_PATH
        } else {
            @Suppress("DEPRECATION")
            base + MediaStore.MediaColumns.DATA
        }
    }

    private fun columnIndex(cursor: android.database.Cursor, name: String): Int =
        runCatching { cursor.getColumnIndex(name) }.getOrDefault(-1)

    private fun readCursorRow(
        cursor: android.database.Cursor,
        isVideo: Boolean,
        fallbackId: Long = -1L,
    ): MediaRow? {
        val idIdx = columnIndex(cursor, MediaStore.MediaColumns._ID)
        val nameIdx = columnIndex(cursor, MediaStore.MediaColumns.DISPLAY_NAME)
        val sizeIdx = columnIndex(cursor, MediaStore.MediaColumns.SIZE)
        val modifiedIdx = columnIndex(cursor, MediaStore.MediaColumns.DATE_MODIFIED)
        val mimeIdx = columnIndex(cursor, MediaStore.MediaColumns.MIME_TYPE)
        val id = if (idIdx >= 0 && !cursor.isNull(idIdx)) cursor.getLong(idIdx) else fallbackId
        if (id < 0L) return null
        val displayName = if (nameIdx >= 0 && !cursor.isNull(nameIdx)) cursor.getString(nameIdx).orEmpty() else ""
        val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else -1L
        val modifiedSeconds = if (modifiedIdx >= 0 && !cursor.isNull(modifiedIdx)) cursor.getLong(modifiedIdx) else 0L
        val mime = if (mimeIdx >= 0 && !cursor.isNull(mimeIdx)) cursor.getString(mimeIdx) else null
        val relativePath = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val relIdx = columnIndex(cursor, MediaStore.MediaColumns.RELATIVE_PATH)
            if (relIdx >= 0 && !cursor.isNull(relIdx)) cursor.getString(relIdx) else null
        } else {
            null
        }
        val absolutePath = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            val dataIdx = columnIndex(cursor, MediaStore.MediaColumns.DATA)
            @Suppress("DEPRECATION")
            if (dataIdx >= 0 && !cursor.isNull(dataIdx)) cursor.getString(dataIdx) else null
        } else {
            null
        }
        return MediaRow(
            id = id,
            displayName = displayName,
            relativePath = relativePath,
            absolutePath = absolutePath,
            size = size,
            lastModifiedMs = modifiedSeconds.coerceAtLeast(0L) * 1000L,
            mimeType = mime,
            isVideo = isVideo,
        )
    }

    private fun queryRows(source: MediaStoreSource): List<MediaRow> {
        val rows = mutableListOf<MediaRow>()
        fun queryCollection(uri: Uri, collectionName: String, isVideo: Boolean) {
            val cursor = try {
                resolver.query(
                    uri,
                    projection(),
                    null,
                    null,
                    "${MediaStore.MediaColumns._ID} ASC",
                )
            } catch (e: SecurityException) {
                throw permissionIOException(source)
            } catch (e: Exception) {
                throw IOException(
                    "Cannot query MediaStore media: ${e.message ?: e.javaClass.simpleName}",
                    e,
                )
            }
            cursor?.use { c ->
                var count = 0
                while (c.moveToNext()) {
                    count++
                    MediaStoreQueryLimits.errorForOverflow(collectionName, count)?.let { throw it }
                    readCursorRow(c, isVideo)?.let { rows += it }
                }
            }
        }
        // Each collection is queried independently and has its own overflow
        // check so a huge images collection can never silently starve videos.
        if (source.includesImages) {
            queryCollection(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "images", isVideo = false)
        }
        if (source.includesVideos) {
            queryCollection(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "videos", isVideo = true)
        }
        return rows
    }

    private fun treeFor(source: MediaStoreSource): MediaTree {
        // Permission must be re-checked BEFORE returning a cached tree so a
        // revoked/partial grant can never reuse stale listing data.
        requirePermission(source)
        synchronized(cacheLock) { cache[source]?.let { return it } }
        val tree = MediaStoreLayout.build(source, queryRows(source))
        synchronized(cacheLock) { cache[source] = tree }
        return tree
    }

    override fun single(uri: String): FsNode? {
        MediaStoreSource.fromTreeUri(uri)?.let { return rootNode(it) }
        if (!MediaStoreUris.isMediaFileUri(uri)) return null
        val isVideo = MediaStoreUris.isVideoFileUri(uri) ?: return null
        val source = if (isVideo) MediaStoreSource.VIDEOS else MediaStoreSource.IMAGES
        requirePermission(source)
        val parsed = uri.toUri()
        val cursor = try {
            resolver.query(parsed, projection(), null, null, null)
        } catch (e: SecurityException) {
            throw permissionIOException(source)
        } catch (e: Exception) {
            throw IOException(
                "Cannot read MediaStore item: ${e.message ?: e.javaClass.simpleName}",
                e,
            )
        } ?: return null
        cursor.use { c ->
            if (!c.moveToFirst()) return null
            val row = readCursorRow(c, isVideo, fallbackId = MediaStoreUris.idOf(uri) ?: -1L)
                ?: return null
            val layout = MediaStoreLayout.build(source, listOf(row))
            val file = layout.files.firstOrNull() ?: return null
            return fileNode(source, file)
        }
    }

    override fun canRead(node: FsNode): Boolean {
        val media = node as? MediaNode ?: return false
        val source = media.mediaSource ?: sourceForFileUri(media.uri)
            ?: MediaStoreSource.fromTreeUri(media.uri)
            ?: return false
        return MediaStorePermissions.hasFullAccess(appContext, source)
    }

    override fun children(dir: FsNode): List<FsNode> {
        val media = dir as? MediaNode
            ?: throw IOException("Not a MediaStore folder: ${dir.uri}")
        if (!media.isDirectory) return emptyList()
        val source = media.mediaSource
            ?: MediaStoreSource.fromTreeUri(media.uri)
            ?: throw IOException("Unknown MediaStore source: ${media.uri}")
        val tree = try {
            treeFor(source)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Cannot list MediaStore media: ${e.message ?: e.javaClass.simpleName}", e)
        }
        val entry = if (media.relativePath.isEmpty()) tree.root else tree.dirAt(media.relativePath)
        if (entry == null) return emptyList()
        val out = mutableListOf<FsNode>()
        entry.dirs.forEach { out += dirNode(source, it) }
        entry.files.forEach { out += fileNode(source, it) }
        return out
    }

    override fun openInput(node: FsNode): InputStream? {
        if (!MediaStoreUris.isMediaFileUri(node.uri)) return null
        requirePermissionForNode(node)
        return try {
            resolver.openInputStream(node.uri.toUri())
        } catch (e: SecurityException) {
            throw permissionIOExceptionForNode(node)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException(
                "Cannot open media '${node.name ?: node.uri}': ${e.message ?: e.javaClass.simpleName}",
                e,
            )
        }
    }

    private fun permissionIOExceptionForNode(node: FsNode): IOException {
        val source = (node as? MediaNode)?.mediaSource ?: sourceForFileUri(node.uri)
        return if (source != null) permissionIOException(source) else IOException(MediaStorePermissions.PERMISSION_ERROR)
    }

    private fun clearPending(uri: Uri) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        runCatching {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, values, null, null)
        }
    }

    private fun wrapPendingClear(uri: Uri, delegate: OutputStream): OutputStream =
        object : OutputStream() {
            override fun write(b: Int) = delegate.write(b)
            override fun write(b: ByteArray) = delegate.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = delegate.write(b, off, len)
            override fun flush() = delegate.flush()
            override fun close() {
                try {
                    delegate.close()
                } finally {
                    clearPending(uri)
                }
            }
        }

    override fun openOutput(node: FsNode, mode: String): OutputStream? {
        if (!MediaStoreUris.isMediaFileUri(node.uri)) return null
        requirePermissionForNode(node)
        requireWriteSupport()
        return try {
            val out = resolver.openOutputStream(node.uri.toUri(), mode) ?: return null
            if (mode.startsWith("r")) out else wrapPendingClear(node.uri.toUri(), out)
        } catch (e: SecurityException) {
            throw writeSecurityIOException(e, "write", node.name)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException(
                "Cannot write media '${node.name ?: node.uri}': ${e.message ?: e.javaClass.simpleName}",
                e,
            )
        }
    }

    private fun safeParentDir(media: MediaNode): String {
        val path = media.relativePath.trim('/')
        if (path.isEmpty()) return ""
        if (!SafetyPaths.isSafeRelativePath(path)) {
            throw IOException("unsafe MediaStore folder path blocked (UNSAFE_PATH)")
        }
        return path
    }

    private fun requireAllowedRelativeDir(dirPath: String) {
        if (!MediaStoreWritePolicy.isAllowedRelativeDir(dirPath)) {
            throw IOException(MediaStoreWritePolicy.relativeDirError(dirPath))
        }
    }

    override fun createFile(parent: FsNode, mime: String, name: String): FsNode? {
        if (!SafetyPaths.isSafeSegment(name)) throw IOException("unsafe MediaStore file name blocked")
        val parentMedia = parent as? MediaNode
            ?: throw IOException("Not a MediaStore folder: ${parent.uri}")
        val source = parentMedia.mediaSource
            ?: MediaStoreSource.fromTreeUri(parentMedia.uri)
            ?: throw IOException("Unknown MediaStore source: ${parent.uri}")
        requireWriteSupport()
        requirePermission(source)
        val dirPath = safeParentDir(parentMedia)
        if (dirPath.isEmpty()) {
            throw IOException(
                "Cannot create a MediaStore file at the virtual media root — sync into a subfolder instead",
            )
        }
        requireAllowedRelativeDir(dirPath)
        val resolved = MediaStoreWritePolicy.resolveForWrite(source, name, mime)
        val isVideo = resolved.isVideo
        val collection = if (isVideo) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, resolved.mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$dirPath/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val inserted = try {
            resolver.insert(collection, values)
        } catch (e: SecurityException) {
            throw writeSecurityIOException(e, "create", name)
        } catch (e: Exception) {
            throw IOException(
                "Cannot create MediaStore file '$name': ${e.message ?: e.javaClass.simpleName}",
                e,
            )
        } ?: throw IOException("Cannot create MediaStore file '$name'")
        invalidateCache()
        val insertedUri = inserted.toString()
        val queried = runCatching { single(insertedUri) }.getOrNull()
        if (queried != null) return queried
        return MediaNode(
            uri = insertedUri,
            name = name,
            isDirectory = false,
            size = 0L,
            lastModified = System.currentTimeMillis(),
            mediaSource = source,
            relativePath = "$dirPath/$name",
            rowId = MediaStoreUris.idOf(insertedUri) ?: -1L,
            isVideo = isVideo,
            mimeType = resolved.mime,
        )
    }

    override fun createDirectory(parent: FsNode, name: String): FsNode? {
        if (!SafetyPaths.isSafeSegment(name)) throw IOException("unsafe MediaStore folder name blocked")
        val parentMedia = parent as? MediaNode
            ?: throw IOException("Not a MediaStore folder: ${parent.uri}")
        val source = parentMedia.mediaSource
            ?: MediaStoreSource.fromTreeUri(parentMedia.uri)
            ?: throw IOException("Unknown MediaStore source: ${parent.uri}")
        requireWriteSupport()
        requirePermission(source)
        val parentPath = safeParentDir(parentMedia)
        val newPath = if (parentPath.isEmpty()) name else "$parentPath/$name"
        return MediaNode(
            uri = "${source.treeUri}/dir/${encodeVirtualPath(newPath)}",
            name = name,
            isDirectory = true,
            mediaSource = source,
            relativePath = newPath,
        )
    }

    override fun delete(node: FsNode): Boolean {
        if (!SafetyPaths.isSafeLocalDeleteUri(node.uri, node.name)) return false
        if (!MediaStoreUris.isMediaFileUri(node.uri)) return false
        val source = sourceForFileUri(node.uri) ?: return false
        // MediaStore writes/deletes on API 26-28 fail clearly (no
        // WRITE_EXTERNAL_STORAGE); this is distinct from read permission.
        requireWriteSupport()
        requirePermission(source)
        return try {
            resolver.delete(node.uri.toUri(), null, null) > 0
        } catch (e: SecurityException) {
            // Never let SecurityException/RecoverableSecurityException escape:
            // surface a controlled per-file ownership/consent failure instead.
            throw writeSecurityIOException(e, "delete", node.name)
        } catch (e: Exception) {
            false
        } finally {
            invalidateCache()
        }
    }

    private fun hasRenameCollision(
        collection: Uri,
        rowId: Long,
        dirPath: String,
        newName: String,
    ): Boolean {
        return try {
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND " +
                "${MediaStore.MediaColumns.RELATIVE_PATH}=?"
            val args = arrayOf(newName, "$dirPath/")
            val cursor = resolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID),
                selection,
                args,
                null,
            ) ?: return true
            cursor.use { c ->
                while (c.moveToNext()) {
                    val id = if (!c.isNull(0)) c.getLong(0) else -1L
                    if (id != rowId) return true
                }
            }
            false
        } catch (e: SecurityException) {
            throw writeSecurityIOException(e, "rename", newName)
        } catch (_: Exception) {
            // Cannot prove the target name is free: fail closed.
            true
        }
    }

    override fun rename(node: FsNode, newName: String): Boolean {
        if (!SafetyPaths.isSafeSegment(newName)) return false
        if (!MediaStoreUris.isMediaFileUri(node.uri)) return false
        val source = sourceForFileUri(node.uri) ?: return false
        requireWriteSupport()
        requirePermission(source)
        val media = node as? MediaNode
        if (media != null && media.name == newName) return true
        val dirPath = media?.relativePath.orEmpty().substringBeforeLast('/', "")
        if (dirPath.isNotEmpty()) requireAllowedRelativeDir(dirPath)
        val currentMime = media?.mimeType?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { MediaStoreWritePolicy.isImageMime(it) || MediaStoreWritePolicy.isVideoMime(it) }
        val resolvedMime = MediaStoreWritePolicy.resolveMime(newName, currentMime)
        val currentNodeIsVideo = media?.isVideo ?: MediaStoreUris.isVideoFileUri(node.uri) ?: false
        // Promotion must never move a row across image/video collections via a
        // DISPLAY_NAME update. Returning false lets the engine's verified copy
        // fallback create the correct target in the right collection.
        if (resolvedMime != null && MediaStoreWritePolicy.isVideoMime(resolvedMime) != currentNodeIsVideo) {
            return false
        }
        // Keep an existing valid MIME type when it disagrees with the name
        // extension (for example trash rename of legacy metadata); promotion
        // temps already carry the final target MIME so it is updated when needed.
        val targetMime = when {
            currentMime != null && resolvedMime != null && currentMime != resolvedMime -> currentMime
            resolvedMime != null -> resolvedMime
            else -> currentMime
        }
        val collection = if (currentNodeIsVideo) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val rowId = media?.rowId?.takeIf { it >= 0L } ?: MediaStoreUris.idOf(node.uri) ?: -1L
        if (hasRenameCollision(collection, rowId, dirPath, newName)) return false
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, newName)
            if (dirPath.isNotEmpty()) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$dirPath/")
            }
            targetMime?.let { put(MediaStore.MediaColumns.MIME_TYPE, it) }
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }
        return try {
            val count = resolver.update(node.uri.toUri(), values, null, null)
            count > 0
        } catch (e: SecurityException) {
            throw writeSecurityIOException(e, "rename", node.name)
        } catch (e: Exception) {
            false
        } finally {
            invalidateCache()
        }
    }

    override fun siblingUri(treeUri: String, node: FsNode, name: String): String? {
        val source = MediaStoreSource.fromTreeUri(treeUri) ?: return null
        if (!SafetyPaths.isSafeSegment(name)) return null
        val tree = runCatching { treeFor(source) }.getOrNull() ?: return null
        val nodePath = (node as? MediaNode)?.relativePath
            ?: return null
        val parentPath = nodePath.substringBeforeLast('/', "")
        val targetPath = if (parentPath.isEmpty()) name else "$parentPath/$name"
        val file = tree.fileAt(targetPath) ?: return null
        return file.uri
    }

    override fun spoolFile(prefix: String, suffix: String): File =
        File.createTempFile(prefix, suffix, appContext.cacheDir)
}

/**
 * Composite production filesystem: MediaStore for `mediastore://` sentinels and
 * `content://media/...` document URIs, existing SAF implementation for
 * everything else (existing SAF behavior/tests unchanged).
 */
class AndroidLocalFs(context: Context) : LocalFs {
    private val appContext = context.applicationContext
    private val saf = SafLocalFs(appContext)
    private val media = MediaStoreLocalFs(appContext)

    private fun isMedia(uri: String): Boolean = MediaStoreUris.isMediaUri(uri)

    override fun tree(treeUri: String): FsNode? =
        if (isMedia(treeUri)) media.tree(treeUri) else saf.tree(treeUri)

    override fun single(uri: String): FsNode? =
        if (isMedia(uri)) media.single(uri) else saf.single(uri)

    override fun canRead(node: FsNode): Boolean =
        if (isMedia(node.uri)) media.canRead(node) else saf.canRead(node)

    override fun children(dir: FsNode): List<FsNode> =
        if (isMedia(dir.uri)) media.children(dir) else saf.children(dir)

    override fun openInput(node: FsNode): InputStream? =
        if (isMedia(node.uri)) media.openInput(node) else saf.openInput(node)

    override fun openOutput(node: FsNode, mode: String): OutputStream? =
        if (isMedia(node.uri)) media.openOutput(node, mode) else saf.openOutput(node, mode)

    override fun createFile(parent: FsNode, mime: String, name: String): FsNode? =
        if (isMedia(parent.uri)) media.createFile(parent, mime, name) else saf.createFile(parent, mime, name)

    override fun createDirectory(parent: FsNode, name: String): FsNode? =
        if (isMedia(parent.uri)) media.createDirectory(parent, name) else saf.createDirectory(parent, name)

    override fun delete(node: FsNode): Boolean =
        if (isMedia(node.uri)) media.delete(node) else saf.delete(node)

    override fun rename(node: FsNode, newName: String): Boolean =
        if (isMedia(node.uri)) media.rename(node, newName) else saf.rename(node, newName)

    override fun siblingUri(treeUri: String, node: FsNode, name: String): String? =
        if (isMedia(treeUri)) media.siblingUri(treeUri, node, name) else saf.siblingUri(treeUri, node, name)

    override fun spoolFile(prefix: String, suffix: String): File = saf.spoolFile(prefix, suffix)

    override fun accessHint(treeUri: String): String? {
        if (!isMedia(treeUri)) return null
        val source = MediaStoreSource.fromTreeUri(treeUri) ?: return null
        return when (MediaStorePermissions.accessState(appContext, source)) {
            MediaStorePermissions.Access.PARTIAL -> MediaStorePermissions.PARTIAL_PERMISSION_ERROR
            else -> null
        }
    }
}

/** Pure content-hash dedupe selection helper for MediaStore rules (AUTO-09). */
object MediaDedupe {
    data class HashedFile(val relativePath: String, val hash: String)

    data class Selection(
        /** Paths to keep, deterministic (one lexicographically smallest path per hash). */
        val keptPaths: Set<String>,
        /** Skipped duplicate path -> kept path with identical content hash. */
        val duplicateToKept: Map<String, String>,
    )

    /**
     * Groups [files] by content hash; within each group keeps the
     * lexicographically smallest relative path and maps every other path to
     * it. Blank hashes are ignored (file treated as unique).
     */
    fun selectUnique(files: List<HashedFile>): Selection {
        val groups = LinkedHashMap<String, MutableList<String>>()
        val uniqueBlank = mutableSetOf<String>()
        for (file in files) {
            val hash = file.hash.trim()
            if (hash.isEmpty()) {
                uniqueBlank += file.relativePath
                continue
            }
            groups.getOrPut(hash) { mutableListOf() } += file.relativePath
        }
        val kept = mutableSetOf<String>()
        val duplicates = LinkedHashMap<String, String>()
        for (paths in groups.values) {
            val sorted = paths.distinct().sorted()
            if (sorted.isEmpty()) continue
            val keeper = sorted.first()
            kept += keeper
            for (duplicate in sorted.drop(1)) duplicates[duplicate] = keeper
        }
        kept += uniqueBlank
        return Selection(keptPaths = kept, duplicateToKept = duplicates)
    }
}
