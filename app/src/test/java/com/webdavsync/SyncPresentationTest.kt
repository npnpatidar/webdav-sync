package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.ConflictInfo
import com.webdavsync.data.FolderRule
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.data.SyncMode
import com.webdavsync.ui.SyncHealth
import com.webdavsync.ui.SyncPresentation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.util.Locale

class SyncPresentationTest {

    private fun rule(id: String = "r1", name: String = "Rule", enabled: Boolean = true) = FolderRule(
        id = id, profileId = "p1", name = name, localTreeUri = "content://tree/x",
        localLabel = "X", remotePath = "sync", mode = SyncMode.TWO_WAY, enabled = enabled,
    )

    private fun log(
        id: String,
        outcome: String,
        ruleId: String? = "r1",
        title: String = "t",
        message: String = "m",
        timestamp: Long = 1L,
    ) = SyncLogEntry(
        id, timestamp, title, message, outcome == LogOutcome.SUCCESS, outcome, ruleId,
    )

    @Test
    fun healthPrecedenceIsBusyThenDisabledThenLastRunOutcome() {
        val r = rule()
        assertEquals(SyncHealth.NO_RUN, SyncPresentation.health(r, null, busy = false))
        assertEquals(SyncHealth.CLEAN, SyncPresentation.health(r, log("1", LogOutcome.SUCCESS), busy = false))
        assertEquals(SyncHealth.NEEDS_REVIEW, SyncPresentation.health(r, log("1", LogOutcome.CONFLICTS), busy = false))
        assertEquals(SyncHealth.NEEDS_REVIEW, SyncPresentation.health(r, log("1", LogOutcome.ERROR), busy = false))
        assertEquals(SyncHealth.DISABLED, SyncPresentation.health(r.copy(enabled = false), log("1", LogOutcome.ERROR), busy = false))
        // Disabled rules never show "Syncing" while a manual sync runs.
        assertEquals(SyncHealth.DISABLED, SyncPresentation.health(r.copy(enabled = false), log("1", LogOutcome.ERROR), busy = true))
        // An enabled rule shows "Syncing" while a run may be touching it.
        assertEquals(SyncHealth.SYNCING, SyncPresentation.health(r, log("1", LogOutcome.ERROR), busy = true))
    }

    @Test
    fun latestLogIgnoresEntriesOfOtherRulesAndLegacyUnattributedLogsAndUsesMaxTimestamp() {
        val logs = listOf(
            log("a", LogOutcome.SUCCESS, ruleId = "r2", timestamp = 300L),
            log("b", LogOutcome.ERROR, ruleId = null, timestamp = 999L), // legacy / app-level
            log("c", LogOutcome.CONFLICTS, ruleId = "r1", timestamp = 200L),
            log("d", LogOutcome.SUCCESS, ruleId = "r2", timestamp = 100L),
            // Appended later but older: scheduler's latestRunByRule uses max
            // timestamp, so presentation must not rely on list order.
            log("e", LogOutcome.ERROR, ruleId = "r1", timestamp = 50L),
        )
        assertEquals("c", SyncPresentation.latestLogForRule(logs, "r1")?.id)
        assertEquals("a", SyncPresentation.latestLogForRule(logs, "r2")?.id)
        assertEquals(null, SyncPresentation.latestLogForRule(logs, "r3"))
        // Ties prefer the later-appended entry.
        val tied = listOf(
            log("old-first", LogOutcome.ERROR, ruleId = "r1", timestamp = 100L),
            log("new-last", LogOutcome.SUCCESS, ruleId = "r1", timestamp = 100L),
        )
        assertEquals("new-last", SyncPresentation.latestLogForRule(tied, "r1")?.id)
    }

    @Test
    fun rulesNeedingReviewOnlyIncludesEnabledRulesWithNonCleanLatestRun() {
        val rules = listOf(
            rule("a", "A"), rule("b", "B"), rule("c", "C", enabled = false), rule("d", "D"),
        )
        val logs = listOf(
            log("1", LogOutcome.SUCCESS, "a"),
            log("2", LogOutcome.ERROR, "b"),
            log("3", LogOutcome.SUCCESS, "c"), // C disabled -> ignored
            // d has no log yet -> not "needs review"
        )
        assertEquals(listOf("b"), SyncPresentation.rulesNeedingReview(rules, logs).map { it.id })
    }

