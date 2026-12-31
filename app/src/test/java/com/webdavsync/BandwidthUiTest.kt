package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import com.webdavsync.sync.Bandwidth
import com.webdavsync.ui.BandwidthUi
import com.webdavsync.ui.FormPreservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BandwidthUiTest {

    private fun rule(
        upload: Int? = null,
        download: Int? = null,
        meteredUpload: Int? = null,
        meteredDownload: Int? = null,
    ) = FolderRule(
        id = "r1",
        profileId = "p1",
        name = "Rule",
        localTreeUri = "content://tree/x",
        localLabel = "X",
        remotePath = "sync",
        uploadLimitKiBps = upload,
        downloadLimitKiBps = download,
        meteredUploadLimitKiBps = meteredUpload,
        meteredDownloadLimitKiBps = meteredDownload,
    )

    @Test
    fun settingsValidationAcceptsZeroMaxAndRejectsBlankNonNumericAndOutOfRange() {
        val defaults = BandwidthUi.validateSettings("0", "0", "0", "0")
        assertTrue(defaults.valid)
        assertEquals(0, defaults.uploadKiBps)
        assertEquals(0, defaults.downloadKiBps)
        assertEquals(0, defaults.meteredUploadKiBps)
        assertEquals(0, defaults.meteredDownloadKiBps)
        assertNull(defaults.firstError)

        val max = BandwidthUi.validateSettings(
            BandwidthUi.MAX_KIBPS.toString(),
            BandwidthUi.MAX_KIBPS.toString(),
            "512",
            "64",
        )
        assertTrue(max.valid)
        assertEquals(BandwidthUi.MAX_KIBPS, max.uploadKiBps)
        assertEquals(512, max.meteredUploadKiBps)

        val blank = BandwidthUi.validateSettings("", "0", "0", "0")
        assertFalse(blank.valid)
        assertNotNull(blank.uploadError)
        val negative = BandwidthUi.validateSettings("-1", "0", "0", "0")
        assertFalse(negative.valid)
        assertNotNull(negative.uploadError)
        val letters = BandwidthUi.validateSettings("0", "abc", "0", "0")
        assertFalse(letters.valid)
        assertNotNull(letters.downloadError)
        val tooHigh = BandwidthUi.validateSettings(
            "0",
            "0",
            (BandwidthUi.MAX_KIBPS + 1).toString(),
            "0",
        )
        assertFalse(tooHigh.valid)
        assertNotNull(tooHigh.meteredUploadError)
        val huge = BandwidthUi.validateSettings("0", "0", "0", "999999999999999999999")
        assertFalse(huge.valid)
        assertNotNull(huge.meteredDownloadError)
        val copied = BandwidthUi.validateSettings(" 12 ", " 0 ", " 7 ", " 8 ")
        assertTrue(copied.valid)
        assertEquals(12, copied.uploadKiBps)
        assertEquals(0, copied.downloadKiBps)
        assertEquals(7, copied.meteredUploadKiBps)
        assertEquals(8, copied.meteredDownloadKiBps)
    }

    @Test
    fun ruleOverridesAllowBlankInheritAndExplicitZeroUnlimited() {
        val blank = BandwidthUi.validateRuleOverrides("", "", "", "")
        assertTrue(blank.valid)
        assertNull(blank.uploadKiBps)
        assertNull(blank.downloadKiBps)
        assertNull(blank.meteredUploadKiBps)
        assertNull(blank.meteredDownloadKiBps)
        assertNull(blank.firstError)

        val explicitZero = BandwidthUi.validateRuleOverrides("0", "", "0", "")
        assertTrue(explicitZero.valid)
        assertEquals(0, explicitZero.uploadKiBps)
        assertNull(explicitZero.downloadKiBps)
        assertEquals(0, explicitZero.meteredUploadKiBps)
        assertNull(explicitZero.meteredDownloadKiBps)

        val valid = BandwidthUi.validateRuleOverrides(
            "512",
            BandwidthUi.MAX_KIBPS.toString(),
            "",
            "0",
        )
        assertTrue(valid.valid)
        assertEquals(512, valid.uploadKiBps)
        assertEquals(BandwidthUi.MAX_KIBPS, valid.downloadKiBps)
        assertNull(valid.meteredUploadKiBps)
        assertEquals(0, valid.meteredDownloadKiBps)

        val bad = BandwidthUi.validateRuleOverrides("-1", "", "", "")
        assertFalse(bad.valid)
        assertNotNull(bad.uploadError)
        val text = BandwidthUi.validateRuleOverrides("", "abc", "", "")
        assertFalse(text.valid)
        assertNotNull(text.downloadError)
        val high = BandwidthUi.validateRuleOverrides(
            "",
            "",
            (BandwidthUi.MAX_KIBPS + 1).toString(),
            "",
        )
        assertFalse(high.valid)
        assertNotNull(high.meteredUploadError)
        val huge = BandwidthUi.validateRuleOverrides("", "", "", "999999999999999999999")
        assertFalse(huge.valid)
        assertNotNull(huge.meteredDownloadError)
    }

    @Test
    fun fieldsAndPlaceholdersRoundTripSettingsAndRuleOverrides() {
        val settings = AppSettings(
            uploadLimitKiBps = 512,
            downloadLimitKiBps = 256,
            meteredUploadLimitKiBps = 128,
            meteredDownloadLimitKiBps = 64,
        )
        val fields = BandwidthUi.settingsFields(settings)
        assertEquals(
            BandwidthUi.SettingsFields("512", "256", "128", "64"),
            fields,
        )
        assertEquals(
            listOf("512", "256", "128", "64"),
            BandwidthUi.placeholders(settings, rule()),
        )

        val nullRuleFields = BandwidthUi.ruleOverrideFields(rule())
        assertEquals(BandwidthUi.RuleOverrideFields("", "", "", ""), nullRuleFields)
        val overrideRule = rule(upload = 10, download = 0, meteredUpload = null, meteredDownload = 32)
        assertEquals(
            BandwidthUi.RuleOverrideFields("10", "0", "", "32"),
            BandwidthUi.ruleOverrideFields(overrideRule),
        )
        // Placeholder fallback reflects explicit 0 overrides (0 = unlimited).
        assertEquals(
            listOf("10", "0", "128", "32"),
            BandwidthUi.placeholders(settings, overrideRule),
        )
        assertEquals(
            BandwidthUi.RuleOverrideFields("", "", "", ""),
            BandwidthUi.ruleOverrideFields(null),
        )
    }

    @Test
    fun summariesReflectRuleOverridesAndAppDefaults() {
        val settings = AppSettings(
            uploadLimitKiBps = 512,
            downloadLimitKiBps = 256,
            meteredUploadLimitKiBps = 128,
            meteredDownloadLimitKiBps = 64,
        )
        assertEquals(
            "Upload 512 KiB/s (mobile 128 KiB/s) · Download 256 KiB/s (mobile 64 KiB/s)",
            BandwidthUi.settingsSummary(settings),
        )
        val noOverride = rule()
        assertEquals(
            "Upload 512 KiB/s (mobile 128 KiB/s) · Download 256 KiB/s (mobile 64 KiB/s) · app-wide",
            BandwidthUi.inspectorSummary(noOverride, settings),
        )
        val overrideRule = rule(upload = 1000, meteredDownload = 0)
        assertEquals(
            "Upload 1000 KiB/s (mobile 128 KiB/s) · Download 256 KiB/s (mobile Unlimited) · rule overrides applied",
            BandwidthUi.inspectorSummary(overrideRule, settings),
        )

        val validation = BandwidthUi.validateRuleOverrides("0", "", "", "32")
        assertTrue(validation.valid)
        assertEquals(
            "Upload Unlimited (mobile 128 KiB/s) · Download 256 KiB/s (mobile 32 KiB/s)",
            BandwidthUi.previewRuleSummary(settings, validation),
        )
        val inherited = BandwidthUi.validateRuleOverrides("", "", "", "")
        assertEquals(
            BandwidthUi.settingsSummary(settings),
            BandwidthUi.previewRuleSummary(settings, inherited),
        )

        assertNull(BandwidthUi.chipSummary(noOverride, AppSettings()))
        assertNotNull(BandwidthUi.chipSummary(noOverride, settings))
        assertTrue(BandwidthUi.chipSummary(noOverride, settings)!!.contains("Upload 512 KiB/s"))
        assertNotNull(BandwidthUi.chipSummary(overrideRule, settings))

        assertTrue(BandwidthUi.HELP_TEXT.contains("file body"))
        assertTrue(BandwidthUi.HELP_TEXT.contains("0 means unlimited"))
        assertTrue(BandwidthUi.HELP_TEXT.contains("once per run"))
        assertTrue(BandwidthUi.HELP_TEXT.contains("pause/cancel"))
        assertTrue(BandwidthUi.SCHEDULE_NOTE.contains("existing"))
        assertTrue(BandwidthUi.SCHEDULE_NOTE.contains("Corrupt"))
        assertTrue(BandwidthUi.OVERRIDE_HELP.contains("blank"))
        assertTrue(BandwidthUi.UNIT_HINT.contains("KiB/s"))
        assertEquals(Bandwidth.MAX_LIMIT_KIBPS, BandwidthUi.MAX_KIBPS)
    }

    @Test
    fun formPreservationCarriesBandwidthSettingsAndRuleOverrides() {
        val existingSettings = AppSettings(
            uploadLimitKiBps = 512,
            downloadLimitKiBps = 256,
            meteredUploadLimitKiBps = 128,
            meteredDownloadLimitKiBps = 64,
        )
        // Legacy callers omitting new fields keep stored bandwidth values.
        val preserved = FormPreservation.preserveSettings(
            existing = existingSettings,
            scheduleHours = 6,
            networkMode = existingSettings.networkMode,
            chargingOnly = false,
            minBatteryPercent = 0,
            themeMode = existingSettings.themeMode,
        )
        assertEquals(512, preserved.uploadLimitKiBps)
        assertEquals(256, preserved.downloadLimitKiBps)
        assertEquals(128, preserved.meteredUploadLimitKiBps)
        assertEquals(64, preserved.meteredDownloadLimitKiBps)

        val edited = FormPreservation.preserveSettings(
            existing = existingSettings,
            scheduleHours = 4,
            networkMode = existingSettings.networkMode,
            chargingOnly = false,
            minBatteryPercent = 0,
            themeMode = existingSettings.themeMode,
            uploadLimitKiBps = 100,
            downloadLimitKiBps = 0,
            meteredUploadLimitKiBps = 50,
            meteredDownloadLimitKiBps = 25,
        )
        assertEquals(100, edited.uploadLimitKiBps)
        assertEquals(0, edited.downloadLimitKiBps)
        assertEquals(50, edited.meteredUploadLimitKiBps)
        assertEquals(25, edited.meteredDownloadLimitKiBps)

        val canonical = FormPreservation.settingsFormState(edited)
        assertEquals("100", canonical.uploadLimitText)
        assertEquals("0", canonical.downloadLimitText)
        assertEquals("50", canonical.meteredUploadLimitText)
        assertEquals("25", canonical.meteredDownloadLimitText)
        assertFalse(FormPreservation.isSettingsFormDirty(canonical, edited))
        assertTrue(FormPreservation.isSettingsFormDirty(canonical.copy(uploadLimitText = "101"), edited))
        assertTrue(FormPreservation.isSettingsFormDirty(canonical.copy(downloadLimitText = "1"), edited))
        assertTrue(
            FormPreservation.isSettingsFormDirty(
                canonical.copy(meteredUploadLimitText = "51"),
                edited,
            ),
        )
        assertTrue(
            FormPreservation.isSettingsFormDirty(
                canonical.copy(meteredDownloadLimitText = "26"),
                edited,
            ),
        )

        val existingRule = rule(upload = 10, download = 0, meteredUpload = 20, meteredDownload = null)
        val candidate = rule(upload = 99)
        val legacySaved = FormPreservation.preserveRuleSchedulingFields(candidate, existingRule)
        assertEquals(10, legacySaved.uploadLimitKiBps)
        assertEquals(0, legacySaved.downloadLimitKiBps)
        assertEquals(20, legacySaved.meteredUploadLimitKiBps)
        assertNull(legacySaved.meteredDownloadLimitKiBps)
        // Explicit form edits keep candidate override values when update=true.
        val editedRule = candidate.copy(
            uploadLimitKiBps = null,
            downloadLimitKiBps = 30,
            meteredUploadLimitKiBps = 0,
            meteredDownloadLimitKiBps = 40,
        )
        assertEquals(editedRule, FormPreservation.preserveRuleSchedulingFields(editedRule, existingRule, true))
    }
}
