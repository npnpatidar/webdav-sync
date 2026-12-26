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
     * Plugged in OR battery status charging/full. Phones with a charge limit
     * (e.g. stop at 80%) report "plugged" while status is NOT_CHARGING; the
     * WorkManager requiresCharging constraint treats them as charging, so we
     * must too (otherwise a charging-only rule never runs there).
     */
    fun isCharging(plugged: Int, status: Int, statusCharging: Int, statusFull: Int): Boolean =
        plugged != 0 || status == statusCharging || status == statusFull

    /**
     * Fingerprint check before any expiry delete: the file must still be the
     * file that was synced. Deliberately strict — when in doubt, keep:
     * - size must be known (>= 0) and equal (0-byte files are valid)
     * - mtime must be known (> 0) on both sides and equal. Providers that do
     *   not report mtime (0) therefore never lose files to auto-deletion;
     *   a same-size edit can never be mistaken for "unchanged".
     */
    fun isUnchanged(
        recordedSize: Long,
        currentSize: Long,
        recordedModified: Long,
        currentModified: Long,
    ): Boolean {
        if (recordedSize < 0 || currentSize < 0) return false
        if (currentSize != recordedSize) return false
        if (recordedModified <= 0 || currentModified <= 0) return false
        return recordedModified == currentModified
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