    @Test
    fun dashboardHeadlineCoversEveryState() {
        val r = rule("r1")
        assertEquals("Add a server to get started", SyncPresentation.dashboardHeadline(0, emptyList(), emptyList(), false))
        assertEquals("Add a folder to sync", SyncPresentation.dashboardHeadline(1, emptyList(), emptyList(), false))
        assertEquals("All folder rules are off", SyncPresentation.dashboardHeadline(1, listOf(r.copy(enabled = false)), emptyList(), false))
        assertEquals("Ready to sync", SyncPresentation.dashboardHeadline(1, listOf(r), emptyList(), false))
        assertEquals("Ready to sync", SyncPresentation.dashboardHeadline(1, listOf(r), listOf(log("1", LogOutcome.SUCCESS)), false))
        assertEquals("Needs review: 1 folder", SyncPresentation.dashboardHeadline(1, listOf(r), listOf(log("1", LogOutcome.ERROR)), false))
        assertEquals("Needs review: 2 folders", SyncPresentation.dashboardHeadline(
            1, listOf(r, rule("r2")), listOf(log("1", LogOutcome.ERROR), log("2", LogOutcome.CONFLICTS, "r2")), false,
        ))
        assertEquals("Syncing…", SyncPresentation.dashboardHeadline(1, listOf(r), emptyList(), true))
        // All-rules-off wins over busy.
        assertEquals(
            "All folder rules are off",
            SyncPresentation.dashboardHeadline(1, listOf(r.copy(enabled = false)), emptyList(), true),
        )
    }

    @Test
    fun relativeTimeFormatsRangesAndFutureTimestamps() {
        val now = 10 * 86_400_000L
        assertEquals("just now", SyncPresentation.relativeTime(now, now + 5_000))
        assertEquals("just now", SyncPresentation.relativeTime(now, now - 30_000))
        assertEquals("5 min ago", SyncPresentation.relativeTime(now, now - 5 * 60_000))
        assertEquals("2 h ago", SyncPresentation.relativeTime(now, now - 2 * 3_600_000))
        assertEquals("yesterday", SyncPresentation.relativeTime(now, now - 30 * 3_600_000))
        assertEquals("3 days ago", SyncPresentation.relativeTime(now, now - 3 * 86_400_000))
        // Use two mid-1970 timestamps so the formatted date stays in 1970 in
        // every timezone (epoch 0 is 1969 west of UTC).
        assertTrue(SyncPresentation.relativeTime(20_000_000_000L, 10_000_000_000L).contains("1970"))
    }

    @Test
    fun attentionLogsReturnsNewestNonCleanEntriesOnly() {
        val logs = listOf(
            log("1", LogOutcome.ERROR, "r1", title = "old error"),
            log("2", LogOutcome.SUCCESS, "r1", title = "ok"),
            log("3", LogOutcome.CONFLICTS, "r2", title = "conflict"),
            log("4", LogOutcome.SUCCESS, "r2", title = "ok 2"),
            log("5", LogOutcome.ERROR, "r1", title = "new error"),
        )
        assertEquals(listOf("5", "3", "1"), SyncPresentation.attentionLogs(logs).map { it.id })
        assertEquals(listOf("5", "3"), SyncPresentation.attentionLogs(logs, max = 2).map { it.id })
        assertEquals(emptyList<String>(), SyncPresentation.attentionLogs(emptyList()).map { it.id })
        val allClean = listOf(log("a", LogOutcome.SUCCESS), log("b", LogOutcome.SUCCESS))
        assertTrue(SyncPresentation.attentionLogs(allClean).isEmpty())
    }

