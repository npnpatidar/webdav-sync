package com.webdavsync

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
    )

    @Test
    fun builtInTemplatesHaveUniqueIdsClearTitlesAndLegacyExtensionPresets() {
        val ids = RuleTemplatesUi.templates.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        val titles = RuleTemplatesUi.templates.map { it.title }
        assertTrue(titles.containsAll(listOf(
            "All files (two-way)", "Photos backup", "Documents two-way", "Offline mirror", "Large media backup",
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
        assertEquals("", applied.filterDraft.modifiedAfterText)
        assertEquals("", applied.filterDraft.modifiedBeforeText)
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
}
