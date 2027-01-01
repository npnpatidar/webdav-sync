package com.webdavsync

import com.webdavsync.data.FolderRule
import com.webdavsync.data.StateCodec
import com.webdavsync.sync.RuleIdentity
import com.webdavsync.ui.FormPreservation
import com.webdavsync.ui.RuleTemplatesUi
import com.webdavsync.ui.SyncCollectionUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** DAV-02 S6 pure UI/copy/state helpers for the per-rule sync-collection opt-in. */
class SyncCollectionUiTest {

    private fun rule(
        id: String = "r1",
        name: String = "Rule",
        useSyncCollection: Boolean = false,
    ) = FolderRule(
        id = id,
        profileId = "p1",
        name = name,
        localTreeUri = "content://tree/x",
        localLabel = "X",
        remotePath = "sync",
        useSyncCollection = useSyncCollection,
    )

    @Test
    fun optInDefaultsOffAndToggleDraftTracksDirtySaveResetAndRebind() {
        val fresh = SyncCollectionUi.draftFor(null)
        assertFalse(fresh.baseline)
        assertFalse(fresh.current)
        assertFalse(fresh.dirty)
        assertFalse(SyncCollectionUi.initialEnabled(null))
        assertFalse(SyncCollectionUi.resetValue(null))
        assertFalse(SyncCollectionUi.rebindValue(null))

        val toggledOn = fresh.toggle(true)
        assertTrue(toggledOn.current)
        assertTrue(toggledOn.dirty)
        assertTrue(toggledOn.candidate())
        assertTrue(SyncCollectionUi.formDirty(baseline = false, current = true))
        assertTrue(SyncCollectionUi.candidateValue(true))

        // Discarding an unsaved toggle restores the saved baseline.
        val reset = toggledOn.reset()
        assertFalse(reset.current)
        assertFalse(reset.dirty)
        assertFalse(SyncCollectionUi.resetValue(rule(useSyncCollection = false)))

        // A successful save makes the new value the baseline.
        val saved = toggledOn.saved()
        assertTrue(saved.baseline)
        assertTrue(saved.current)
        assertFalse(saved.dirty)
        assertTrue(saved.candidate())

        // Reopening/rebinding an existing rule reloads its persisted choice;
        // toggling back off is dirty and saved as off.
        val existingOn = SyncCollectionUi.draftFor(rule(useSyncCollection = true))
        assertEquals(existingOn, SyncCollectionUi.rebindDraft(rule(useSyncCollection = true)))
        assertTrue(existingOn.baseline)
        assertTrue(existingOn.current)
        assertFalse(existingOn.dirty)
        val toggledOff = existingOn.toggle(false)
        assertTrue(toggledOff.dirty)
        assertFalse(toggledOff.candidate())
        assertFalse(toggledOff.saved().dirty)
        assertFalse(toggledOff.saved().baseline)

        val existingOff = SyncCollectionUi.draftFor(rule(useSyncCollection = false))
        assertFalse(existingOff.baseline)
        assertFalse(existingOff.current)
        assertFalse(existingOff.dirty)
    }

