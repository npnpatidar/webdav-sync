package com.webdavsync.sync

enum class ExpiryDecision {
    DELETE,
    KEEP_PROTECTED,
    KEEP_REMOTE_UNCONFIRMED,
    KEEP_OTHER_RULE,
    KEEP_EDITED,
}

/** Pure power/expiry decisions (unit-testable on the JVM). */
object SyncConstraints {

    /**
     * Should a scheduled (not manual insta-sync) run proceed now?
     * - chargingOnly and not charging -> no
     * - below minBatteryPercent and not charging -> no (defer, not fail)
     * - charging -> yes regardless of the percentage threshold
     */
    fun shouldRunNow(
        batteryPercent: Int,
        isCharging: Boolean,
        minBatteryPercent: Int,
        chargingOnly: Boolean,
    ): Boolean {
        if (chargingOnly && !isCharging) return false
        if (!isCharging && minBatteryPercent > 0 && batteryPercent < minBatteryPercent) return false
        return true
    }

    /**
     * Fingerprint check before any expiry delete: the file must still be the
     * file that was synced, as far as size+mtime can tell. Strict on
     * purpose — when in doubt the file is kept:
     * - unknown size (< 0, SAF providers may return -1) -> not unchanged
     * - size changed -> edited, keep
     * - recorded mtime known but current mtime unavailable/changed -> keep
     * A 0-byte file is valid (recordedSize == 0), only negative is unknown.
     */
    fun isUnchanged(
        recordedSize: Long,
        currentSize: Long,
        recordedModified: Long,
        currentModified: Long,
    ): Boolean {
        if (recordedSize < 0 || currentSize < 0) return false
        if (currentSize != recordedSize) return false
        if (recordedModified > 0) {
            if (currentModified <= 0 || currentModified != recordedModified) return false
        }
        return true
    }

    /**
     * Decision for expiry of one synced record (see SyncEngine class doc).
     * Pure so every "do not delete" precondition is unit-tested:
     * - protected this run (upload/download failed or conflict) -> keep
     * - remote copy not confirmed with the exact recorded size -> keep
     * - another enabled rule still needs the document -> keep
     * - local file edited since sync (strict fingerprint) -> keep
     * Only when all checks pass may the local copy be deleted.
     */
    fun expiryDecision(
        remoteListingSize: Long?,
        recordedRemoteSize: Long,
        protectedThisRun: Boolean,
        blockedByOtherRule: Boolean,
        localUnchanged: Boolean,
    ): ExpiryDecision {
        if (protectedThisRun) return ExpiryDecision.KEEP_PROTECTED
        if (remoteListingSize == null || remoteListingSize < 0 ||
            recordedRemoteSize < 0 || remoteListingSize != recordedRemoteSize
        ) {
            return ExpiryDecision.KEEP_REMOTE_UNCONFIRMED
        }
        if (blockedByOtherRule) return ExpiryDecision.KEEP_OTHER_RULE
        if (!localUnchanged) return ExpiryDecision.KEEP_EDITED
        return ExpiryDecision.DELETE
    }

    /** deleteAfterDays == 0 means "never delete". */
    fun isExpired(syncedAtEpochMs: Long, deleteAfterDays: Int, nowEpochMs: Long): Boolean {
        if (deleteAfterDays <= 0) return false
        val ageMs = nowEpochMs - syncedAtEpochMs
        val limitMs = deleteAfterDays.toLong() * 24L * 60L * 60L * 1000L
        return ageMs >= limitMs
    }
}