    @Test
    fun groupLogsByDayOrdersNewestDayAndEntryFirstWithTodayYesterdayLabels() {
        val zone = ZoneId.of("Asia/Kolkata")
        // 2026-12-26 10:00 IST = 04:30 UTC.
        val now = 1_798_254_000_000L
        fun at(hoursFromNow: Long, id: String, outcome: String = LogOutcome.SUCCESS) =
            SyncLogEntry(
                id, now + hoursFromNow * 3_600_000L, "t", "m",
                outcome == LogOutcome.SUCCESS, outcome, "r1",
            )
        val logs = listOf(
            at(-30, "yesterday-1"), // 2026-12-25 04:00 IST
            at(-2, "today-early"),
            at(-25, "yesterday-2"), // 2026-12-25 09:00 IST
            at(-1, "today-late"),
        )
        val groups = SyncPresentation.groupLogsByDay(logs, now, zone, Locale.forLanguageTag("en-IN"))
        assertEquals(listOf("Today", "Yesterday"), groups.map { it.label })
        assertEquals(listOf("today-late", "today-early"), groups[0].logs.map { it.id })
        assertEquals(listOf("yesterday-2", "yesterday-1"), groups[1].logs.map { it.id })
        assertEquals("2026-12-26", groups[0].key)
        // A log three days ago gets a formatted date label, not Today/Yesterday.
        val older = listOf(at(-24 * 3, "older"))
        val olderGroups = SyncPresentation.groupLogsByDay(older, now, zone, Locale.forLanguageTag("en-IN"))
        assertEquals("23 Dec 2026", olderGroups.single().label)
        assertTrue(SyncPresentation.groupLogsByDay(emptyList(), now, zone).isEmpty())
    }

    @Test
    fun logCountsAndFiltersWorkTogether() {
        val logs = listOf(
            log("1", LogOutcome.SUCCESS, "r1", title = "Sync: Photos", message = "Uploaded 3"),
            log("2", LogOutcome.CONFLICTS, "r2", title = "Needs attention: Docs", message = "conflict a.pdf"),
            log("3", LogOutcome.ERROR, "r1", title = "Sync failed: Photos", message = "PUT 412"),
            log("4", LogOutcome.SUCCESS, "r2", title = "Sync: Docs", message = "ok"),
        )
        val counts = SyncPresentation.outcomeCounts(logs)
        assertEquals(4, counts.all)
        assertEquals(2, counts.success)
        assertEquals(1, counts.conflicts)
        assertEquals(1, counts.errors)
        assertEquals(2, counts.issues)
        assertEquals(0, counts.deferred)
        // Deferred runs count as an issue (non-clean) but not as failed.
        val withDeferred = logs + log("5", LogOutcome.DEFERRED, "r1", title = "Sync deferred", message = "battery")
        val c2 = SyncPresentation.outcomeCounts(withDeferred)
        assertEquals(1, c2.deferred)
        assertEquals(3, c2.issues)
        assertEquals(5, c2.all)
        assertEquals(
            listOf("2", "3", "5"),
            SyncPresentation.filterLogs(withDeferred, SyncPresentation.LogFilter.ISSUES, "").map { it.id },
        )

        assertEquals(listOf("2", "3"), SyncPresentation.filterLogs(logs, SyncPresentation.LogFilter.ISSUES, "").map { it.id })
        assertEquals(listOf("3"), SyncPresentation.filterLogs(logs, SyncPresentation.LogFilter.FAILED, "").map { it.id })
        assertEquals(listOf("2"), SyncPresentation.filterLogs(logs, SyncPresentation.LogFilter.CONFLICTS, "").map { it.id })
        assertEquals(listOf("1", "3"), SyncPresentation.filterLogs(logs, SyncPresentation.LogFilter.ALL, "photos").map { it.id })
        // Query combines with the chip filter; case-insensitive, matches title or message.
        assertEquals(listOf("3"), SyncPresentation.filterLogs(logs, SyncPresentation.LogFilter.ISSUES, "412").map { it.id })
        assertEquals(emptyList<String>(), SyncPresentation.filterLogs(logs, SyncPresentation.LogFilter.SUCCESS, "conflict").map { it.id })
        // A blank query matches everything.
        assertEquals(4, SyncPresentation.filterLogs(logs, SyncPresentation.LogFilter.ALL, "   ").size)
    }

