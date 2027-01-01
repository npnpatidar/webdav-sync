package com.webdavsync.ui

/**
 * Pure copy/state helpers for the SYNC-01/ARCH-04 local hash cache settings
 * card (device-local derived index; opt-in default off).
 */
object HashCacheUi {
    const val TITLE = "Local hash cache"
    const val TOGGLE_TITLE = "Cache local file hashes (opt-in)"
    const val TOGGLE_SUBTITLE =
        "Reuse SHA-256 hashes of unchanged local files across syncs (requires matching size and mtime) " +
            "(verifyContents, baselines, dedupe, transfers and conflict checks)"
    const val HELP_TEXT =
        "When enabled, local SHA-256 hashes are cached on this device, keyed by rule scope and " +
            "relative path, when size and mtime still match exactly. Cached hashes are reused for " +
            "content verification (verifyContents), legacy baseline hash migration, first-seen " +
            "BASELINE records, upload/download and conflict-copy hash seeding, MediaStore " +
            "content-hash dedupe and conflict local-hash checks, so unchanged files avoid repeat " +
            "reads and interrupted hashing resumes from saved checkpoints. The cache is bounded " +
            "(up to 50,000 entries, 20,000 per rule, 8 MiB) and stays on this device: it is never " +
            "exported in configuration archives and is cleared by configuration import and affected " +
            "rule/profile changes."
    const val TRUST_WARNING =
        "Hashing is a metadata heuristic: a file replaced with the exact same size and modification " +
            "time can reuse a stale cached hash. Post-download verification and destructive " +
            "replace/delete/expiry guards still read files freshly. Clear the cache or turn this " +
            "off if you need every verifyContents run to re-read the disk."
    const val CLEAR_BUTTON = "Clear hash cache"
    const val CLEAR_SUCCESS = "Local hash cache cleared."
    const val CLEAR_FAILURE = "Could not clear the local hash cache."

    fun entriesLabel(entries: Int): String {
        val count = entries.coerceAtLeast(0)
        return "$count cached hash${if (count == 1) "" else "es"}"
    }

    fun summary(enabled: Boolean, entries: Int): String =
        "Status: ${if (enabled) "On" else "Off"} · ${entriesLabel(entries)}"

    fun clearEnabled(entries: Int, saving: Boolean, busy: Boolean, syncActive: Boolean): Boolean =
        entries > 0 && !saving && !busy && !syncActive

    fun toggleSummary(enabled: Boolean): String = if (enabled) "On" else "Off"
}
