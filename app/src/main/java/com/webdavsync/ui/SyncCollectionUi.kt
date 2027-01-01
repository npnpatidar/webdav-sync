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
            "unsupported-protocol, token, response and 404 fallbacks use full folder listings."
    const val HELP_TEXT =
        "Uses RFC 6578 REPORT sync-collection (DAV:sync-token) after an initial full listing so later " +
            "runs request only changed remote entries. Requires server support: DAV:sync-collection must " +
            "be advertised in supported-report-set; the capability report shows advertised support only " +
            "(not verified) and Test connection does not send REPORT. If the saved capability report says " +
            "not advertised, token/REPORT requests are skipped and full listings are used; if capability " +
            "is unknown, token/REPORT are attempted. Compatibility varies; treat this as experimental. " +
            "Unsupported-protocol, invalid/expired token, malformed/unmergeable response and HTTP 404 " +
            "REPORT failures fall back to full folder listings for that run; hard errors (401, non-token " +
            "403, 429, 5xx) and network/I/O errors surface as normal sync errors. Stale listing state " +
            "(24 hours, 50 incremental reports, 7 days token age, or clock rollback) uses a full " +
            "reconcile; truncated responses use bounded paging. Clean fallbacks and removal confirmations " +
            "can fetch a fresh token and rebuild or confirm the baseline; token-unavailable, transient " +
            "token-fetch failure or clock rollback retains the old listing state. REPORT removals are " +
            "never trusted alone: any removal triggers a full folder-listing confirmation before local " +
            "changes are planned, REPORT never deletes remote files, and " +
            "deletion/conflict/safety/transfer rules are unchanged. Sync tokens and snapshots stay " +
            "device-local, are not exported in configuration archives, and are cleared whenever this " +
            "toggle changes (synced records/baselines are kept); turning it off restores full folder " +
            "listings."
    const val TRUST_WARNING =
        "Experimental and off by default. Server advertisement is not proof of RFC 6578 compliance: " +
            "buggy or partial implementations can return errors, stale tokens or incomplete data, " +
            "though removals are always confirmed by a full listing first. Unsupported-protocol, " +
            "invalid/expired token, malformed/merge response and 404 REPORT failures fall back to full " +
            "listings (slower); hard 401, non-token 403, 429, 5xx, network or I/O errors surface as " +
            "normal sync errors. Enable on one rule first and review the logs; turning it off restores " +
            "full folder listings."
    const val CHIP_LABEL = "Incremental listing (sync-collection)"
    const val CONDITIONS_SEGMENT = "incremental listing (sync-collection)"
    const val CAPABILITY_ADVERTISED_NOTE =
        "used when per-rule Incremental sync is enabled; protocol, token, response and 404 fallbacks " +
            "use full listings, while hard HTTP and network errors surface normally"
    const val CAPABILITY_NOT_ADVERTISED_NOTE =
        "full folder listings are used; per-rule Incremental sync skips token and REPORT requests"

    /** Bounds for UI copy size checks (help stays readable on phones). */
    const val MAX_HELP_TEXT_CHARS = 1600
    const val MAX_TRUST_WARNING_CHARS = 600

    /** Initial form value: new rules default off; edits load the persisted choice. */
    fun initialEnabled(existing: FolderRule?): Boolean = existing?.useSyncCollection ?: false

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

    /** Candidate value saved from the visible form toggle. */
    fun candidateValue(current: Boolean): Boolean = current

    /** Templates never manage this opt-in; user choice is preserved unchanged. */
    fun templateValue(current: Boolean): Boolean = current
}
