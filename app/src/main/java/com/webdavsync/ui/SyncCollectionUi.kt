package com.webdavsync.ui

import com.webdavsync.data.FolderRule

/**
 * Pure copy/state helpers for the DAV-02 S6 per-rule RFC 6578
 * `REPORT sync-collection` opt-in (default off; experimental).
 *
 * The toggle only changes how the remote listing is fetched. Planning,
 * conflict handling, deletion propagation, safety brakes and transfer rules
 * are unchanged; REPORT removals are confirmed by a full listing and never
 * delete remote files. No helper performs network, engine or store work.
 */
object SyncCollectionUi {
    const val TITLE = "Remote listing"
    const val TOGGLE_TITLE = "Incremental sync (sync-collection, experimental)"
    const val TOGGLE_SUBTITLE =
        "Use RFC 6578 REPORT sync-collection to list only changes when the server advertises it; " +
            "falls back to full folder listings automatically."
    const val HELP_TEXT =
        "Uses RFC 6578 REPORT sync-collection (DAV:sync-token) after an initial full listing so later " +
            "runs request only changed remote entries instead of every folder listing. Requires server " +
            "support: the server must advertise DAV:sync-collection in supported-report-set; the " +
            "capability report shows advertised support only (not verified) and Test connection does not " +
            "send REPORT. Compatibility varies between servers, so treat this as experimental. If the " +
            "server does not advertise or rejects sync-collection, a token is invalid/expired, a response " +
            "is malformed or cannot be merged, or the device-local listing state is stale (about 24 hours, " +
            "50 incremental reports, 7 days token age, or clock rollback), sync automatically falls back " +
            "to full folder listings for that run and rebuilds the baseline; truncated responses are " +
            "followed with bounded paging. Removed entries reported by REPORT are never trusted on their " +
            "own: any removal triggers a full folder-listing confirmation before local changes are " +
            "planned, REPORT never deletes remote files, and existing deletion/conflict/safety/transfer " +
            "rules are unchanged. Sync tokens and snapshots stay device-local, are not exported in " +
            "configuration archives, and are cleared whenever this toggle changes (synced " +
            "records/baselines are kept); turning it off restores full folder listings."
    const val TRUST_WARNING =
        "Experimental and off by default. Server advertisement is not proof of RFC 6578 compliance: " +
            "buggy or partial implementations can return errors, stale tokens or incomplete data, " +
            "though removals are always confirmed by a full listing first and any REPORT failure " +
            "falls back to full listings (slower). Enable on one rule first and review the logs; " +
            "turning it off restores full folder listings."
    const val CHIP_LABEL = "Incremental listing (sync-collection)"
    const val CONDITIONS_SEGMENT = "incremental listing (sync-collection)"
    const val CAPABILITY_ADVERTISED_NOTE =
        "advertised only (not verified); used by per-rule Incremental sync when enabled, with " +
            "automatic fallback to full listings if unsupported or errors occur"
    const val CAPABILITY_NOT_ADVERTISED_NOTE =
        "full folder listings are always used; per-rule Incremental sync also falls back to full listings"

    /** Bounds for UI copy size checks (help stays readable on phones). */
    const val MAX_HELP_TEXT_CHARS = 1600
    const val MAX_TRUST_WARNING_CHARS = 600

    /** Initial form value: new rules default off; edits load the persisted choice. */
    fun initialEnabled(existing: FolderRule?): Boolean = existing?.useSyncCollection ?: false

    /** Compact toggle state label (matches other opt-in settings cards). */
    fun toggleSummary(enabled: Boolean): String = if (enabled) "On" else "Off"

    fun summary(enabled: Boolean): String =
        if (enabled) {
            "Status: On · incremental REPORT with automatic full-listing fallback"
        } else {
            "Status: Off · full folder listings (default)"
        }

    /** Review-step summary; always states the effective listing mode. */
    fun reviewSummary(enabled: Boolean): String =
        if (enabled) {
            "Incremental sync on (sync-collection, experimental; removal confirmation and full-listing fallback)"
        } else {
            "Full folder listings (Incremental sync off)"
        }

    /** Inspector row value; states the active mode and its safety/fallback contract. */
    fun inspectorLabel(enabled: Boolean): String =
        if (enabled) {
            "On (sync-collection, experimental; removals confirmed by full listing; automatic fallback)"
        } else {
            "Off (full folder listings)"
        }

    /** Rule-card chip is shown only when enabled (default-off card unchanged). */
    fun chipLabel(enabled: Boolean): String? = if (enabled) CHIP_LABEL else null

    /** Optional segment appended to the form's sync-conditions summary when enabled. */
    fun conditionsSegment(enabled: Boolean): String? = if (enabled) CONDITIONS_SEGMENT else null

    /** Dirty comparison against the persisted/baseline value. */
    fun formDirty(baseline: Boolean, current: Boolean): Boolean = baseline != current

    /** Candidate value saved from the visible form toggle. */
    fun candidateValue(current: Boolean): Boolean = current

    /** Reset/discard back to the saved rule value (new rule -> default off). */
    fun resetValue(existing: FolderRule?): Boolean = initialEnabled(existing)

    /** Rebinding the form to a rule reloads its persisted choice. */
    fun rebindValue(rule: FolderRule?): Boolean = initialEnabled(rule)

    /** Templates never manage this opt-in; user choice is preserved unchanged. */
    fun templateValue(current: Boolean): Boolean = current

    /** Pure lifecycle model used by tests and available to other callers. */
    data class RuleToggleDraft(
        val baseline: Boolean,
        val current: Boolean,
    ) {
        val dirty: Boolean get() = baseline != current
        fun toggle(value: Boolean): RuleToggleDraft = copy(current = value)
        fun reset(): RuleToggleDraft = copy(current = baseline)

        /** After a successful save the current choice becomes the new baseline. */
        fun saved(): RuleToggleDraft = RuleToggleDraft(baseline = current, current = current)

        /** Saved candidate value; report removals never change it. */
        fun candidate(): Boolean = current
    }

    fun draftFor(existing: FolderRule?): RuleToggleDraft {
        val initial = initialEnabled(existing)
        return RuleToggleDraft(baseline = initial, current = initial)
    }

    fun rebindDraft(rule: FolderRule?): RuleToggleDraft = draftFor(rule)
}