    @Test
    fun formatBytesUsesReadableUnits() {
        assertEquals("unknown", SyncPresentation.formatBytes(-1))
        assertEquals("0 B", SyncPresentation.formatBytes(0))
        assertEquals("1023 B", SyncPresentation.formatBytes(1023))
        assertEquals("1.0 KiB", SyncPresentation.formatBytes(1024))
        assertEquals("1.5 KiB", SyncPresentation.formatBytes(1536))
        assertEquals("2.0 MiB", SyncPresentation.formatBytes(2L * 1024 * 1024))
        assertEquals("1.5 GiB", SyncPresentation.formatBytes(3L * 1024 * 1024 * 1024 / 2))
        assertEquals("120 KiB", SyncPresentation.formatBytes(120L * 1024))
    }

    private fun record(
        ruleId: String = "r1",
        path: String = "a.txt",
        localSize: Long = 100L,
        remoteSize: Long = 0L,
        tombstone: Boolean = false,
        localModified: Long = 0L,
        remoteModified: Long = 0L,
    ) = SyncedFileRecord(
        localUri = "content://tree/$path",
        ruleId = ruleId,
        relativePath = path,
        syncedAtEpochMs = 1L,
        direction = "UPLOAD",
        localSize = localSize,
        localModified = localModified,
        remoteSize = remoteSize,
        tombstone = tombstone,
        remoteModified = remoteModified,
    )

    @Test
    fun trackedTotalsCountsActiveRecordsOnlyAndUsesLocalSizeIncludingZero() {
        val records = listOf(
            record(ruleId = "r1", path = "a.jpg", localSize = 1000L),
            record(ruleId = "r1", path = "b.jpg", localSize = 500L),
            record(ruleId = "r1", path = "deleted.jpg", localSize = 9999L, tombstone = true),
            record(ruleId = "r2", path = "c.jpg", localSize = 700L),
            // Real 0-byte local file: known size 0, never fall back to remote.
            record(ruleId = "r1", path = "empty.jpg", localSize = 0L, remoteSize = 300L),
            // Unknown local size: unencrypted/no-rule audit falls back to remote bytes.
            record(ruleId = "r1", path = "unknown.jpg", localSize = -5L, remoteSize = 50L),
        )
        val r1 = SyncPresentation.trackedTotals(records, "r1")
        assertEquals(4, r1.files)
        assertEquals(1000L + 500L + 0L + 50L, r1.bytes)
        val all = SyncPresentation.trackedTotals(records)
        assertEquals(5, all.files)
        assertEquals(1000L + 500L + 700L + 0L + 50L, all.bytes)
        val none = SyncPresentation.trackedTotals(records, "missing")
        assertEquals(0, none.files)
        assertEquals(0L, none.bytes)
        assertEquals(SyncPresentation.TrackedTotals(0, 0L), SyncPresentation.trackedTotals(emptyList()))
    }