    @Test
    fun canonicalSavePersistsToggleWhileLegacySavesKeepStoredChoice() {
        val existingOff = rule(useSyncCollection = false)
        val existingOn = rule(useSyncCollection = true)

        // Canonical form save (updateSyncCollection = true) accepts both
        // directions of the visible toggle, including on new rules.
        val newOn = FormPreservation.preserveRuleSchedulingFields(
            rule(id = "new", useSyncCollection = true),
            existing = null,
            updateSchedulingFields = true,
            updateSyncCollection = true,
        )
        assertTrue(newOn.useSyncCollection)
        val enabled = FormPreservation.preserveRuleSchedulingFields(
            rule(name = "Edited", useSyncCollection = true),
            existing = existingOff,
            updateSchedulingFields = true,
            updateSyncCollection = true,
        )
        assertTrue(enabled.useSyncCollection)
        val disabled = FormPreservation.preserveRuleSchedulingFields(
            rule(name = "Edited", useSyncCollection = false),
            existing = existingOn,
            updateSchedulingFields = true,
            updateSyncCollection = true,
        )
        assertFalse(disabled.useSyncCollection)

        // Legacy saves that do not pass updateSyncCollection keep the stored
        // value so unrelated callers can never enable/disable implicitly.
        assertFalse(
            FormPreservation.preserveRuleSchedulingFields(
                rule(useSyncCollection = true),
                existingOff,
                updateSchedulingFields = true,
            ).useSyncCollection,
        )
        assertTrue(
            FormPreservation.preserveRuleSchedulingFields(
                rule(useSyncCollection = false),
                existingOn,
            ).useSyncCollection,
        )
        assertTrue(
            FormPreservation.preserveRuleSchedulingFields(
                rule(useSyncCollection = false),
                existingOn,
                updateSchedulingFields = true,
            ).useSyncCollection,
        )

        // Toggling persists through StateCodec and never changes rule identity
        // (synced records/baselines are kept; store clears only listing state).
        val encoded = StateCodec.encodeRules(listOf(enabled))
        val decoded = StateCodec.decodeRules(encoded)
        assertTrue(decoded.ok)
        assertTrue(decoded.value.single().useSyncCollection)
        assertEquals(enabled, decoded.value.single())
        assertTrue(RuleIdentity.sameIdentity(existingOff, existingOn))
    }

    @Test
    fun templatesPreserveUserChoiceAndNeverManageSyncCollection() {
        assertFalse(RuleTemplatesUi.FormValues().useSyncCollection)
        val enabled = RuleTemplatesUi.FormValues(useSyncCollection = true, name = "Keep")
        // The opt-in is not a template-managed field: an otherwise pristine
        // form with only this toggle on does not trigger template confirmation
        // detection or lose the choice when a template is applied.
        assertFalse(RuleTemplatesUi.hasTemplateManagedChanges(enabled))
        assertFalse(RuleTemplatesUi.shouldConfirmApply(existingRule = false, values = enabled))
        for (template in RuleTemplatesUi.templates) {
            val appliedOn = RuleTemplatesUi.apply(template, enabled)
            assertTrue("${template.id} must preserve opt-in", appliedOn.useSyncCollection)
            assertEquals("Keep", appliedOn.name)
            val appliedOff = RuleTemplatesUi.apply(template, RuleTemplatesUi.FormValues())
            assertFalse("${template.id} must keep default off", appliedOff.useSyncCollection)
            // Matching/active-template checks still ignore the opt-in choice.
            assertTrue(
                "template ${template.id} should stay selected",
                RuleTemplatesUi.matchesTemplate(template, appliedOff.copy(useSyncCollection = true)),
            )
        }
        assertTrue(SyncCollectionUi.templateValue(true))
        assertFalse(SyncCollectionUi.templateValue(false))
    }

    @Test
    fun helpAndTrustCopyIsAccurateBoundedAndHonest() {
        val help = SyncCollectionUi.HELP_TEXT
        val trust = SyncCollectionUi.TRUST_WARNING
        assertTrue(help.length <= SyncCollectionUi.MAX_HELP_TEXT_CHARS)
        assertTrue(trust.length <= SyncCollectionUi.MAX_TRUST_WARNING_CHARS)
        assertTrue(SyncCollectionUi.TOGGLE_TITLE.contains("Incremental sync"))
        assertTrue(SyncCollectionUi.TOGGLE_TITLE.contains("experimental"))
        assertTrue(SyncCollectionUi.TOGGLE_TITLE.contains("sync-collection"))
        for (expected in listOf(
            "RFC 6578",
            "REPORT sync-collection",
            "DAV:sync-token",
            "supported-report-set",
            "Requires server support",
            "capability report shows advertised support only (not verified)",
            "Test connection does not send REPORT",
            "Compatibility varies",
            "experimental",
            "stale",
            "24 hours",
            "50 incremental reports",
            "7 days token age",
            "clock rollback",
            "automatically falls back to full folder listings",
            "bounded paging",
            "full folder-listing confirmation",
            "REPORT never deletes remote files",
            "device-local",
            "not exported in configuration archives",
            "cleared whenever this toggle changes",
            "synced records/baselines are kept",
            "turning it off restores full folder listings",
        )) {
            assertTrue("HELP_TEXT missing '$expected'", help.contains(expected))
        }
        for (expected in listOf(
            "Experimental and off by default",
            "advertisement is not proof",
            "errors, stale tokens or incomplete data",
            "removals are always confirmed by a full listing first",
            "falls back to full listings",
            "slower",
            "review the logs",
        )) {
            assertTrue("TRUST_WARNING missing '$expected'", trust.contains(expected))
        }
        assertFalse(help.contains("guaranteed", ignoreCase = true))
        assertFalse(trust.contains("guaranteed", ignoreCase = true))
        assertFalse(help.contains("http://"))
        assertFalse(help.contains("https://"))
    }

