package com.webdavsync.ui

/**
 * Pure copy/state helpers for the SYNC-02 remote content verification
 * settings card (opt-in; default off so existing behavior is unchanged).
 */
object RemoteVerifyUi {
    const val TITLE = "Remote content verification"
    const val TOGGLE_TITLE = "Verify remote content (opt-in)"
    const val TOGGLE_SUBTITLE =
        "Prove remote bytes match local or recorded content before baselines, resumed downloads, " +
            "ambiguous PUT recovery and destructive operations (extra network and I/O cost)"
    const val HELP_TEXT =
        "When enabled, the engine verifies remote content at BASELINE creation, after a resumed " +
            "download before promotion, after ambiguous PUT recovery, and before destructive " +
            "operations (remote delete/replace, local delete propagation, replace-download and " +
            "expiry deletion). Server checksums (DAV-09 listing or Digest headers) are preferred " +
            "when available; otherwise a bounded streaming GET reads the remote file and " +
            "compares hashes (encrypted rules decrypt to plaintext and compare the local plaintext " +
            "hash, and still verify wire checksums when offered). Verification GETs use the " +
            "configured bandwidth limiter and do not advance file progress or transfer metrics. " +
            "Local proof hashes are always read freshly rather than from the local hash cache. " +
            "A mismatch or failed/unsupported verification protects the path: no baseline record " +
            "is created, no resume promotion happens, and destructive operations are blocked with " +
            "both sides preserved and reported as a conflict/error."
    const val TRUST_WARNING =
        "Opt-in and off by default. Enabling adds network reads/IO (server checksum paths avoid " +
            "body downloads where the server supports them; otherwise a bounded streaming GET may " +
            "re-download the file) and can slow syncs. Mismatches or unverifiable servers fail " +
            "closed: baselines and destructive changes are blocked and both sides are kept safe. " +
            "Turning this off restores the previous behavior."

    fun toggleSummary(enabled: Boolean): String = if (enabled) "On" else "Off"

    fun summary(enabled: Boolean): String =
        "Status: ${toggleSummary(enabled)} · server checksum preferred, streaming fallback"
}