    @Test
    fun trackedTotalsAvoidsEncryptedCiphertextAndSkipsMetadataFilteredRecords() {
        val encryptedRule = rule("r1").copy(encryptionEnabled = true)
        val encryptedRecords = listOf(
            record(ruleId = "r1", path = "zero.jpg", localSize = 0L, remoteSize = 500L),
            record(ruleId = "r1", path = "unknown.jpg", localSize = -1L, remoteSize = 500L),
            record(ruleId = "r1", path = "plain.jpg", localSize = 123L, remoteSize = 999L),
        )
        val encrypted = SyncPresentation.trackedTotals(encryptedRecords, "r1", rules = listOf(encryptedRule))
        assertEquals(3, encrypted.files)
        // Zero-byte local is 0; unknown local on encrypted does not sum ciphertext.
        assertEquals(123L, encrypted.bytes)

        val plainRule = rule("r2")
        val plainRecords = listOf(
            record(ruleId = "r2", path = "zero.jpg", localSize = 0L, remoteSize = 300L),
            record(ruleId = "r2", path = "unknown.jpg", localSize = -1L, remoteSize = 300L),
        )
        val plain = SyncPresentation.trackedTotals(plainRecords, "r2", rules = listOf(plainRule))
        assertEquals(2, plain.files)
        assertEquals(300L, plain.bytes)

        // Records hidden by a rule's metadata bounds are inert and not counted.
        val filteredRule = rule("r3").copy(
            minFileSizeBytes = 1000L,
            modifiedAfterEpochMs = 100L,
        )
        val filteredRecords = listOf(
            record(
                ruleId = "r3", path = "hidden.jpg", localSize = 500L, remoteSize = 2000L,
                localModified = 200L, remoteModified = 200L,
            ),
            record(
                ruleId = "r3", path = "visible.jpg", localSize = 2000L, remoteSize = 2000L,
                localModified = 200L, remoteModified = 200L,
            ),
        )
        val filtered = SyncPresentation.trackedTotals(filteredRecords, "r3", rules = listOf(filteredRule))
        assertEquals(1, filtered.files)
        assertEquals(2000L, filtered.bytes)

        // Encrypted metadata bounds use local plaintext only; remote wire
        // size/time failing bounds must not hide or inflate the record.
        val encryptedFilteredRule = filteredRule.copy(id = "r4", encryptionEnabled = true)
        val encryptedFilteredRecords = listOf(
            record(
                ruleId = "r4", path = "visible.jpg", localSize = 2000L, remoteSize = 10L,
                localModified = 200L, remoteModified = 1L,
            ),
            record(
                ruleId = "r4", path = "hidden.jpg", localSize = 500L, remoteSize = 9999L,
                localModified = 200L, remoteModified = 9999L,
            ),
        )
        val encryptedFiltered = SyncPresentation.trackedTotals(
            encryptedFilteredRecords, "r4", rules = listOf(encryptedFilteredRule),
        )
        assertEquals(1, encryptedFiltered.files)
        assertEquals(2000L, encryptedFiltered.bytes)
    }

    @Test
    fun effectiveScheduleHoursUsesPerFolderOverrideWhenEnabled() {
        val globalOnly = rule().copy(perFolderConditions = false, scheduleHours = 12)
        assertEquals(6, SyncPresentation.effectiveScheduleHours(globalOnly, 6))
        val override = rule().copy(perFolderConditions = true, scheduleHours = 12)
        assertEquals(12, SyncPresentation.effectiveScheduleHours(override, 6))
        val manualOverride = rule().copy(perFolderConditions = true, scheduleHours = 0)
        assertEquals(0, SyncPresentation.effectiveScheduleHours(manualOverride, 24))
    }

    @Test
    fun workerIntervalHoursMatchesSchedulerMinimumOfGlobalAndEnabledPerFolderSchedules() {
        val settings = AppSettings(scheduleHours = 12)
        val disabledShort = rule("off").copy(
            enabled = false, perFolderConditions = true, scheduleHours = 1,
        )
        val manualPerFolder = rule("manual").copy(
            perFolderConditions = true, scheduleHours = 0,
        )
        assertEquals(
            12,
            SyncPresentation.workerIntervalHours(settings, listOf(disabledShort, manualPerFolder)),
        )
        val shortEnabled = rule("short").copy(
            perFolderConditions = true, scheduleHours = 2,
        )
        assertEquals(
            2,
            SyncPresentation.workerIntervalHours(settings, listOf(disabledShort, shortEnabled)),
        )
        // Global schedule 0 but a per-folder schedule still runs the worker.
        assertEquals(
            2,
            SyncPresentation.workerIntervalHours(AppSettings(scheduleHours = 0), listOf(shortEnabled)),
        )
        assertEquals(0, SyncPresentation.workerIntervalHours(AppSettings(scheduleHours = 0), emptyList()))
    }