    @Test
    fun ruleCardInspectorConditionsAndReviewSummariesReflectActiveState() {
        assertEquals("Off", SyncCollectionUi.toggleSummary(false))
        assertEquals("On", SyncCollectionUi.toggleSummary(true))
        assertTrue(SyncCollectionUi.summary(false).contains("Off"))
        assertTrue(SyncCollectionUi.summary(false).contains("full folder listings"))
        assertTrue(SyncCollectionUi.summary(true).contains("On"))
        assertTrue(SyncCollectionUi.summary(true).contains("fallback"))

        // Default off: card chip and conditions segment are absent, while
        // review/inspector copy still states the effective full-listing mode.
        assertNull(SyncCollectionUi.chipLabel(false))
        assertNull(SyncCollectionUi.conditionsSegment(false))
        assertFalse(SyncCollectionUi.reviewSummary(false).contains("Incremental sync on"))
        assertTrue(SyncCollectionUi.reviewSummary(false).contains("Full folder listings"))
        assertTrue(SyncCollectionUi.inspectorLabel(false).contains("Off"))
        assertTrue(SyncCollectionUi.inspectorLabel(false).contains("full folder listings"))

        // Enabled: card chip, conditions segment, inspector and review show
        // the active mode and the fallback/removal-confirmation contract.
        assertEquals("Incremental listing (sync-collection)", SyncCollectionUi.chipLabel(true))
        assertEquals("incremental listing (sync-collection)", SyncCollectionUi.conditionsSegment(true))
        val review = SyncCollectionUi.reviewSummary(true)
        assertTrue(review.contains("Incremental sync on"))
        assertTrue(review.contains("experimental"))
        assertTrue(review.contains("removal confirmation"))
        assertTrue(review.contains("full-listing fallback"))
        val inspector = SyncCollectionUi.inspectorLabel(true)
        assertTrue(inspector.contains("On"))
        assertTrue(inspector.contains("experimental"))
        assertTrue(inspector.contains("removals confirmed by full listing"))
        assertTrue(inspector.contains("automatic fallback"))
    }

    @Test
    fun capabilityWordingMatchesRuleUiWithoutClaimingVerification() {
        val advertised = SyncCollectionUi.CAPABILITY_ADVERTISED_NOTE
        val notAdvertised = SyncCollectionUi.CAPABILITY_NOT_ADVERTISED_NOTE
        assertTrue(advertised.contains("advertised only"))
        assertTrue(advertised.contains("not verified"))
        assertTrue(advertised.contains("per-rule Incremental sync when enabled"))
        assertTrue(advertised.contains("automatic fallback to full listings"))
        assertTrue(advertised.contains("unsupported or errors"))
        assertTrue(notAdvertised.contains("full folder listings are always used"))
        assertTrue(notAdvertised.contains("falls back to full listings"))
        assertFalse(advertised.contains("VERIFIED"))
        assertFalse(advertised.contains("http://"))
        assertFalse(advertised.contains("https://"))
        assertFalse(notAdvertised.contains("http://"))
        assertFalse(notAdvertised.contains("https://"))
    }
}
