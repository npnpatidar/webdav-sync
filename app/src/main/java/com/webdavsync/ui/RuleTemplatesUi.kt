package com.webdavsync.ui

import com.webdavsync.data.MediaStoreSource
import com.webdavsync.data.SyncMode

/**
 * Pure, JVM-testable built-in rule templates (RULE-03). Templates only set
 * sync direction, file-type filters, subfolder/hidden options and optional
 * exclude patterns; they never touch encryption, server/folder paths,
 * schedules, battery settings or notifications.
 */
object RuleTemplatesUi {

    const val PHOTO_PRESET_CSV = "jpg,jpeg,png,gif,webp,heic,mp4,mov,mkv"
    const val DOCUMENT_PRESET_CSV = "pdf,txt,md,doc,docx,xls,xlsx,ppt,pptx,odt,ods,odp,csv"

    val PHOTO_EXTENSIONS: List<String> =
        listOf("jpg", "jpeg", "png", "gif", "webp", "heic", "mp4", "mov", "mkv")
    val DOCUMENT_EXTENSIONS: List<String> =
        listOf("pdf", "txt", "md", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp", "csv")
    val LARGE_MEDIA_EXTENSIONS: List<String> = PHOTO_EXTENSIONS +
        listOf("dng", "raw", "arw", "cr2", "nef", "mts", "m4v")

    /** Existing file-type preset chips (kept byte-for-byte compatible). */
    val fileTypePresets: List<Pair<String, String>> = listOf(
        "" to "All file types",
        PHOTO_PRESET_CSV to "Photos & videos",
        DOCUMENT_PRESET_CSV to "Documents",
    )

    data class RuleTemplate(
        val id: String,
        val title: String,
        val description: String,
        val mode: SyncMode,
        val includeExtensions: List<String>,
        val excludeExtensions: List<String> = emptyList(),
        val recursive: Boolean = true,
        val includeHidden: Boolean = false,
        val excludePatterns: List<String> = emptyList(),
        /** AUTO-09: non-null selects a device MediaStore collection source. */
        val mediaStoreSource: MediaStoreSource? = null,
        /**
         * Optional destructive-setting overrides (null = preserve current).
         * The camera template explicitly sets delete-after=0 and disables
         * propagation/conflict copies so its "never deletes or downloads local
         * media" claim stays true even when applied over an edited rule.
         */
        val deleteAfterDays: Int? = null,
        val propagateEdits: Boolean? = null,
        val verifyContents: Boolean? = null,
        val propagateDeletions: Boolean? = null,
        val keepBothConflictCopies: Boolean? = null,
    )

    /**
     * Form fields a template can overwrite; all other form state stays
     * unchanged. The trailing non-template fields are carried through by
     * [apply] so callers/tests can verify templates never touch them.
     */
    data class FormValues(
        val mode: SyncMode = SyncMode.TWO_WAY,
        val includeExtensionsText: String = "",
        val excludeExtensionsText: String = "",
        val recursive: Boolean = true,
        val includeHidden: Boolean = false,
        val filterDraft: FilterFormUi.AdvancedFilterDraft = FilterFormUi.AdvancedFilterDraft(),
        val name: String = "",
        val remotePath: String = "",
        val encryptionEnabled: Boolean = false,
        val scheduleHours: Int = 0,
        val mediaStoreSource: MediaStoreSource? = null,
        val localTreeUri: String = "",
        val localLabel: String = "",
        val mediaStoreDedupeByHash: Boolean = true,
        val deleteDaysText: String = "0",
        val propagateEdits: Boolean = false,
        val verifyContents: Boolean = false,
        val propagateDeletions: Boolean = false,
        val keepBothConflictCopies: Boolean = false,
        /**
         * DAV-02 S5 opt-in carried through template application unchanged
         * (no template manages it; S6 exposes the per-rule toggle).
         */
        val useSyncCollection: Boolean = false,
    )

    val templates: List<RuleTemplate> = listOf(
        RuleTemplate(
            id = "all_files",
            title = "All files (two-way)",
            description = "Complete two-way sync of every file type in subfolders; hidden files stay skipped.",
            mode = SyncMode.TWO_WAY,
            includeExtensions = emptyList(),
            recursive = true,
            includeHidden = false,
        ),
        RuleTemplate(
            id = "photos_backup",
            title = "Photos backup",
            description = "Upload-only backup of photos and videos in subfolders; hidden files and temp files skipped.",
            mode = SyncMode.UPLOAD_ONLY,
            includeExtensions = PHOTO_EXTENSIONS,
            recursive = true,
            includeHidden = false,
            excludePatterns = listOf("*.tmp", "*.part"),
        ),
        RuleTemplate(
            id = "documents_two_way",
            title = "Documents two-way",
            description = "Two-way sync of common document types in subfolders; hidden files skipped.",
            mode = SyncMode.TWO_WAY,
            includeExtensions = DOCUMENT_EXTENSIONS,
            recursive = true,
            includeHidden = false,
        ),
        RuleTemplate(
            id = "offline_mirror",
            title = "Offline mirror",
            description = "Download-only copy of all server files and subfolders to this phone; pick the remote folder first.",
            mode = SyncMode.DOWNLOAD_ONLY,
            includeExtensions = emptyList(),
            recursive = true,
            includeHidden = false,
        ),
        RuleTemplate(
            id = "large_media_backup",
            title = "Large media backup",
            description = "Upload-only backup of photos, videos and RAW files in subfolders; hidden and temp files skipped.",
            mode = SyncMode.UPLOAD_ONLY,
            includeExtensions = LARGE_MEDIA_EXTENSIONS,
            recursive = true,
            includeHidden = false,
            excludePatterns = listOf("*.tmp", "*.part"),
        ),
        RuleTemplate(
            id = "camera_backup",
            title = "Camera backup (photos & videos)",
            description = "Upload-only backup of device photos and videos through MediaStore; " +
                "never deletes or downloads local media; duplicate content skipped by hash.",
            mode = SyncMode.UPLOAD_ONLY,
            includeExtensions = PHOTO_EXTENSIONS,
            recursive = true,
            includeHidden = false,
            excludePatterns = listOf("*.tmp", "*.part"),
            mediaStoreSource = MediaStoreSource.IMAGES_AND_VIDEOS,
            deleteAfterDays = 0,
            propagateEdits = false,
            verifyContents = false,
            propagateDeletions = false,
            keepBothConflictCopies = false,
        ),
    )

    fun templateById(id: String): RuleTemplate? = templates.firstOrNull { it.id == id }

    /** Applies a template over the template-managed form fields. */
    fun apply(template: RuleTemplate, current: FormValues): FormValues {
        val media = template.mediaStoreSource
        val currentWasMedia = current.mediaStoreSource != null ||
            MediaStoreSource.fromTreeUri(current.localTreeUri) != null
        return current.copy(
            mode = template.mode,
            includeExtensionsText = template.includeExtensions.joinToString(","),
            excludeExtensionsText = template.excludeExtensions.joinToString(","),
            recursive = template.recursive,
            includeHidden = template.includeHidden,
            filterDraft = FilterFormUi.AdvancedFilterDraft(
                excludePatternsText = FilterFormUi.formatPatternLines(template.excludePatterns),
            ),
            mediaStoreSource = media,
            localTreeUri = when {
                media != null -> media.treeUri
                currentWasMedia -> ""
                else -> current.localTreeUri
            },
            localLabel = when {
                media != null -> media.displayLabel
                currentWasMedia -> ""
                else -> current.localLabel
            },
            mediaStoreDedupeByHash = if (media != null) true else current.mediaStoreDedupeByHash,
            deleteDaysText = template.deleteAfterDays?.toString() ?: current.deleteDaysText,
            propagateEdits = template.propagateEdits ?: current.propagateEdits,
            verifyContents = when {
                template.propagateEdits == false || template.verifyContents == false -> false
                else -> template.verifyContents ?: current.verifyContents
            },
            propagateDeletions = template.propagateDeletions ?: current.propagateDeletions,
            keepBothConflictCopies = if (template.mode != SyncMode.TWO_WAY) {
                false
            } else {
                template.keepBothConflictCopies ?: current.keepBothConflictCopies
            },
        )
    }

    private fun FormValues.withoutDateProvenance(): FormValues = copy(
        filterDraft = filterDraft.copy(
            initialModifiedAfterText = "",
            initialModifiedBeforeText = "",
            storedModifiedAfterEpochMs = null,
            storedModifiedBeforeEpochMs = null,
        ),
    )

    private fun templateManagedOnly(values: FormValues): FormValues {
        val hasMedia = values.mediaStoreSource != null ||
            MediaStoreSource.fromTreeUri(values.localTreeUri) != null
        return values.withoutDateProvenance().copy(
            name = "",
            remotePath = "",
            encryptionEnabled = false,
            scheduleHours = 0,
            useSyncCollection = false,
            // A picked SAF folder alone is not a template-managed edit (templates
            // preserve it); a MediaStore source/sentinel is template-managed.
            localTreeUri = if (hasMedia) values.localTreeUri else "",
            localLabel = if (hasMedia) values.localLabel else "",
        )
    }

    /** True when any template-managed field differs from a fresh add form. */
    fun hasTemplateManagedChanges(values: FormValues): Boolean =
        templateManagedOnly(values) != FormValues()

    /**
     * Applying a template needs confirmation when editing an existing rule or
     * when the add form already has template-managed edits to replace.
     */
    fun shouldConfirmApply(existingRule: Boolean, values: FormValues): Boolean =
        existingRule || hasTemplateManagedChanges(values)

    /**
     * True when [values] still exactly match the result of applying [template]
     * for template-managed fields. Date provenance fields (initial/stored
     * bounds kept by the edit form for lossless round-trips) are ignored: a
     * template clears date bounds, and the form's provenance metadata alone
     * must not make the template chip lose its selection.
     */
    fun matchesTemplate(template: RuleTemplate, values: FormValues): Boolean {
        val normalized = values.withoutDateProvenance()
        return apply(template, normalized) == normalized
    }

    /**
     * The chip/description for [lastAppliedId] stays selected only while the
     * template-managed fields still match that template; manual edits clear it.
     */
    fun activeTemplate(lastAppliedId: String?, values: FormValues): RuleTemplate? {
        val template = lastAppliedId?.let(::templateById) ?: return null
        return template.takeIf { matchesTemplate(it, values) }
    }
}