    @Test
    fun latestActivityHelpersUseTimestampAndLaterIndexTieBreakConsistently() {
        val logs = listOf(
            log("first-older", LogOutcome.SUCCESS, ruleId = "r1", timestamp = 100L),
            log("second-newer", LogOutcome.ERROR, ruleId = "r2", timestamp = 300L),
            log("third-tie-older", LogOutcome.SUCCESS, ruleId = "r1", timestamp = 200L),
            log("fourth-tie-newer", LogOutcome.ERROR, ruleId = "r1", timestamp = 200L),
            log("fifth-oldest", LogOutcome.SUCCESS, ruleId = "r2", timestamp = 50L),
        )
        assertEquals("second-newer", SyncPresentation.latestLog(logs)?.id)
        assertEquals(
            "third-tie-older",
            SyncPresentation.latestLogWhere(logs) { it.outcome == LogOutcome.SUCCESS && it.ruleId == "r1" }?.id,
        )
        assertEquals("fourth-tie-newer", SyncPresentation.latestLogForRule(logs, "r1")?.id)
        assertEquals(
            listOf("second-newer", "fourth-tie-newer", "third-tie-older", "first-older", "fifth-oldest"),
            SyncPresentation.newestFirst(logs).map { it.id },
        )
        assertEquals(
            listOf("second-newer", "fourth-tie-newer"),
            SyncPresentation.latestLogs(logs, 2).map { it.id },
        )
        // Attention strip also orders by timestamp, not list order.
        val outOfOrder = listOf(
            log("old-error", LogOutcome.ERROR, timestamp = 10L),
            log("new-error", LogOutcome.ERROR, timestamp = 30L),
            log("mid-conflict", LogOutcome.CONFLICTS, timestamp = 20L),
        )
        assertEquals(
            listOf("new-error", "mid-conflict", "old-error"),
            SyncPresentation.attentionLogs(outOfOrder).map { it.id },
        )
        // A latest DEFERRED log still drives health/status to Deferred even
        // though scheduling ignores it.
        val deferredLatest = listOf(
            log("ok", LogOutcome.SUCCESS, ruleId = "r1", timestamp = 100L),
            log("def", LogOutcome.DEFERRED, ruleId = "r1", timestamp = 200L),
        )
        val health = SyncPresentation.healthLastRun(rule("r1"), deferredLatest, busy = false)
        assertEquals(SyncHealth.NEEDS_REVIEW, health.first)
        assertEquals("def", health.second?.id)
        assertEquals("Deferred", SyncPresentation.outcomeStatus(health.second?.outcome))
    }

