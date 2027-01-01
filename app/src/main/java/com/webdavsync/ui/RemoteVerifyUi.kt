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
            "expiry deletion). Server checksums may avoid a body download only for a plain " +
            "file with a listing checksum (DAV-09 property) and a comparable local digest " +
            "(SHA-256 directly, or MD5/SHA-512 hashed freshly from the local file); a response " +
            "Digest header arrives only with a GET and is verified over the streamed bytes " +
            "instead. Otherwise a bounded streaming GET reads the remote file and compares " +
            "hashes. Encrypted rules " +
            "always stream and decrypt to plaintext (and still verify wire checksums when " +
            "offered); plain destructive guards with only MD5/SHA-512 server checksums may also " +
            "stream because no fresh local digest is available. Verification GETs use the " +
            "configured bandwidth limiter, do not advance file progress or transfer metrics, " +
            "and add no separate retry/backoff loop beyond the shared client's normal transport " +
            "behavior. Pause/cancel applies at file boundaries: an in-progress verification " +
            "GET/hash/decrypt completes before stopping (hard cancellation is cooperative per " +
            "read). Local proof hashes are always read freshly rather than from the local hash " +
            "cache. A mismatch or failed/unsupported verification protects the path: no baseline " +
            "record is created, no resume promotion happens, and destructive operations are " +
            "blocked with both sides preserved and reported as a conflict/error. Baseline " +
            "mismatches are unresolved protected conflicts resolved with explicit conflict " +
            "resolution; they do not create keep-both conflict copies. Explicit conflict " +
            "resolution (keep phone/server) and trash-retention sweeps intentionally bypass " +
            "remote content verification, and keep-both conflict-copy uploads are new files only " +
            "verified on ambiguous PUT recovery."
    const val TRUST_WARNING =
        "Opt-in and off by default. Enabling adds network reads/IO: a listing server checksum " +
            "may avoid body downloads for plain uploads/verifications where a comparable local " +
            "digest is available, but response Digest metadata arrives only with a GET, " +
            "encrypted rules always stream/decrypt, and some destructive guards may stream " +
            "when no fresh local digest is available, so a bounded streaming GET may " +
            "re-download the file and slow syncs. Mismatches or unverifiable servers fail " +
            "closed: baselines and destructive changes are blocked and both sides are kept safe. " +
            "Explicit conflict resolution and trash-retention sweeps bypass verification. " +
            "Turning this off restores the previous behavior."

    fun toggleSummary(enabled: Boolean): String = if (enabled) "On" else "Off"

    fun summary(enabled: Boolean): String =
        "Status: ${toggleSummary(enabled)} · server checksum when comparable, streaming fallback"
}
