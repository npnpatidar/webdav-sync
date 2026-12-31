package com.webdavsync

import com.webdavsync.data.MediaStoreSource
import com.webdavsync.data.SyncMode
import com.webdavsync.ui.FilterFormUi
import com.webdavsync.ui.FilterFormUi.SizeUnit
import com.webdavsync.ui.RuleTemplatesUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleTemplatesUiTest {

    private val customDraft = FilterFormUi.AdvancedFilterDraft(
        includePatternsText = "docs/**",
        excludePatternsText = "secret/**",
        includeRegex = ".*\\.txt",
        excludeRegex = ".*\\.bak",
        minSizeText = "1",
        minSizeUnit = SizeUnit.MB,
        maxSizeText = "2",
        maxSizeUnit = SizeUnit.GB,
        modifiedAfterText = "2026-01-01",
        modifiedBeforeText = "2026-12-31",
    )

    private val customValues = RuleTemplatesUi.FormValues(
        mode = SyncMode.DOWNLOAD_ONLY,
        includeExtensionsText = "txt",
        excludeExtensionsText = "log",
        recursive = false,
        includeHidden = true,
        filterDraft = customDraft,
        name = "Camera",
        remotePath = "photos/2026",
        encryptionEnabled = true,
        scheduleHours = 6,
    )

    @Test
    fun builtInTemplatesHaveUniqueIdsClearTitlesAndLegacyExtensionPresets() {
        val ids = RuleTemplatesUi.templates.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        val titles = RuleTemplatesUi.templates.map { it.title }
        assertTrue(titles.containsAll(listOf(
            "All files (two-way)", "Photos backup", "Documents two-way", "Offline mirror", "Large media backup",
            "Camera backup (photos & videos)",
        )))
        RuleTemplatesUi.templates.forEach { template ->
            assertTrue(template.title.isNotBlank())
            assertTrue(template.description.isNotBlank())
            assertNotNull(RuleTemplatesUi.templateById(template.id))
        }
        assertNull(RuleTemplatesUi.templateById("missing"))

        // Existing preset labels and CSV values are preserved for compatibility.
        assertEquals(
            listOf(
                "" to "All file types",
                RuleTemplatesUi.PHOTO_PRESET_CSV to "Photos & videos",
                RuleTemplatesUi.DOCUMENT_PRESET_CSV to "Documents",
            ),
            RuleTemplatesUi.fileTypePresets,
        )
        assertEquals("jpg,jpeg,png,gif,webp,heic,mp4,mov,mkv", RuleTemplatesUi.PHOTO_PRESET_CSV)
        assertEquals(
            "pdf,txt,md,doc,docx,xls,xlsx,ppt,pptx,odt,ods,odp,csv",
            RuleTemplatesUi.DOCUMENT_PRESET_CSV,
        )
    }

    @Test
    fun photosBackupAppliesUploadOnlyPhotosAndTempExclusions() {
        val template = RuleTemplatesUi.templateById("photos_backup")!!
        val applied = RuleTemplatesUi.apply(template, customValues)
        assertEquals(SyncMode.UPLOAD_ONLY, applied.mode)
        assertEquals(RuleTemplatesUi.PHOTO_PRESET_CSV, applied.includeExtensionsText)
        assertEquals("", applied.excludeExtensionsText)
        assertTrue(applied.recursive)
        assertFalse(applied.includeHidden)
        assertEquals("*.tmp\n*.part", applied.filterDraft.excludePatternsText)
        // Other custom advanced fields are cleared by a template apply.
        assertEquals("", applied.filterDraft.includePatternsText)
        assertEquals("", applied.filterDraft.includeRegex)
        assertEquals("", applied.filterDraft.excludeRegex)
        assertEquals("", applied.filterDraft.minSizeText)
        assertEquals("", applied.filterDraft.maxSizeText)
        assertEquals(SizeUnit.MB, applied.filterDraft.minSizeUnit)
        assertEquals(SizeUnit.MB, applied.filterDraft.maxSizeUnit)
        assertEquals("", applied.filterDraft.modifiedAfterText)
        assertEquals("", applied.filterDraft.modifiedBeforeText)
        // Non-template fields are never touched by a template apply.
        assertEquals(customValues.name, applied.name)
        assertEquals(customValues.remotePath, applied.remotePath)
        assertEquals(customValues.encryptionEnabled, applied.encryptionEnabled)
        assertEquals(customValues.scheduleHours, applied.scheduleHours)
    }

    @Test
    fun documentsTwoWayAppliesDocumentExtensionsAndClearsCustomFilters() {
        val applied = RuleTemplatesUi.apply(RuleTemplatesUi.templateById("documents_two_way")!!, customValues)
        assertEquals(SyncMode.TWO_WAY, applied.mode)
        assertEquals(RuleTemplatesUi.DOCUMENT_PRESET_CSV, applied.includeExtensionsText)
        assertEquals("", applied.excludeExtensionsText)
        assertTrue(applied.recursive)
        assertFalse(applied.includeHidden)
        assertEquals("", applied.filterDraft.excludePatternsText)
        assertEquals(0, applied.filterDraft.configuredCount())
    }

    @Test
    fun offlineMirrorAppliesDownloadOnlyAllFilesRecursive() {
        val applied = RuleTemplatesUi.apply(RuleTemplatesUi.templateById("offline_mirror")!!, customValues)
        assertEquals(SyncMode.DOWNLOAD_ONLY, applied.mode)
        assertEquals("", applied.includeExtensionsText)
        assertEquals("", applied.excludeExtensionsText)
        assertTrue(applied.recursive)
        assertFalse(applied.includeHidden)
        assertEquals(0, applied.filterDraft.configuredCount())
    }

    @Test
    fun allFilesAndLargeMediaTemplatesApplyExpectedFields() {
        val all = RuleTemplatesUi.apply(RuleTemplatesUi.templateById("all_files")!!, customValues)
        assertEquals(SyncMode.TWO_WAY, all.mode)
        assertEquals("", all.includeExtensionsText)
        assertEquals("", all.excludeExtensionsText)
        assertTrue(all.recursive)
        assertFalse(all.includeHidden)
        assertTrue(all.filterDraft.configuredCount() == 0)

        val large = RuleTemplatesUi.apply(RuleTemplatesUi.templateById("large_media_backup")!!, customValues)
        assertEquals(SyncMode.UPLOAD_ONLY, large.mode)
        assertTrue(large.includeExtensionsText.split(",").containsAll(listOf("jpg", "mp4", "heic", "dng", "raw")))
        assertEquals("*.tmp\n*.part", large.filterDraft.excludePatternsText)
        assertTrue(large.recursive)
        assertFalse(large.includeHidden)
        // Applying a template yields a valid filter (no stale invalid fields).
        val filter = large.filterDraft.buildFilter(emptyList(), emptyList())
        assertTrue(filter.errors.toString(), filter.errors.isEmpty())
        assertTrue(filter.filter.excludePatterns.containsAll(listOf("*.tmp", "*.part")))
    }

    @Test
    fun templateApplyNeedsConfirmationOnEditedAddDraftAndEditMode() {
        val fresh = RuleTemplatesUi.FormValues()
        assertFalse(RuleTemplatesUi.shouldConfirmApply(existingRule = false, values = fresh))
        assertFalse(RuleTemplatesUi.hasTemplateManagedChanges(fresh))

        val editedMode = fresh.copy(mode = SyncMode.UPLOAD_ONLY)
        assertTrue(RuleTemplatesUi.hasTemplateManagedChanges(editedMode))
        assertTrue(RuleTemplatesUi.shouldConfirmApply(existingRule = false, values = editedMode))

        val editedInclude = fresh.copy(includeExtensionsText = "jpg")
        assertTrue(RuleTemplatesUi.shouldConfirmApply(existingRule = false, values = editedInclude))

        val editedAdvanced = fresh.copy(
            filterDraft = FilterFormUi.AdvancedFilterDraft(minSizeText = "1"),
        )
        assertTrue(RuleTemplatesUi.shouldConfirmApply(existingRule = false, values = editedAdvanced))

        // Non-template fields alone do not count as template-managed edits.
        val onlyContextEdited = fresh.copy(
            name = "Trip",
            remotePath = "trip",
            encryptionEnabled = true,
            scheduleHours = 12,
        )
        assertFalse(RuleTemplatesUi.hasTemplateManagedChanges(onlyContextEdited))
        assertFalse(RuleTemplatesUi.shouldConfirmApply(existingRule = false, values = onlyContextEdited))

        // Edit mode always confirms, even when values are still pristine.
        assertTrue(RuleTemplatesUi.shouldConfirmApply(existingRule = true, values = fresh))
    }

    @Test
    fun activeTemplateClearsWhenManagedFieldsAreManuallyEdited() {
        val template = RuleTemplatesUi.templateById("photos_backup")!!
        val applied = RuleTemplatesUi.apply(template, RuleTemplatesUi.FormValues())
        assertEquals(template.id, RuleTemplatesUi.activeTemplate(template.id, applied)?.id)
        assertTrue(RuleTemplatesUi.matchesTemplate(template, applied))

        val editedMode = applied.copy(mode = SyncMode.TWO_WAY)
        assertNull(RuleTemplatesUi.activeTemplate(template.id, editedMode))
        assertFalse(RuleTemplatesUi.matchesTemplate(template, editedMode))

        val editedExtensions = applied.copy(includeExtensionsText = "png")
        assertNull(RuleTemplatesUi.activeTemplate(template.id, editedExtensions))

        val editedHidden = applied.copy(includeHidden = true)
        assertNull(RuleTemplatesUi.activeTemplate(template.id, editedHidden))

        val editedAdvanced = applied.copy(
            filterDraft = applied.filterDraft.copy(minSizeText = "1"),
        )
        assertNull(RuleTemplatesUi.activeTemplate(template.id, editedAdvanced))

        // Templates with no exclusions also keep their selection until changed.
        val allFiles = RuleTemplatesUi.templateById("all_files")!!
        val allApplied = RuleTemplatesUi.apply(allFiles, RuleTemplatesUi.FormValues())
        assertEquals(allFiles.id, RuleTemplatesUi.activeTemplate(allFiles.id, allApplied)?.id)
        assertNull(
            RuleTemplatesUi.activeTemplate(
                allFiles.id,
                allApplied.copy(includeExtensionsText = "jpg"),
            ),
        )
        assertNull(RuleTemplatesUi.activeTemplate(null, applied))
        assertNull(RuleTemplatesUi.activeTemplate("missing", applied))
    }

    @Test
    fun applyingTemplateToRuleWithStoredDateBoundsKeepsTemplateActive() {
        val template = RuleTemplatesUi.templateById("photos_backup")!!
        val storedDates = FilterFormUi.AdvancedFilterDraft(
            modifiedAfterText = "2026-01-01",
            modifiedBeforeText = "2026-12-31",
            initialModifiedAfterText = "2026-01-01",
            initialModifiedBeforeText = "2026-12-31",
            storedModifiedAfterEpochMs = 1_767_225_000_000L,
            storedModifiedBeforeEpochMs = 1_798_691_399_999L,
        )
        val existingValues = RuleTemplatesUi.FormValues(
            mode = SyncMode.DOWNLOAD_ONLY,
            includeExtensionsText = "pdf",
            filterDraft = storedDates,
            name = "Camera",
            remotePath = "photos/2026",
            encryptionEnabled = true,
            scheduleHours = 6,
        )
        val applied = RuleTemplatesUi.apply(template, existingValues)
        // App.applyTemplateFields copies the applied field values but the edit
        // form keeps the baseline rule's date provenance fields.
        val uiValues = applied.copy(
            filterDraft = applied.filterDraft.copy(
                initialModifiedAfterText = storedDates.initialModifiedAfterText,
                initialModifiedBeforeText = storedDates.initialModifiedBeforeText,
                storedModifiedAfterEpochMs = storedDates.storedModifiedAfterEpochMs,
                storedModifiedBeforeEpochMs = storedDates.storedModifiedBeforeEpochMs,
            ),
        )
        assertTrue(RuleTemplatesUi.matchesTemplate(template, uiValues))
        assertEquals(template.id, RuleTemplatesUi.activeTemplate(template.id, uiValues)?.id)

        // Editing a template-managed field (including dates) clears selection.
        assertNull(
            RuleTemplatesUi.activeTemplate(
                template.id,
                uiValues.copy(
                    filterDraft = uiValues.filterDraft.copy(modifiedAfterText = "2026-02-01"),
                ),
            ),
        )
        assertNull(
            RuleTemplatesUi.activeTemplate(
                template.id,
                uiValues.copy(includeExtensionsText = "png"),
            ),
        )
    }
    @Test
    fun cameraBackupTemplateSelectsMediaStoreAndIsUploadOnlyWithDedupe() {
        val template = RuleTemplatesUi.templateById("camera_backup")!!
        assertEquals(MediaStoreSource.IMAGES_AND_VIDEOS, template.mediaStoreSource)
        val applied = RuleTemplatesUi.apply(template, customValues)
        assertEquals(SyncMode.UPLOAD_ONLY, applied.mode)
        assertEquals(RuleTemplatesUi.PHOTO_PRESET_CSV, applied.includeExtensionsText)
        assertEquals("", applied.excludeExtensionsText)
        assertTrue(applied.recursive)
        assertFalse(applied.includeHidden)
        assertEquals("*.tmp\n*.part", applied.filterDraft.excludePatternsText)
        assertEquals(MediaStoreSource.IMAGES_AND_VIDEOS, applied.mediaStoreSource)
        assertEquals(MediaStoreSource.IMAGES_AND_VIDEOS.treeUri, applied.localTreeUri)
        assertEquals(MediaStoreSource.IMAGES_AND_VIDEOS.displayLabel, applied.localLabel)
        assertTrue(applied.mediaStoreDedupeByHash)
        // Camera template explicitly clears destructive settings so its claim
        // matches even when applied over an edited rule.
        assertEquals("0", applied.deleteDaysText)
        assertFalse(applied.propagateEdits)
        assertFalse(applied.verifyContents)
        assertFalse(applied.propagateDeletions)
        assertFalse(applied.keepBothConflictCopies)
        // Non-template fields are untouched.
        assertEquals(customValues.name, applied.name)
        assertEquals(customValues.remotePath, applied.remotePath)
        assertEquals(customValues.encryptionEnabled, applied.encryptionEnabled)
        assertEquals(customValues.scheduleHours, applied.scheduleHours)
        val filter = applied.filterDraft.buildFilter(emptyList(), emptyList())
        assertTrue(filter.errors.toString(), filter.errors.isEmpty())

        // Legacy/SAF templates never select a MediaStore source and clear a
        // previously selected MediaStore source (forcing a SAF folder pick).
        val media = applied.copy(mediaStoreDedupeByHash = false)
        for (safTemplateId in listOf("all_files", "photos_backup", "documents_two_way", "offline_mirror", "large_media_backup")) {
            val safApplied = RuleTemplatesUi.apply(RuleTemplatesUi.templateById(safTemplateId)!!, media)
            assertNull(safTemplateId, safApplied.mediaStoreSource)
            assertEquals(safTemplateId, "", safApplied.localTreeUri)
            assertEquals(safTemplateId, "", safApplied.localLabel)
            assertFalse(safTemplateId, safApplied.mediaStoreDedupeByHash)
        }
    }

    @Test
    fun applyingSafTemplatePreservesExistingSafFolderButClearsMediaSource() {
        val safValues = RuleTemplatesUi.FormValues(
            localTreeUri = "content://com.android.externalstorage.documents/tree/primary%3APictures",
            localLabel = "Pictures",
        )
        assertFalse(RuleTemplatesUi.hasTemplateManagedChanges(safValues))
        val preserved = RuleTemplatesUi.apply(
            RuleTemplatesUi.templateById("photos_backup")!!,
            safValues,
        )
        assertNull(preserved.mediaStoreSource)
        assertEquals(safValues.localTreeUri, preserved.localTreeUri)
        assertEquals("Pictures", preserved.localLabel)

        val camera = RuleTemplatesUi.templateById("camera_backup")!!
        val fromSaf = RuleTemplatesUi.apply(camera, safValues)
        assertEquals(MediaStoreSource.IMAGES_AND_VIDEOS, fromSaf.mediaStoreSource)
        assertEquals(MediaStoreSource.IMAGES_AND_VIDEOS.treeUri, fromSaf.localTreeUri)
        assertEquals(camera.id, RuleTemplatesUi.activeTemplate(camera.id, fromSaf)?.id)

        // Editing a template-managed media field clears the active template.
        assertNull(
            RuleTemplatesUi.activeTemplate(
                camera.id,
                fromSaf.copy(mediaStoreDedupeByHash = false),
            ),
        )
        assertNull(
            RuleTemplatesUi.activeTemplate(
                camera.id,
                fromSaf.copy(mediaStoreSource = MediaStoreSource.IMAGES),
            ),
        )
        assertNull(
            RuleTemplatesUi.activeTemplate(
                camera.id,
                fromSaf.copy(mode = SyncMode.TWO_WAY),
            ),
        )
    }

    @Test
    fun mediaSourceSelectionCountsAsTemplateManagedDraftChange() {
        val fresh = RuleTemplatesUi.FormValues()
        val selected = fresh.copy(
            mediaStoreSource = MediaStoreSource.IMAGES,
            localTreeUri = MediaStoreSource.IMAGES.treeUri,
            localLabel = MediaStoreSource.IMAGES.displayLabel,
        )
        assertTrue(RuleTemplatesUi.hasTemplateManagedChanges(selected))
        assertTrue(RuleTemplatesUi.shouldConfirmApply(existingRule = false, values = selected))
        // A manually picked SAF folder alone is not a template-managed edit.
        assertFalse(
            RuleTemplatesUi.hasTemplateManagedChanges(
                fresh.copy(localTreeUri = "content://tree/primary%3ADCIM", localLabel = "DCIM"),
            ),
        )
    }

    @Test
    fun cameraTemplateClearsDestructiveSettingsFromEditedRule() {
        val destructive = RuleTemplatesUi.FormValues(
            mode = SyncMode.TWO_WAY,
            deleteDaysText = "7",
            propagateEdits = true,
            verifyContents = true,
            propagateDeletions = true,
            keepBothConflictCopies = true,
            mediaStoreDedupeByHash = false,
        )
        val camera = RuleTemplatesUi.templateById("camera_backup")!!
        val applied = RuleTemplatesUi.apply(camera, destructive)
        assertEquals(SyncMode.UPLOAD_ONLY, applied.mode)
        assertEquals("0", applied.deleteDaysText)
        assertFalse(applied.propagateEdits)
        assertFalse(applied.verifyContents)
        assertFalse(applied.propagateDeletions)
        assertFalse(applied.keepBothConflictCopies)
        assertTrue(applied.mediaStoreDedupeByHash)
        assertEquals(camera.id, RuleTemplatesUi.activeTemplate(camera.id, applied)?.id)
        // Re-enabling a destructive MediaStore setting manually clears the
        // active template chip (the UI shows a warning).
        assertNull(
            RuleTemplatesUi.activeTemplate(
                camera.id,
                applied.copy(propagateDeletions = true),
            ),
        )
        assertNull(
            RuleTemplatesUi.activeTemplate(
                camera.id,
                applied.copy(deleteDaysText = "1"),
            ),
        )
        // SAf/other templates preserve existing destructive settings.
        val other = RuleTemplatesUi.apply(
            RuleTemplatesUi.templateById("photos_backup")!!,
            destructive.copy(mediaStoreSource = null, localTreeUri = "", localLabel = ""),
        )
        assertEquals("7", other.deleteDaysText)
        assertTrue(other.propagateDeletions)
    }
}