    @Test
    fun nextRunExpectationCoversManualDisabledGlobalPerFolderNoLogDueAndFuture() {
        val now = 1_000L * 3_600_000L
        assertEquals(
            "Manual only" to null,
            SyncPresentation.nextRunExpectation(now, now - 1000, 0, true, perFolderConditions = true),
        )
        assertEquals(
            "Manual only" to null,
            SyncPresentation.nextRunExpectation(now, now - 1000, 0, true, perFolderConditions = false),
        )
        assertEquals(
            "Disabled" to null,
            SyncPresentation.nextRunExpectation(now, now - 1000, 4, false, perFolderConditions = true),
        )
        assertEquals(
            "Disabled" to null,
            SyncPresentation.nextRunExpectation(now, null, 0, false, perFolderConditions = false),
        )

        // Global/app-wide rules run on WorkManager's periodic timer, never
        // derived from this rule's last log (manual or scheduled).
        val globalLabel = "Background schedule (approx.) · about every 4 h"
        assertEquals(
            globalLabel to null,
            SyncPresentation.nextRunExpectation(now, null, 4, true, perFolderConditions = false),
        )
        assertEquals(
            globalLabel to null,
            SyncPresentation.nextRunExpectation(now, now - 1000, 4, true, perFolderConditions = false),
        )
        // Global rule wording reflects the effective worker interval (min of
        // global and per-folder schedules), not an overstated app schedule.
        assertEquals(
            "Background schedule (approx.) · about every 1 h" to null,
            SyncPresentation.nextRunExpectation(
                now, null, 12, true, perFolderConditions = false, backgroundIntervalHours = 1,
            ),
        )
        assertEquals(
            "Manual only" to null,
            SyncPresentation.nextRunExpectation(
                now, null, 0, true, perFolderConditions = false, backgroundIntervalHours = 0,
            ),
        )

        // Per-folder scheduled rules with no log are immediately eligible.
        assertEquals(
            "Eligible now (next background run)" to null,
            SyncPresentation.nextRunExpectation(now, null, 4, true, perFolderConditions = true),
        )

        val last = now - 2 * 3_600_000L
        val future = SyncPresentation.nextRunExpectation(now, last, 4, true, perFolderConditions = true)
        assertEquals("in about 2 h", future.first)
        assertEquals(last + 4 * 3_600_000L, future.second)

        val soon = SyncPresentation.nextRunExpectation(
            now, now - 30 * 60_000L, 1, true, perFolderConditions = true,
        )
        assertEquals("in about 30 min", soon.first)

        val days = SyncPresentation.nextRunExpectation(
            now, now - 1 * 3_600_000L, 50, true, perFolderConditions = true,
        )
        assertEquals("in about 2 days", days.first)

        val oneDay = SyncPresentation.nextRunExpectation(
            now, now - 3_600_000L, 25, true, perFolderConditions = true,
        )
        assertEquals("in about 1 day", oneDay.first)

        val due = SyncPresentation.nextRunExpectation(
            now, now - 4 * 3_600_000L, 4, true, perFolderConditions = true,
        )
        assertEquals("Due now (next background run)", due.first)
        assertEquals(now, due.second)

        val overdue = SyncPresentation.nextRunExpectation(
            now, now - 5 * 3_600_000L, 4, true, perFolderConditions = true,
        )
        assertEquals("Overdue — eligible at next background run", overdue.first)
        assertEquals(now - 3_600_000L, overdue.second)

        val far = SyncPresentation.nextRunExpectation(
            now, now - 1 * 3_600_000L, 24 * 10, true, perFolderConditions = true,
        )
        assertTrue(far.first.startsWith("around "))
        assertEquals(now - 3_600_000L + 24 * 10 * 3_600_000L, far.second)
    }

