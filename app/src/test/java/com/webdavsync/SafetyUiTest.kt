package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.data.SyncMode
import com.webdavsync.sync.RunSummary
import com.webdavsync.sync.SafetyReason
import com.webdavsync.ui.FormPreservation
import com.webdavsync.ui.SyncHealth
import com.webdavsync.ui.SyncPresentation
import com.webdavsync.ui.SafetyUi
import com.webdavsync.worker.NotificationContentBuilder
import com.webdavsync.worker.WorkerDecision
import com.webdavsync.worker.WorkerNotificationPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyUiTest {

    private fun rule(
        id: String = "r1",
        allow: Boolean = false,
        maxPercent: Int? = null,
        maxCount: Int? = null,
    ) = FolderRule(
        id = id,
        profileId = "p1",
        name = "Photos",
        localTreeUri = "content://com.android.externalstorage.documents/tree/primary%3APhotos",
        localLabel = "Photos",
        remotePath = "photos",
        mode = SyncMode.TWO_WAY,
        allowMassDeletes = allow,
        massDeleteMaxPercent = maxPercent,
        massDeleteMaxCount = maxCount,
    )

    // ---- settings / override validation ------------------------------------

    @Test
    fun settingsValidationAcceptsDefaultsAndRejectsOutOfRangeOrNonNumeric() {
        val ok = SafetyUi.validateSettings("25", "50", "5")
        assertTrue(ok.valid)
        assertEquals(25, ok.maxPercent)
        assertEquals(50, ok.maxCount)
        assertEquals(5, ok.minCountForPercent)
        assertNull(ok.firstError)

        val bounds = SafetyUi.validateSettings("100", "10000", "10000")
        assertTrue(bounds.valid)

        val blank = SafetyUi.validateSettings("", "50", "5")
        assertFalse(blank.valid)
        assertNotNull(blank.percentError)
        val zero = SafetyUi.validateSettings("0", "50", "5")
        assertFalse(zero.valid)
        assertNotNull(zero.percentError)
        val tooHigh = SafetyUi.validateSettings("101", "50", "5")
        assertFalse(tooHigh.valid)
        val badCount = SafetyUi.validateSettings("25", "0", "5")
        assertFalse(badCount.valid)
        assertNotNull(badCount.countError)
        val badMin = SafetyUi.validateSettings("25", "50", "10001")
        assertFalse(badMin.valid)
        assertNotNull(badMin.minCountError)
        val letters = SafetyUi.validateSettings("abc", "50", "5")
        assertFalse(letters.valid)
        assertNotNull(letters.percentError)
    }

    @Test
    fun ruleOverridesAllowBlankButRejectInvalidNumbers() {
        val blank = SafetyUi.validateRuleOverrides("", "")
        assertTrue(blank.valid)
        assertNull(blank.maxPercent)
        assertNull(blank.maxCount)
        val valid = SafetyUi.validateRuleOverrides("10", "5")
        assertTrue(valid.valid)
        assertEquals(10, valid.maxPercent)
        assertEquals(5, valid.maxCount)
        val badPercent = SafetyUi.validateRuleOverrides("0", "")
        assertFalse(badPercent.valid)
        assertNotNull(badPercent.percentError)
        val badCount = SafetyUi.validateRuleOverrides("", "10001")
        assertFalse(badCount.valid)
        assertNotNull(badCount.countError)
        val text = SafetyUi.validateRuleOverrides("x", "")
        assertFalse(text.valid)
    }

    // ---- presentation / log helpers ----------------------------------------

    @Test
    fun blockedLogDetectionAndReasons() {
        val blocked = SyncLogEntry(
            id = "1", timestampEpochMs = 100L,
            title = "Sync blocked by safety brake: Photos",
            message = "Sync blocked by safety brake: 6 deletions (60% of 10 items) — too many",
            success = false, outcome = LogOutcome.ERROR, ruleId = "r1",
        )
        val clean = SyncLogEntry("2", 200L, "Sync: Photos", "ok", true, LogOutcome.SUCCESS, "r1")
        assertTrue(SafetyUi.isSafetyBlockedLog(blocked))
        assertFalse(SafetyUi.isSafetyBlockedLog(clean))
        assertFalse(SafetyUi.isSafetyBlockedLog(null))
        assertEquals("Delete percentage limit", SafetyUi.reasonLabel(SafetyReason.MASS_DELETE_PERCENT.name))
        assertEquals("Root deletion blocked", SafetyUi.reasonLabel(SafetyReason.ROOT_PROTECTED.name))
        assertEquals("Unsafe path blocked", SafetyUi.reasonLabel(SafetyReason.UNSAFE_PATH.name))
        assertEquals("Empty-side guard", SafetyUi.reasonLabel(SafetyReason.EMPTY_SIDE.name))
        assertEquals("Delete count limit", SafetyUi.reasonLabel(SafetyReason.MASS_DELETE_COUNT.name))
        assertEquals("Approval no longer matches", SafetyUi.reasonLabel(SafetyReason.APPROVAL_MISMATCH.name))
        assertEquals("Approval already used", SafetyUi.reasonLabel(SafetyReason.APPROVAL_REPLAY.name))
        assertEquals("Safety brake", SafetyUi.reasonLabel("BOGUS"))
        assertTrue(SafetyUi.SCOPE_NOTE.contains("Trash-retention"))
        assertTrue(SafetyUi.SCOPE_NOTE.contains("conflict resolution"))
        assertTrue(SafetyUi.SCOPE_NOTE.contains("not counted"))
        assertTrue(
            SafetyUi.blockedSummaryMessage(6, 10, 60.0, SafetyReason.MASS_DELETE_PERCENT.name)
                .contains("6 of 10"),
        )
    }

    @Test
    fun healthWhyDidntRunAndInspectorShowSafetyBlockedNeedsReview() {
        val r = rule()
        val settings = AppSettings()
        val now = 10_000_000L
        val blocked = SyncLogEntry(
            id = "l1", timestampEpochMs = now - 1_000L,
            title = "Sync blocked by safety brake: Photos",
            message = "Sync blocked by safety brake: 6 deletions (60% of 10 items) — exceeds the 25% limit",
            success = false, outcome = LogOutcome.ERROR, ruleId = "r1",
        )
        assertEquals(
            SyncHealth.NEEDS_REVIEW,
            SyncPresentation.health(r, blocked, busy = false),
        )
        assertEquals(
            listOf("r1"),
            SyncPresentation.rulesNeedingReview(listOf(r), listOf(blocked), settings).map { it.id },
        )
        assertTrue(
            SyncPresentation.dashboardHeadline(1, listOf(r), listOf(blocked), false, settings)
                .startsWith("Needs review"),
        )
        val summary = SyncPresentation.ruleHealthSummary(
            r, listOf(blocked), emptyList(), busy = false, nowMs = now, settings = settings,
            zone = java.time.ZoneOffset.UTC,
            locale = java.util.Locale.US,
        )
        assertEquals(SyncHealth.NEEDS_REVIEW, summary.health)
        val why = SyncPresentation.whyDidntRun(r, summary, blocked)
        assertNotNull(why)
        assertEquals(
            "blocked by safety brake: Sync blocked by safety brake: 6 deletions (60% of 10 items) — exceeds the 25% limit",
            why!!.message,
        )
        assertFalse(why.scheduleOnly)
        assertEquals(
            "Last run was blocked by the safety brake: Sync blocked by safety brake: 6 deletions (60% of 10 items) — exceeds the 25% limit",
            SyncPresentation.inspectorScheduleCheck(r, summary, blocked),
        )
        assertEquals("Why didn't it run?", SyncPresentation.inspectorWhyNotRunLabel(blocked))
    }

    @Test
    fun policySummaryReflectsGlobalOverridesAndOptOut() {
        val settings = AppSettings(
            massDeleteMaxPercent = 10,
            massDeleteMaxCount = 20,
            massDeleteMinCountForPercent = 3,
        )
        val global = SafetyUi.effectivePolicySummary(null, settings)
        assertTrue(global.contains("20"))
        assertTrue(global.contains("10%"))
        assertTrue(global.contains("at least 3"))
        val override = SafetyUi.effectivePolicySummary(rule(maxPercent = 40, maxCount = 5), settings)
        assertTrue(override.contains("5"))
        assertTrue(override.contains("40%"))
        val optOut = SafetyUi.effectivePolicySummary(rule(allow = true), settings)
        assertTrue(optOut.contains("bypassed"))
        assertTrue(SafetyUi.OPT_OUT_WARNING.contains("Path/root safety"))
    }

    // ---- dialog model / confirmation intent --------------------------------

    @Test
    fun blockedDialogModelFormattingAndOneShotConfirmationIntent() {
        val fp = "a".repeat(64)
        val model = SafetyUi.blockedDialogModel(
            ruleId = "r1",
            ruleName = "Photos",
            reason = SafetyReason.MASS_DELETE_PERCENT.name,
            deleteCount = 6,
            totalCount = 10,
            percent = 60.0,
            fingerprint = fp,
            message = "Sync blocked by safety brake: 6 deletions (60% of 10 items) — exceeds limit",
        )
        assertEquals("Sync blocked by safety brake", model.title)
        assertEquals("Photos", model.ruleName)
        assertEquals("Delete percentage limit", model.reasonLabel)
        assertEquals("60%", model.percentLabel)
        assertEquals(13, model.fingerprintShort.length) // 12 chars + ellipsis
        assertEquals("Delete and sync once", model.confirmLabel)
        assertEquals("Cancel", model.cancelLabel)
        assertTrue(model.details.any { it.contains("6 of 10") })
        assertTrue(model.details.any { it.contains("Plan fingerprint") })

        val approval = SafetyUi.confirmationApproval(model, nowMs = 1_000L, ttlMs = 5_000L)
        assertNotNull(approval)
        assertEquals("r1", approval!!.ruleId)
        assertEquals(fp, approval.fingerprint)
        assertEquals(6_000L, approval.expiresAtEpochMs)
        assertTrue(approval.nonce.isNotBlank())
        val second = SafetyUi.confirmationApproval(model, nowMs = 1_000L, ttlMs = 5_000L)!!
        assertTrue("each confirmation gets a fresh nonce", approval.nonce != second.nonce)
        assertNull(
            "approval TTL above the hard bound is rejected",
            SafetyUi.confirmationApproval(model, nowMs = 1_000L, ttlMs = com.webdavsync.sync.SafetyApproval.MAX_TTL_MS + 1L),
        )

        val blankFp = model.copy(fingerprint = "")
        assertNull(SafetyUi.confirmationApproval(blankFp, 1_000L))
        val blankRule = model.copy(ruleId = "")
        assertNull(SafetyUi.confirmationApproval(blankRule, 1_000L))
        val unsafe = model.copy(reason = SafetyReason.UNSAFE_PATH.name)
        assertFalse(SafetyUi.canConfirm(unsafe))
        assertNull("path safety can never be approved away", SafetyUi.confirmationApproval(unsafe, 1_000L))
        val root = model.copy(reason = SafetyReason.ROOT_PROTECTED.name)
        assertFalse(SafetyUi.canConfirm(root))
        assertNull(SafetyUi.confirmationApproval(root, 1_000L))
        assertTrue(SafetyUi.canConfirm(model))
        assertNull(SafetyUi.confirmationApproval(model, 1_000L, ttlMs = 0L))

        val defaultMessage = SafetyUi.blockedDialogModel(
            "r1", "Photos", SafetyReason.EMPTY_SIDE.name, 2, 5, 40.0, fp, null,
        )
        assertTrue(defaultMessage.message.contains("Nothing was deleted"))
        assertTrue(defaultMessage.message.contains("2 destructive"))
        // Dialog model is pure and can be recomputed from the same blocked result.
        val recomputed = SafetyUi.blockedDialogModel(
            "r1", "Photos", SafetyReason.MASS_DELETE_PERCENT.name, 6, 10, 60.0, fp, "msg",
        )
        assertEquals(model.copy(message = "msg"), recomputed)
    }

    // ---- settings codec / FormPreservation ---------------------------------

    @Test
    fun safetySettingsRoundTripLegacyDefaultsAndCorruptNormalization() {
        val settings = AppSettings(
            massDeleteMaxPercent = 12,
            massDeleteMaxCount = 7,
            massDeleteMinCountForPercent = 3,
        )
        val decoded = com.webdavsync.data.StateCodec.decodeSettings(
            com.webdavsync.data.StateCodec.encodeSettings(settings),
        )
        assertTrue(decoded.ok)
        assertEquals(settings, decoded.value)

        // Legacy JSON without safety fields keeps safe defaults.
        val legacy = com.webdavsync.data.StateCodec.decodeSettings(
            """{"scheduleHours":4,"networkMode":"ANY_NETWORK","chargingOnly":false,"minBatteryPercent":20}""",
        )
        assertTrue(legacy.ok)
        assertEquals(25, legacy.value.massDeleteMaxPercent)
        assertEquals(50, legacy.value.massDeleteMaxCount)
        assertEquals(5, legacy.value.massDeleteMinCountForPercent)

        // Out-of-range/non-numeric/string values normalize to safe defaults
        // without losing the rest of the settings blob.
        val corrupt = com.webdavsync.data.StateCodec.decodeSettings(
            """{"scheduleHours":6,"massDeleteMaxPercent":0,"massDeleteMaxCount":999999,"massDeleteMinCountForPercent":"abc"}""",
        )
        assertTrue(corrupt.ok)
        assertEquals(6, corrupt.value.scheduleHours)
        assertEquals(25, corrupt.value.massDeleteMaxPercent)
        assertEquals(50, corrupt.value.massDeleteMaxCount)
        assertEquals(5, corrupt.value.massDeleteMinCountForPercent)

        val stringNumber = com.webdavsync.data.StateCodec.decodeSettings(
            """{"massDeleteMaxPercent":"10","massDeleteMaxCount":0,"massDeleteMinCountForPercent":-1}""",
        )
        assertTrue(stringNumber.ok)
        assertEquals(25, stringNumber.value.massDeleteMaxPercent)
        assertEquals(50, stringNumber.value.massDeleteMaxCount)
        assertEquals(5, stringNumber.value.massDeleteMinCountForPercent)

        val corruptBlob = com.webdavsync.data.StateCodec.decodeSettings("{not json")
        assertFalse(corruptBlob.ok)
        assertEquals(25, corruptBlob.value.massDeleteMaxPercent)
        assertEquals(50, corruptBlob.value.massDeleteMaxCount)
    }

    @Test
    fun ruleSafetyFieldsRoundTripAndPreserveOnLegacyRuleAndFormSaves() {
        val r = rule(allow = true, maxPercent = 10, maxCount = 4)
        val decoded = com.webdavsync.data.StateCodec.decodeRules(
            com.webdavsync.data.StateCodec.encodeRules(listOf(r)),
        )
        assertTrue(decoded.ok)
        assertEquals(r, decoded.value.single())

        val legacy = com.webdavsync.data.StateCodec.decodeRules(
            """[{"id":"r1","profileId":"p1","name":"Old","localTreeUri":"content://tree/x","localLabel":"X","remotePath":"sync"}]""",
        )
        assertTrue(legacy.ok)
        assertFalse(legacy.value.single().allowMassDeletes)
        assertNull(legacy.value.single().massDeleteMaxPercent)
        assertNull(legacy.value.single().massDeleteMaxCount)

        val existingSettings = AppSettings(
            scheduleHours = 4,
            massDeleteMaxPercent = 12,
            massDeleteMaxCount = 7,
            massDeleteMinCountForPercent = 3,
        )
        val preserved = FormPreservation.preserveSettings(
            existing = existingSettings,
            scheduleHours = 6,
            networkMode = existingSettings.networkMode,
            chargingOnly = false,
            minBatteryPercent = 0,
            themeMode = existingSettings.themeMode,
        )
        assertEquals(12, preserved.massDeleteMaxPercent)
        assertEquals(7, preserved.massDeleteMaxCount)
        assertEquals(3, preserved.massDeleteMinCountForPercent)
        val edited = FormPreservation.preserveSettings(
            existing = existingSettings,
            scheduleHours = 4,
            networkMode = existingSettings.networkMode,
            chargingOnly = false,
            minBatteryPercent = 0,
            themeMode = existingSettings.themeMode,
            massDeleteMaxPercent = 30,
            massDeleteMaxCount = 80,
            massDeleteMinCountForPercent = 4,
        )
        assertEquals(30, edited.massDeleteMaxPercent)
        assertEquals(80, edited.massDeleteMaxCount)
        assertEquals(4, edited.massDeleteMinCountForPercent)
        val canonical = FormPreservation.settingsFormState(edited)
        assertEquals("30", canonical.massDeleteMaxPercentText)
        assertEquals("80", canonical.massDeleteMaxCountText)
        assertEquals("4", canonical.massDeleteMinCountText)
        assertFalse(FormPreservation.isSettingsFormDirty(canonical, edited))
        assertTrue(
            FormPreservation.isSettingsFormDirty(canonical.copy(massDeleteMaxPercentText = "31"), edited),
        )
        assertTrue(
            FormPreservation.isSettingsFormDirty(canonical.copy(massDeleteMaxCountText = "81"), edited),
        )
        assertTrue(
            FormPreservation.isSettingsFormDirty(canonical.copy(massDeleteMinCountText = "5"), edited),
        )

        val existingRule = rule(allow = true, maxPercent = 10, maxCount = 4)
        val candidate = rule(id = "r1")
        val preservedRule = FormPreservation.preserveRuleSchedulingFields(candidate, existingRule)
        assertTrue(preservedRule.allowMassDeletes)
        assertEquals(10, preservedRule.massDeleteMaxPercent)
        assertEquals(4, preservedRule.massDeleteMaxCount)
        // Explicit form edits keep candidate safety values when update=true.
        val editedRule = candidate.copy(allowMassDeletes = false, massDeleteMaxPercent = 20, massDeleteMaxCount = 9)
        assertEquals(editedRule, FormPreservation.preserveRuleSchedulingFields(editedRule, existingRule, true))
    }

    // ---- worker decision / notification ------------------------------------

    @Test
    fun workerReturnsSuccessAndActionableNotificationForSafetyBlockedRun() {
        val summary = RunSummary(
            safetyBlocked = true,
            safetyReason = SafetyReason.MASS_DELETE_PERCENT.name,
            safetyDeleteCount = 6,
            safetyTotalCount = 10,
            safetyPercent = 60.0,
            safetyFingerprint = "fp",
            safetyMessage = "Sync blocked by safety brake: 6 deletions (60% of 10 items)",
            safetyRuleId = "r1",
            safetyRuleName = "Photos",
        )
        assertEquals(WorkerDecision.Outcome.SUCCESS, WorkerDecision.decide(summary, 0))
        assertEquals(WorkerDecision.Outcome.SUCCESS, WorkerDecision.decide(summary, 2))
        // Mixed safety-blocked + retryable errors follows normal retry logic.
        assertEquals(
            WorkerDecision.Outcome.RETRY,
            WorkerDecision.decide(summary.copy(errors = 3), 0),
        )
        assertEquals(
            WorkerDecision.Outcome.FAILURE,
            WorkerDecision.decide(summary.copy(errors = 3), 2),
        )
        assertEquals(
            "partial success with other errors is still SUCCESS",
            WorkerDecision.Outcome.SUCCESS,
            WorkerDecision.decide(summary.copy(errors = 3, uploaded = 1), 0),
        )
        assertTrue(
            WorkerNotificationPolicy.shouldNotify(
                listOf(rule().copy(perFolderConditions = true, notifyErrors = true)),
                summary,
            ),
        )
        assertFalse(
            WorkerNotificationPolicy.shouldNotify(
                listOf(rule().copy(perFolderConditions = true, notifyErrors = false)),
                summary,
            ),
        )
        val content = NotificationContentBuilder.buildResult(summary, hideContent = false)
        assertTrue(content.title.contains("needs attention"))
        assertTrue(content.text.contains("Blocked by safety brake"))
        assertTrue(content.text.contains("6"))
        assertTrue(content.bigText!!.contains("confirm"))
        assertFalse(content.actions.any { it.name == "RETRY" })
        assertNotNull(content.errorRemediationHint)
        // Privacy mode hides rule/path content but keeps blocked counts.
        val hidden = NotificationContentBuilder.buildResult(
            summary.copy(safetyRuleName = "Private"),
            hideContent = true,
            ruleName = "Private",
        )
        assertFalse(hidden.title.contains("Private"))
        assertFalse(hidden.text.contains("Private"))
        assertFalse(hidden.bigText!!.contains("Private"))
        assertTrue(hidden.text.contains("Blocked by safety brake"))
        assertTrue(hidden.text.contains("6"))
        // Non-private blocked notifications name the blocked rule and state scope precisely.
        val named = NotificationContentBuilder.buildResult(
            summary.copy(safetyRuleName = "Private"), hideContent = false, ruleName = "Private",
        )
        assertTrue(named.title.contains("Private"))
        assertTrue(named.text.contains("for Private"))
        assertTrue(named.text.contains("this rule's files were not changed"))
        assertFalse(named.text.contains("nothing was changed"))
        val mixed = NotificationContentBuilder.buildResult(
            summary.copy(uploaded = 2), hideContent = false, ruleName = "Private",
        )
        assertTrue(mixed.text.contains("other rules in the same run may have completed"))
        // Path/root blocks are never presented as confirmable.
        val pathBlocked = NotificationContentBuilder.buildResult(
            summary.copy(
                safetyReason = SafetyReason.UNSAFE_PATH.name,
                safetyDeleteCount = 0,
                safetyPercent = 0.0,
                safetyRuleName = "Photos",
            ),
            hideContent = false,
            ruleName = "Photos",
        )
        assertFalse(pathBlocked.bigText!!.contains("confirm"))
        assertTrue(pathBlocked.bigText!!.contains("cannot be bypassed or approved away"))
    }
}
