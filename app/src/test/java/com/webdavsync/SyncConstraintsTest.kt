package com.webdavsync

import com.webdavsync.sync.ExpiryDecision
import com.webdavsync.sync.SyncConstraints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncConstraintsTest {

    @Test
    fun noConstraintsAlwaysRuns() {
        assertTrue(SyncConstraints.shouldRunNow(0, isCharging = false, 0, chargingOnly = false))
    }

    @Test
    fun chargingOnlyBlocksWhenUnplugged() {
        assertFalse(SyncConstraints.shouldRunNow(90, isCharging = false, 0, chargingOnly = true))
        assertTrue(SyncConstraints.shouldRunNow(5, isCharging = true, 0, chargingOnly = true))
    }

    @Test
    fun minimumBatteryDefersUnlessCharging() {
        assertFalse(SyncConstraints.shouldRunNow(19, isCharging = false, minBatteryPercent = 20, chargingOnly = false))
        assertTrue(SyncConstraints.shouldRunNow(20, isCharging = false, minBatteryPercent = 20, chargingOnly = false))
        // Plugged in: threshold does not block.
        assertTrue(SyncConstraints.shouldRunNow(5, isCharging = true, minBatteryPercent = 20, chargingOnly = false))
    }

    @Test
    fun unchangedFingerprintIsStrictWhenUnknown() {
        // Exact match (incl. a legitimate 0-byte file with known mtime).
        assertTrue(SyncConstraints.isUnchanged(100, 100, 555, 555))
        assertTrue(SyncConstraints.isUnchanged(0, 0, 555, 555))
        // Unknown/legacy mtime (0) on either side -> never treated as
        // unchanged (providers without mtime never auto-delete files).
        assertFalse(SyncConstraints.isUnchanged(100, 100, 0, 556))
        assertFalse(SyncConstraints.isUnchanged(100, 100, 555, 0))
        assertFalse(SyncConstraints.isUnchanged(100, 100, 0, 0))
        // Size changed -> edited.
        assertFalse(SyncConstraints.isUnchanged(100, 101, 555, 555))
        // Same size, mtime changed -> edited (must be kept, not expired).
        assertFalse(SyncConstraints.isUnchanged(100, 100, 555, 556))
        // Unknown size from provider (-1) -> never unchanged, never deleted.
        assertFalse(SyncConstraints.isUnchanged(100, -1, 555, 555))
        assertFalse(SyncConstraints.isUnchanged(-1, 100, 555, 555))
        assertFalse(SyncConstraints.isUnchanged(-1, -1, 0, 0))
    }

    @Test
    fun chargingDetectionAcceptsPluggedInChargeLimitPhones() {
        // plugged (e.g. charge limit reached, status NOT_CHARGING) counts as charging.
        assertTrue(SyncConstraints.isCharging(plugged = 2, status = 3, statusCharging = 2, statusFull = 5))
        assertTrue(SyncConstraints.isCharging(plugged = 0, status = 2, statusCharging = 2, statusFull = 5))
        assertTrue(SyncConstraints.isCharging(plugged = 0, status = 5, statusCharging = 2, statusFull = 5))
        assertFalse(SyncConstraints.isCharging(plugged = 0, status = 3, statusCharging = 2, statusFull = 5))
    }

    @Test
    fun expiryDecisionKeepsUnlessEveryPreconditionHolds() {
        // Happy path: everything confirmed -> DELETE.
        assertEquals(
            ExpiryDecision.DELETE,
            SyncConstraints.expiryDecision(
                remoteListingSize = 100, recordedRemoteSize = 100,
                protectedThisRun = false, blockedByOtherRule = false, localUnchanged = true,
            ),
        )
        // Upload failed / conflict this run -> keep (remote may be gone).
        assertEquals(
            ExpiryDecision.KEEP_PROTECTED,
            SyncConstraints.expiryDecision(100, 100, true, false, true),
        )
        // Remote missing from listing -> keep (local is the only copy).
        assertEquals(
            ExpiryDecision.KEEP_REMOTE_UNCONFIRMED,
            SyncConstraints.expiryDecision(null, 100, false, false, true),
        )
        // Remote changed size (another device) -> keep.
        assertEquals(
            ExpiryDecision.KEEP_REMOTE_UNCONFIRMED,
            SyncConstraints.expiryDecision(50, 100, false, false, true),
        )
        // Unknown remote size or unknown recorded remote size -> keep.
        assertEquals(
            ExpiryDecision.KEEP_REMOTE_UNCONFIRMED,
            SyncConstraints.expiryDecision(-1, 100, false, false, true),
        )
        assertEquals(
            ExpiryDecision.KEEP_REMOTE_UNCONFIRMED,
            SyncConstraints.expiryDecision(100, -1, false, false, true),
        )
        // Another enabled rule needs the file -> keep.
        assertEquals(
            ExpiryDecision.KEEP_OTHER_RULE,
            SyncConstraints.expiryDecision(100, 100, false, true, true),
        )
        // Locally edited -> keep.
        assertEquals(
            ExpiryDecision.KEEP_EDITED,
            SyncConstraints.expiryDecision(100, 100, false, false, false),
        )
    }

    @Test
    fun expiryCountsFromSyncTime() {
        val syncedAt = 1_000_000L
        val day = 24L * 60 * 60 * 1000
        assertFalse(SyncConstraints.isExpired(syncedAt, deleteAfterDays = 0, nowEpochMs = syncedAt + 365 * day))
        assertFalse(SyncConstraints.isExpired(syncedAt, deleteAfterDays = 7, nowEpochMs = syncedAt + 6 * day))
        assertTrue(SyncConstraints.isExpired(syncedAt, deleteAfterDays = 7, nowEpochMs = syncedAt + 7 * day))
        assertTrue(SyncConstraints.isExpired(syncedAt, deleteAfterDays = 7, nowEpochMs = syncedAt + 30 * day))
    }
}