    @Test
    fun ruleHealthSummaryReportsLatestOutcomeStatusConflictsNextRunAndTrackedFiles() {
        val now = 1_000L * 3_600_000L
        val r = rule("r1", "Photos").copy(perFolderConditions = true, scheduleHours = 4)
        val records = listOf(
            record(ruleId = "r1", path = "a.jpg", localSize = 1024L),
            record(ruleId = "r1", path = "b.jpg", localSize = 2048L),
            record(ruleId = "r1", path = "gone.jpg", tombstone = true),
            record(ruleId = "r2", path = "other.jpg", localSize = 9999L),
        )
        val errorLog = SyncLogEntry(
            id = "e", timestampEpochMs = now - 2 * 3_600_000L,
            title = "Sync failed", message = "PUT 412", success = false, outcome = LogOutcome.ERROR, ruleId = "r1",
        )
        val error = SyncPresentation.ruleHealthSummary(r, listOf(errorLog), records, false, now, 4)
        assertEquals(SyncHealth.NEEDS_REVIEW, error.health)
        assertEquals(now - 2 * 3_600_000L, error.lastRunAtEpochMs)
        assertEquals(LogOutcome.ERROR, error.lastOutcome)
        assertEquals("Error", error.statusLabel)
        assertEquals(0, error.conflictCount)
        assertEquals("in about 2 h", error.nextRunLabel)
        assertEquals(2, error.trackedFiles)
        assertEquals(3072L, error.trackedBytes)

        val conflictLog = SyncLogEntry(
            id = "c", timestampEpochMs = now - 5 * 3_600_000L,
            title = "Conflicts", message = "2 conflicts", success = false, outcome = LogOutcome.CONFLICTS,
            ruleId = "r1", conflicts = listOf(ConflictInfo("a.jpg", 1, 2), ConflictInfo("b.jpg", 3, 4)),
        )
        val conflict = SyncPresentation.ruleHealthSummary(r, listOf(conflictLog), records, false, now, 4)
        assertEquals("Conflict", conflict.statusLabel)
        assertEquals(2, conflict.conflictCount)
        assertEquals("Overdue — eligible at next background run", conflict.nextRunLabel)
        assertEquals(now - 5 * 3_600_000L + 4 * 3_600_000L, conflict.nextRunAtEpochMs)

        val deferredLog = SyncLogEntry(
            id = "d", timestampEpochMs = now - 3_600_000L,
            title = "Deferred", message = "Battery 12%", success = false, outcome = LogOutcome.DEFERRED, ruleId = "r1",
        )
        val deferred = SyncPresentation.ruleHealthSummary(r, listOf(errorLog, deferredLog), records, false, now, 4)
        assertEquals("Deferred", deferred.statusLabel)
        assertEquals("in about 3 h", deferred.nextRunLabel)

        val successLog = SyncLogEntry(
            id = "s", timestampEpochMs = now - 3_600_000L,
            title = "OK", message = "ok", success = true, outcome = LogOutcome.SUCCESS, ruleId = "r1",
        )
        val clean = SyncPresentation.ruleHealthSummary(r, listOf(errorLog, successLog), records, false, now, 4)
        assertEquals(SyncHealth.CLEAN, clean.health)
        assertEquals("Clean", clean.statusLabel)

        val busy = SyncPresentation.ruleHealthSummary(r, listOf(successLog), records, true, now, 4)
        assertEquals(SyncHealth.SYNCING, busy.health)

        // Manual schedule, no logs, disabled.
        val manual = SyncPresentation.ruleHealthSummary(rule("r1"), emptyList(), emptyList(), false, now, 0)
        assertEquals(SyncHealth.NO_RUN, manual.health)
        assertEquals("No runs", manual.statusLabel)
        assertEquals("Manual only", manual.nextRunLabel)
        assertNull(manual.lastRunAtEpochMs)
        assertEquals(0, manual.trackedFiles)
        assertEquals(0L, manual.trackedBytes)

        val disabledRule = rule("r1", enabled = false).copy(scheduleHours = 4)
        val disabled = SyncPresentation.ruleHealthSummary(disabledRule, listOf(successLog), records, false, now, 4)
        assertEquals(SyncHealth.DISABLED, disabled.health)
        assertEquals("Disabled", disabled.nextRunLabel)
        assertNull(disabled.nextRunAtEpochMs)
        assertEquals(2, disabled.trackedFiles)

        // Global rule next run is the periodic schedule, not derived from its log.
        val globalRule = rule("r1", enabled = true).copy(perFolderConditions = false, scheduleHours = 0)
        val global = SyncPresentation.ruleHealthSummary(
            globalRule, listOf(successLog), records, false, now, 6,
        )
        assertEquals("Background schedule (approx.) · about every 6 h", global.nextRunLabel)
        assertNull(global.nextRunAtEpochMs)

        // Global rule on a 12h app schedule with a 1h per-folder sibling uses
        // the effective worker cadence (1h), not the overstated 12h.
        val globalMin = SyncPresentation.ruleHealthSummary(
            globalRule, listOf(successLog), records, false, now, 12, workerIntervalHours = 1,
        )
        assertEquals("Background schedule (approx.) · about every 1 h", globalMin.nextRunLabel)
        assertNull(globalMin.nextRunAtEpochMs)

        // Per-folder rule with no log is immediately eligible, not "after first run".
        val noLogScheduled = rule("r1").copy(perFolderConditions = true, scheduleHours = 4)
        val noLog = SyncPresentation.ruleHealthSummary(noLogScheduled, emptyList(), emptyList(), false, now, 4)
        assertEquals("Eligible now (next background run)", noLog.nextRunLabel)
        assertNull(noLog.nextRunAtEpochMs)

        // Logs for other rules never leak into this rule's status.
        val otherOnly = SyncPresentation.ruleHealthSummary(
            rule("r1"), listOf(log("x", LogOutcome.ERROR, ruleId = "r2")), records, false, now, 4,
        )
        assertEquals("No runs", otherOnly.statusLabel)
    }
}
