package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.ConflictInfo
import com.webdavsync.data.FolderRule
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.data.ScheduleSpec
import com.webdavsync.data.SyncMode
import com.webdavsync.data.TimeWindow
import com.webdavsync.sync.RuleConditions
import com.webdavsync.ui.ScheduleFormUi
import com.webdavsync.ui.SecurityUi
import com.webdavsync.ui.SyncCollectionUi
import com.webdavsync.ui.SyncHealth
import com.webdavsync.ui.SyncPresentation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
    fun syncCollectionOptInLeavesHealthAndSummariesUnchangedButAddsChipAndInspectorOnlyWhenEnabled() {
        val nowMs = 10_000_000L
        val settings = AppSettings(scheduleHours = 1)
        val logs = listOf(log("1", LogOutcome.SUCCESS, "r1", timestamp = nowMs - 60_000L))
        val off = rule("r1")
        val on = off.copy(useSyncCollection = true)

        assertEquals(
            SyncPresentation.health(off, logs.single(), busy = false),
            SyncPresentation.health(on, logs.single(), busy = false),
        )
        assertEquals(
            SyncPresentation.health(off, null, busy = true),
            SyncPresentation.health(on, null, busy = true),
        )
        val offSummary = SyncPresentation.ruleHealthSummary(
            rule = off,
            logs = logs,
            syncedFiles = emptyList(),
            busy = false,
            nowMs = nowMs,
            settings = settings,
        )
        val onSummary = SyncPresentation.ruleHealthSummary(
            rule = on,
            logs = logs,
            syncedFiles = emptyList(),
            busy = false,
            nowMs = nowMs,
            settings = settings,
        )
        assertEquals(offSummary, onSummary)
        assertEquals(
            SyncPresentation.whyDidntRun(off, offSummary, logs.single()),
            SyncPresentation.whyDidntRun(on, onSummary, logs.single()),
        )
        assertNull(SyncPresentation.whyDidntRun(on, onSummary, logs.single()))

        // The general presentation helpers ignore the opt-in, but the rule
        // card chip and inspector row are intentionally added only when on.
        assertNull(SyncCollectionUi.chipLabel(off.useSyncCollection))
        assertNotNull(SyncCollectionUi.chipLabel(on.useSyncCollection))
        val offInspector = SyncCollectionUi.inspectorLabel(off.useSyncCollection)
        val onInspector = SyncCollectionUi.inspectorLabel(on.useSyncCollection)
        assertFalse(offInspector.contains("sync-collection"))
        assertTrue(offInspector.contains("Off (full folder listings)"))
        assertTrue(onInspector.contains("On (sync-collection"))
        assertTrue(onInspector.contains("experimental"))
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

    private val utc = java.time.ZoneOffset.UTC
    private val locale = Locale.US
    private fun at(year: Int = 2026, month: Int = 1, day: Int = 5, hour: Int = 10, minute: Int = 0): Long =
        java.time.ZonedDateTime.of(year, month, day, hour, minute, 0, 0, utc).toInstant().toEpochMilli()

    @Test
    fun latestActualRunForRuleIgnoresDeferredFutureAndUsesTimestampTieBreak() {
        val now = at()
        val logs = listOf(
            log("ok", LogOutcome.SUCCESS, "r1", timestamp = now - 60_000L),
            log("deferred", LogOutcome.DEFERRED, "r1", timestamp = now - 10_000L),
            log("future", LogOutcome.SUCCESS, "r1", timestamp = now + 60_000L),
            log("other", LogOutcome.ERROR, "r2", timestamp = now - 5_000L),
        )
        assertEquals("ok", SyncPresentation.latestActualRunForRule(logs, "r1", now)?.id)
        // Latest status still includes DECEIVED/future entries for display.
        assertEquals("future", SyncPresentation.latestLogForRule(logs, "r1")?.id)
        val tied = listOf(
            log("first", LogOutcome.SUCCESS, "r1", timestamp = now - 1_000L),
            log("second", LogOutcome.ERROR, "r1", timestamp = now - 1_000L),
        )
        assertEquals("second", SyncPresentation.latestActualRunForRule(tied, "r1", now)?.id)
        assertNull(SyncPresentation.latestActualRunForRule(logs, "missing", now))
    }

    @Test
    fun nextRunExpectationCoversDisabledManualLegacyAndFlexibleSpecsWithExplicitZone() {
        val now = at()
        assertEquals(
            "Disabled" to null,
            SyncPresentation.nextRunExpectation(now, now - 1000, 4, false, null, zone = utc, locale = locale),
        )
        assertEquals(
            "Manual only" to null,
            SyncPresentation.nextRunExpectation(now, now - 1000, 0, true, null, zone = utc, locale = locale),
        )
        // Legacy no-log scheduled rule is eligible now (never "after first run").
        assertEquals(
            "Eligible now (next background run)" to null,
            SyncPresentation.nextRunExpectation(now, null, 4, true, null, zone = utc, locale = locale),
        )
        // Future timestamps are ignored (clock rollback/corrupt logs).
        assertEquals(
            "Eligible now (next background run)" to null,
            SyncPresentation.nextRunExpectation(now, now + 60_000L, 4, true, null, zone = utc, locale = locale),
        )
        val last = now - 2 * 3_600_000L
        val future = SyncPresentation.nextRunExpectation(now, last, 4, true, null, zone = utc, locale = locale)
        assertEquals("in about 2 h (approx. 12:00)", future.first)
        assertEquals(last + 4 * 3_600_000L, future.second)

        val due = SyncPresentation.nextRunExpectation(
            now, now - 4 * 3_600_000L, 4, true, null, zone = utc, locale = locale,
        )
        assertEquals("Due now (next background run)", due.first)
        assertEquals(now, due.second)
        val overdue = SyncPresentation.nextRunExpectation(
            now, now - 5 * 3_600_000L, 4, true, null, zone = utc, locale = locale,
        )
        assertEquals("Overdue — eligible at next background run", overdue.first)
        assertEquals(now - 3_600_000L, overdue.second)

        // Interval spec: never run is eligible now; 5 min after a run waits 10 min.
        val intervalSpec = ScheduleSpec(intervalMinutes = 15)
        assertEquals(
            "Eligible now (next background run)" to null,
            SyncPresentation.nextRunExpectation(now, null, 0, true, intervalSpec, zone = utc, locale = locale),
        )
        val notDue = SyncPresentation.nextRunExpectation(
            now, now - 5 * 60_000L, 0, true, intervalSpec, zone = utc, locale = locale,
        )
        assertEquals("in about 10 min (approx. 10:10)", notDue.first)
        assertEquals(now + 10 * 60_000L, notDue.second)

        // Calendar window spec: preview jumps to the next allowed window.
        val windowSpec = ScheduleSpec(windows = listOf(TimeWindow(9 * 60, 10 * 60)))
        val outside = SyncPresentation.nextRunExpectation(
            now + 30 * 60_000L, null, 0, true, windowSpec, zone = utc, locale = locale,
        )
        assertEquals("in about 22 h (approx. 09:00)", outside.first)
        assertEquals(at(day = 6, hour = 9), outside.second)

        // Cron preview uses backend nextRun in the supplied zone.
        val cronSpec = ScheduleSpec(cron = "0 9 * * *")
        val cron = SyncPresentation.nextRunExpectation(
            now, null, 0, true, cronSpec, zone = utc, locale = locale,
        )
        // Never-run cron at 10:00 with today's 09:00 occurrence passed is due now.
        assertEquals("Eligible now (next background run)", cron.first)
        val cronNotDue = SyncPresentation.nextRunExpectation(
            at(hour = 8), null, 0, true, cronSpec, zone = utc, locale = locale,
        )
        assertEquals("in about 1 h (approx. 09:00)", cronNotDue.first)
        assertEquals(at(hour = 9), cronNotDue.second)

        // Invalid spec never silently previews a run.
        val invalid = SyncPresentation.nextRunExpectation(
            now, null, 0, true, ScheduleSpec(cron = "not a cron"), zone = utc, locale = locale,
        )
        assertTrue(invalid.first.startsWith("Invalid schedule:"))
        assertNull(invalid.second)
    }

    @Test
    fun ruleHealthSummaryReportsLatestOutcomeStatusConflictsNextRunAndTrackedFiles() {
        val now = at()
        val settings = AppSettings()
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
        val error = SyncPresentation.ruleHealthSummary(
            r, listOf(errorLog), records, false, now, settings, zone = utc, locale = locale,
        )
        assertEquals(SyncHealth.NEEDS_REVIEW, error.health)
        assertEquals(now - 2 * 3_600_000L, error.lastRunAtEpochMs)
        assertEquals(now - 2 * 3_600_000L, error.lastActualRunAtEpochMs)
        assertEquals(LogOutcome.ERROR, error.lastOutcome)
        assertEquals("Error", error.statusLabel)
        assertEquals(0, error.conflictCount)
        assertEquals("in about 2 h (approx. 12:00)", error.nextRunLabel)
        assertEquals(r.priority, 0)
        assertEquals("Every 4 h", error.scheduleSummary)
        assertEquals(2, error.trackedFiles)
        assertEquals(3072L, error.trackedBytes)

        val conflictLog = SyncLogEntry(
            id = "c", timestampEpochMs = now - 5 * 3_600_000L,
            title = "Conflicts", message = "2 conflicts", success = false, outcome = LogOutcome.CONFLICTS,
            ruleId = "r1", conflicts = listOf(ConflictInfo("a.jpg", 1, 2), ConflictInfo("b.jpg", 3, 4)),
        )
        val conflict = SyncPresentation.ruleHealthSummary(
            r, listOf(conflictLog), records, false, now, settings, zone = utc, locale = locale,
        )
        assertEquals("Conflict", conflict.statusLabel)
        assertEquals(2, conflict.conflictCount)
        assertEquals("Overdue — eligible at next background run", conflict.nextRunLabel)
        assertEquals(now - 5 * 3_600_000L + 4 * 3_600_000L, conflict.nextRunAtEpochMs)

        // Latest status shows Deferred, but cadence ignores DEFERRED entries
        // and stays anchored to the actual error run.
        val deferredLog = SyncLogEntry(
            id = "d", timestampEpochMs = now - 3_600_000L,
            title = "Deferred", message = "Battery 12%", success = false, outcome = LogOutcome.DEFERRED, ruleId = "r1",
        )
        val deferred = SyncPresentation.ruleHealthSummary(
            r, listOf(errorLog, deferredLog), records, false, now, settings, zone = utc, locale = locale,
        )
        assertEquals("Deferred", deferred.statusLabel)
        assertEquals(deferredLog.timestampEpochMs, deferred.lastRunAtEpochMs)
        assertEquals(errorLog.timestampEpochMs, deferred.lastActualRunAtEpochMs)
        assertEquals("in about 2 h (approx. 12:00)", deferred.nextRunLabel)

        val successLog = SyncLogEntry(
            id = "s", timestampEpochMs = now - 3_600_000L,
            title = "OK", message = "ok", success = true, outcome = LogOutcome.SUCCESS, ruleId = "r1",
        )
        val clean = SyncPresentation.ruleHealthSummary(
            r, listOf(errorLog, successLog), records, false, now, settings, zone = utc, locale = locale,
        )
        assertEquals(SyncHealth.CLEAN, clean.health)
        assertEquals("Clean", clean.statusLabel)

        val busy = SyncPresentation.ruleHealthSummary(
            r, listOf(successLog), records, true, now, settings, zone = utc, locale = locale,
        )
        assertEquals(SyncHealth.SYNCING, busy.health)

        // Manual schedule, no logs, disabled.
        val manual = SyncPresentation.ruleHealthSummary(
            rule("r1"), emptyList(), emptyList(), false, now, settings, zone = utc, locale = locale,
        )
        assertEquals(SyncHealth.NO_RUN, manual.health)
        assertEquals("No runs", manual.statusLabel)
        assertEquals("Manual only", manual.nextRunLabel)
        assertEquals(RuleConditions.Status.MANUAL_ONLY, manual.scheduleStatus)
        assertEquals("manual sync only", manual.scheduleReason)
        assertNull(manual.lastRunAtEpochMs)
        assertNull(manual.lastActualRunAtEpochMs)
        assertEquals(0, manual.trackedFiles)
        assertEquals(0L, manual.trackedBytes)

        val disabledRule = rule("r1", enabled = false).copy(scheduleHours = 4)
        val disabled = SyncPresentation.ruleHealthSummary(
            disabledRule, listOf(successLog), records, false, now, settings, zone = utc, locale = locale,
        )
        assertEquals(SyncHealth.DISABLED, disabled.health)
        assertEquals("Disabled", disabled.nextRunLabel)
        assertNull(disabled.nextRunAtEpochMs)
        assertEquals(2, disabled.trackedFiles)

        // Logs for other rules never leak into this rule's status.
        val otherOnly = SyncPresentation.ruleHealthSummary(
            rule("r1"), listOf(log("x", LogOutcome.ERROR, ruleId = "r2")), records, false, now, settings,
            zone = utc, locale = locale,
        )
        assertEquals("No runs", otherOnly.statusLabel)
    }

    @Test
    fun futureActualLogsAreIgnoredForCadence() {
        val now = at()
        val settings = AppSettings(scheduleHours = 6)
        val globalRule = rule("r1").copy(perFolderConditions = false)
        val logs = listOf(
            log("future", LogOutcome.SUCCESS, "r1", timestamp = now + 7 * 86_400_000L),
        )
        val summary = SyncPresentation.ruleHealthSummary(
            globalRule, logs, emptyList(), false, now, settings, zone = utc, locale = locale,
        )
        // Future timestamp is not a valid actual run; legacy global rule with
        // schedule 6h and no prior actual run is eligible now.
        assertNull(summary.lastActualRunAtEpochMs)
        assertEquals("Eligible now (next background run)", summary.nextRunLabel)
        assertEquals("Clean", summary.statusLabel)
        assertEquals(RuleConditions.Status.ELIGIBLE, summary.scheduleStatus)
    }

    @Test
    fun invalidEffectiveScheduleFlagsNeedsReviewAndReportsError() {
        val now = at()
        val spec = ScheduleSpec(cron = "not a cron")
        val settings = AppSettings(scheduleSpec = spec)
        val globalRule = rule("r1").copy(perFolderConditions = false)
        val success = log("s", LogOutcome.SUCCESS, "r1", timestamp = now - 60_000L)
        val summary = SyncPresentation.ruleHealthSummary(
            globalRule, listOf(success), emptyList(), false, now, settings, zone = utc, locale = locale,
        )
        assertEquals(SyncHealth.NEEDS_REVIEW, summary.health)
        // Latest log status is still shown separately from schedule validity.
        assertEquals("Clean", summary.statusLabel)
        assertTrue(summary.nextRunLabel.startsWith("Invalid schedule:"))
        assertNull(summary.nextRunAtEpochMs)
        assertTrue(summary.scheduleError!!.isNotEmpty())
        assertEquals(RuleConditions.Status.INVALID_SCHEDULE, summary.scheduleStatus)
        assertTrue(summary.scheduleReason!!.startsWith("invalid schedule:"))
        assertEquals(
            listOf("r1"),
            SyncPresentation.rulesNeedingReview(listOf(globalRule), listOf(success), settings).map { it.id },
        )
        assertEquals(
            "Needs review: 1 folder",
            SyncPresentation.dashboardHeadline(1, listOf(globalRule), listOf(success), false, settings),
        )
        // Disabled invalid schedule is disabled, not needs review.
        val disabled = SyncPresentation.ruleHealthSummary(
            globalRule.copy(enabled = false), emptyList(), emptyList(), false, now, settings,
            zone = utc, locale = locale,
        )
        assertEquals(SyncHealth.DISABLED, disabled.health)
        assertTrue(disabled.scheduleError!!.isNotEmpty())
        assertEquals(
            emptyList<String>(),
            SyncPresentation.rulesNeedingReview(listOf(globalRule.copy(enabled = false)), emptyList(), settings)
                .map { it.id },
        )
    }

    @Test
    fun effectiveScopeUsesGlobalSettingsForGlobalRulesAndSpecOverridesLegacy() {
        val now = at()
        val globalSpec = ScheduleSpec(intervalMinutes = 60, weekdays = setOf(1, 3, 5), windows = listOf(TimeWindow(8 * 60, 12 * 60)))
        val settings = AppSettings(scheduleHours = 6, scheduleSpec = globalSpec)
        val globalRule = rule("r1").copy(perFolderConditions = false)

        // Global rule with global spec: 30 min since last actual run -> 30 min remain.
        val last = now - 30 * 60_000L
        val summary = SyncPresentation.ruleHealthSummary(
            globalRule,
            listOf(log("ok", LogOutcome.SUCCESS, "r1", timestamp = last)),
            emptyList(), false, now, settings,
            workerTickMinutes = SyncPresentation.workerTickMinutes(settings, listOf(globalRule)),
            zone = utc, locale = locale,
        )
        assertEquals("App schedule: Every 1 h · Mon, Wed, Fri · 08:00–12:00", summary.scheduleSummary)
        assertEquals("in about 30 min (approx. 10:30)", summary.nextRunLabel)
        assertEquals(last + 60 * 60_000L, summary.nextRunAtEpochMs)
        // Calendar restriction ticks every 15 minutes.
        assertEquals(15, summary.workerTickMinutes)

        // Per-folder override spec wins over global settings.
        val ownSpec = ScheduleSpec(cron = "0 9 * * *")
        val overrideRule = rule("r2").copy(perFolderConditions = true, scheduleHours = 0, scheduleSpec = ownSpec, priority = 5)
        val overrideSummary = SyncPresentation.ruleHealthSummary(
            overrideRule, emptyList(), emptyList(), false, now, settings,
            workerTickMinutes = SyncPresentation.workerTickMinutes(settings, listOf(globalRule, overrideRule)),
            zone = utc, locale = locale,
        )
        assertEquals("Cron 0 9 * * * · Priority 5", overrideSummary.scheduleSummary)
        assertEquals("Eligible now (next background run)", overrideSummary.nextRunLabel)
        assertEquals(15, overrideSummary.workerTickMinutes)

        // Global legacy settings without spec apply to global rules too.
        val legacySettings = AppSettings(scheduleHours = 6, scheduleSpec = null)
        val legacy = SyncPresentation.ruleHealthSummary(
            globalRule,
            listOf(log("ok", LogOutcome.SUCCESS, "r1", timestamp = now - 3_600_000L)),
            emptyList(), false, now, legacySettings,
            zone = utc, locale = locale,
        )
        assertEquals("App schedule: Every 6 h", legacy.scheduleSummary)
        assertEquals("in about 5 h (approx. 15:00)", legacy.nextRunLabel)
        assertEquals(now - 3_600_000L + 6 * 3_600_000L, legacy.nextRunAtEpochMs)
        assertEquals(360, legacy.workerTickMinutes)
    }

    @Test
    fun scheduleStatusReasonCoversManualWindowWeekdayAndEligible() {
        val now = at() // Monday 10:00 UTC
        val settings = AppSettings()
        val outsideRule = rule("r1").copy(
            perFolderConditions = true,
            scheduleSpec = ScheduleSpec(windows = listOf(TimeWindow(9 * 60, 10 * 60))),
        )
        // 10:00 is the exclusive end -> outside window.
        val summary = SyncPresentation.ruleHealthSummary(
            outsideRule, emptyList(), emptyList(), false, now, settings, zone = utc, locale = locale,
        )
        assertEquals(RuleConditions.Status.SCHEDULE_WINDOW, summary.scheduleStatus)
        assertEquals("outside schedule window", summary.scheduleReason)
        assertEquals(SyncHealth.NO_RUN, summary.health)
        assertEquals("in about 23 h (approx. 09:00)", summary.nextRunLabel)

        val tuesdayOnly = rule("r2").copy(
            perFolderConditions = true,
            scheduleSpec = ScheduleSpec(weekdays = setOf(2)),
        )
        val weekdaySummary = SyncPresentation.ruleHealthSummary(
            tuesdayOnly, emptyList(), emptyList(), false, now, settings, zone = utc, locale = locale,
        )
        assertEquals(RuleConditions.Status.SCHEDULE_WEEKDAY, weekdaySummary.scheduleStatus)
        assertEquals("waiting for allowed weekday", weekdaySummary.scheduleReason)

        val eligibleSpec = ScheduleSpec(intervalMinutes = 15)
        val eligibleRule = rule("r3").copy(perFolderConditions = true, scheduleSpec = eligibleSpec)
        val eligible = SyncPresentation.ruleHealthSummary(
            eligibleRule, emptyList(), emptyList(), false, now, settings, zone = utc, locale = locale,
        )
        assertEquals(RuleConditions.Status.ELIGIBLE, eligible.scheduleStatus)
        assertNull(eligible.scheduleReason)
        assertEquals("Eligible now (next background run)", eligible.nextRunLabel)
    }

    @Test
    fun cronPlusWindowPreviewAndHealthUseNextActualCronOccurrence() {
        val now = at(hour = 10, minute = 30)
        val spec = ScheduleSpec(
            cron = "30 9 * * *",
            windows = listOf(TimeWindow(9 * 60, 10 * 60)),
        )
        val last = at(day = 4, hour = 9, minute = 30)
        val settings = AppSettings(scheduleSpec = spec)
        val globalRule = rule("r1").copy(perFolderConditions = false)
        val summary = SyncPresentation.ruleHealthSummary(
            globalRule,
            listOf(log("last", LogOutcome.SUCCESS, "r1", timestamp = last)),
            emptyList(),
            false,
            now,
            settings,
            zone = utc,
            locale = locale,
        )
        assertEquals(RuleConditions.Status.SCHEDULE_WINDOW, summary.scheduleStatus)
        assertEquals("outside schedule window", summary.scheduleReason)
        val expectedNext = at(day = 6, hour = 9, minute = 30)
        assertEquals("in about 23 h (approx. 09:30)", summary.nextRunLabel)
        assertEquals(expectedNext, summary.nextRunAtEpochMs)

        val direct = SyncPresentation.nextRunExpectation(
            nowMs = now,
            lastActualRunMs = last,
            scheduleHours = 0,
            enabled = true,
            scheduleSpec = spec,
            zone = utc,
            locale = locale,
        )
        assertEquals(summary.nextRunLabel to summary.nextRunAtEpochMs, direct)
        // Preview helper produces the same next instant.
        assertEquals(
            listOf(expectedNext, at(day = 7, hour = 9, minute = 30)),
            ScheduleFormUi.previewRuns(spec, now, utc, lastActualRunMs = last, count = 2),
        )
    }

    @Test
    fun whyDidntRunHelperHidesHealthyWaitingAndHandlesBlankDeferredFallback() {
        val now = at()
        val settings = AppSettings()
        // Healthy rule merely waiting for its next cron occurrence -> no noisy action.
        val cronRule = rule("r1").copy(
            perFolderConditions = true,
            scheduleSpec = ScheduleSpec(cron = "0 12 * * *"),
        )
        val cronSummary = SyncPresentation.ruleHealthSummary(
            cronRule, emptyList(), emptyList(), false, at(hour = 11), settings, zone = utc, locale = locale,
        )
        assertEquals(RuleConditions.Status.NOT_DUE, cronSummary.scheduleStatus)
        assertNull(SyncPresentation.whyDidntRun(cronRule, cronSummary, null))

        // Eligible healthy rule -> no action.
        val eligibleRule = rule("r1").copy(
            perFolderConditions = true,
            scheduleSpec = ScheduleSpec(intervalMinutes = 15),
        )
        val eligibleSummary = SyncPresentation.ruleHealthSummary(
            eligibleRule, emptyList(), emptyList(), false, now, settings, zone = utc, locale = locale,
        )
        assertEquals(RuleConditions.Status.ELIGIBLE, eligibleSummary.scheduleStatus)
        assertNull(SyncPresentation.whyDidntRun(eligibleRule, eligibleSummary, null))

        // Disabled rule -> explicit disabled reason.
        val disabled = SyncPresentation.whyDidntRun(
            cronRule.copy(enabled = false),
            cronSummary,
            null,
        )!!
        assertFalse(disabled.scheduleOnly)
        assertEquals("rule is disabled", disabled.message)

        // Window-blocked schedule is labelled schedule-only (neutral snapshot).
        val windowRule = rule("r1").copy(
            perFolderConditions = true,
            scheduleSpec = ScheduleSpec(windows = listOf(TimeWindow(9 * 60, 10 * 60))),
        )
        val windowSummary = SyncPresentation.ruleHealthSummary(
            windowRule, emptyList(), emptyList(), false, now, settings, zone = utc, locale = locale,
        )
        val window = SyncPresentation.whyDidntRun(windowRule, windowSummary, null)!!
        assertTrue(window.scheduleOnly)
        assertTrue(window.message.startsWith("schedule only: outside schedule window"))
        assertTrue(window.message.contains("device conditions not evaluated"))

        // Invalid schedule is surfaced as invalid, not merely schedule-only waiting.
        val invalidRule = rule("r1").copy(
            perFolderConditions = true,
            scheduleSpec = ScheduleSpec(cron = "bad"),
        )
        val invalidSummary = SyncPresentation.ruleHealthSummary(
            invalidRule, emptyList(), emptyList(), false, now, settings, zone = utc, locale = locale,
        )
        val invalid = SyncPresentation.whyDidntRun(invalidRule, invalidSummary, null)!!
        assertFalse(invalid.scheduleOnly)
        assertTrue(invalid.message.startsWith("invalid schedule:"))

        // Deferred log: first non-blank line wins; empty/blank first lines use a non-blank fallback.
        val deferredWithMessage = log(
            "d1", LogOutcome.DEFERRED, "r1", message = "\n  \nScheduled sync postponed: battery\nretry",
        )
        val deferred = SyncPresentation.whyDidntRun(cronRule, cronSummary, deferredWithMessage)!!
        assertFalse(deferred.scheduleOnly)
        assertEquals("Scheduled sync postponed: battery", deferred.message)
        val deferredBlank = log("d2", LogOutcome.DEFERRED, "r1", message = "  \n \t\n")
        val blank = SyncPresentation.whyDidntRun(cronRule, cronSummary, deferredBlank)!!
        assertTrue(blank.message.isNotBlank())
        assertTrue(blank.message.contains("deferred"))
        assertEquals("fallback", SyncPresentation.firstNonBlankLine("\n  fallback \nignored"))
        assertNull(SyncPresentation.firstNonBlankLine(" \n\t "))

        // Error log also gives a non-blank reason.
        val errorLog = log("e1", LogOutcome.ERROR, "r1", message = "\nPUT 412 Failed")
        val error = SyncPresentation.whyDidntRun(cronRule, cronSummary, errorLog)!!
        assertFalse(error.scheduleOnly)
        assertEquals("last run failed: PUT 412 Failed", error.message)
    }

    @Test
    fun inspectorScheduleCheckLabelsScheduleOnlyAndUsesRuntimeSnapshotWhenPresent() {
        val now = at()
        val settings = AppSettings()
        val windowRule = rule("r1").copy(
            perFolderConditions = true,
            scheduleSpec = ScheduleSpec(windows = listOf(TimeWindow(9 * 60, 10 * 60))),
        )
        val windowSummary = SyncPresentation.ruleHealthSummary(
            windowRule, emptyList(), emptyList(), false, now, settings, zone = utc, locale = locale,
        )
        val scheduleOnly = SyncPresentation.inspectorScheduleCheck(windowRule, windowSummary, null)
        assertTrue(scheduleOnly.startsWith("Schedule-only check: outside schedule window"))
        assertTrue(scheduleOnly.contains("runtime network/battery conditions not evaluated"))
        assertEquals(
            "Why didn't it run? (schedule only)",
            SyncPresentation.inspectorWhyNotRunLabel(null),
        )
        assertEquals(
            "Why didn't it run? (schedule only)",
            SyncPresentation.inspectorWhyNotRunLabel(log("ok", LogOutcome.SUCCESS, "r1")),
        )

        val eligibleRule = rule("r1").copy(
            perFolderConditions = true,
            scheduleSpec = ScheduleSpec(intervalMinutes = 15),
        )
        val eligibleSummary = SyncPresentation.ruleHealthSummary(
            eligibleRule, emptyList(), emptyList(), false, now, settings, zone = utc, locale = locale,
        )
        val eligibleCheck = SyncPresentation.inspectorScheduleCheck(eligibleRule, eligibleSummary, null)
        assertTrue(eligibleCheck.startsWith("Schedule-eligible now (schedule-only check"))
        assertTrue(eligibleCheck.contains("may still defer"))

        val deferredLog = log("d", LogOutcome.DEFERRED, "r1", message = "\nBattery 12%")
        val deferredCheck = SyncPresentation.inspectorScheduleCheck(windowRule, windowSummary, deferredLog)
        assertEquals("Last scheduled run was deferred: Battery 12%", deferredCheck)
        assertEquals(
            "Why didn't it run?",
            SyncPresentation.inspectorWhyNotRunLabel(deferredLog),
        )
        val blankDeferred = log("d2", LogOutcome.DEFERRED, "r1", message = "\n \n")
        val blankCheck = SyncPresentation.inspectorScheduleCheck(windowRule, windowSummary, blankDeferred)
        assertTrue(blankCheck.startsWith("Last scheduled run was deferred:"))
        assertTrue(blankCheck.contains("see Logs"))

        val invalidRule = rule("r1").copy(
            perFolderConditions = true,
            scheduleSpec = ScheduleSpec(cron = "bad"),
        )
        val invalidSummary = SyncPresentation.ruleHealthSummary(
            invalidRule, emptyList(), emptyList(), false, now, settings, zone = utc, locale = locale,
        )
        val invalidCheck = SyncPresentation.inspectorScheduleCheck(invalidRule, invalidSummary, null)
        assertTrue(invalidCheck.startsWith("Invalid schedule:"))
    }

    @Test
    fun manualOnlyRuleWordingClarifiesManualSyncWithoutScheduleOnlyOrDevicePhrase() {
        val now = at()
        val settings = AppSettings()
        val manualRule = rule("r1")
        val summary = SyncPresentation.ruleHealthSummary(
            manualRule, emptyList(), emptyList(), false, now, settings, zone = utc, locale = locale,
        )
        assertEquals(RuleConditions.Status.MANUAL_ONLY, summary.scheduleStatus)

        val why = SyncPresentation.whyDidntRun(manualRule, summary, null)!!
        assertFalse(why.scheduleOnly)
        assertTrue(why.message.startsWith("Manual sync only"))
        assertTrue(why.message.contains("Sync now"))
        assertFalse(why.message.contains("schedule only"))
        assertFalse(why.message.contains("device conditions not evaluated"))

        val check = SyncPresentation.inspectorScheduleCheck(manualRule, summary, null)
        assertTrue(check.startsWith("Manual sync only"))
        assertTrue(check.contains("Sync now"))
        assertFalse(check.contains("Schedule-only check"))
        assertFalse(check.contains("conditions not evaluated"))
        assertEquals(
            "Why didn't it run?",
            SyncPresentation.inspectorWhyNotRunLabel(null, RuleConditions.Status.MANUAL_ONLY),
        )
        // Default label stays schedule-only for non-manual waiting states.
        assertEquals(
            "Why didn't it run? (schedule only)",
            SyncPresentation.inspectorWhyNotRunLabel(null),
        )

        // Per-folder manual-only override also gets the clear manual wording.
        val perFolderManual = rule("r2").copy(perFolderConditions = true, scheduleHours = 0)
        val perFolderSummary = SyncPresentation.ruleHealthSummary(
            perFolderManual, emptyList(), emptyList(), false, now, AppSettings(scheduleHours = 6),
            zone = utc, locale = locale,
        )
        assertEquals(RuleConditions.Status.MANUAL_ONLY, perFolderSummary.scheduleStatus)
        assertTrue(
            SyncPresentation.whyDidntRun(perFolderManual, perFolderSummary, null)!!
                .message.startsWith("Manual sync only"),
        )
        assertTrue(
            SyncPresentation.inspectorScheduleCheck(perFolderManual, perFolderSummary, null)
                .startsWith("Manual sync only"),
        )
    }

    @Test
    fun firstNonBlankLineSkipsLeadingBlankLinesForLogSummaries() {
        assertEquals(
            "Uploaded 2 files",
            SyncPresentation.firstNonBlankLine("\n  \nUploaded 2 files\nmore detail"),
        )
        assertEquals(
            "Uploaded 2 files",
            SyncPresentation.firstNonBlankLine("\r\n\t\r\n  Uploaded 2 files  \r\nmore"),
        )
        assertEquals("", SyncPresentation.firstNonBlankLine(" \n\t\r\n").orEmpty())
        assertNull(SyncPresentation.firstNonBlankLine(null))
    }

    @Test
    fun groupLogsByDayCoversTimezoneMidnightAndFutureDateBranches() {
        val ist = ZoneId.of("Asia/Kolkata")
        // 2026-12-26 00:00:30 IST = 2026-12-25 18:30:30 UTC.
        val now = java.time.ZonedDateTime.of(2026, 12, 26, 0, 0, 30, 0, ist).toInstant().toEpochMilli()
        val logs = listOf(
            log("today", LogOutcome.SUCCESS, "r1", timestamp = now - 30_000L),
            log("yesterday", LogOutcome.SUCCESS, "r1", timestamp = now - 31_000L),
            log("future", LogOutcome.SUCCESS, "r1", timestamp = now + 2 * 86_400_000L),
            log("older", LogOutcome.ERROR, "r1", timestamp = now - 5 * 86_400_000L),
        )
        val groups = SyncPresentation.groupLogsByDay(
            logs, now, ist, Locale.forLanguageTag("en-IN"),
        )
        assertEquals(listOf("28 Dec 2026", "Today", "Yesterday", "21 Dec 2026"), groups.map { it.label })
        assertEquals(listOf("future"), groups[0].logs.map { it.id })
        assertEquals(listOf("today"), groups[1].logs.map { it.id })
        assertEquals(listOf("yesterday"), groups[2].logs.map { it.id })
        assertEquals(listOf("older"), groups[3].logs.map { it.id })
        // Same instant grouped in UTC falls on the prior calendar date.
        assertEquals("2026-12-26", groups[1].key)
        val utcGroups = SyncPresentation.groupLogsByDay(
            listOf(log("mid", LogOutcome.SUCCESS, "r1", timestamp = now)),
            now,
            java.time.ZoneOffset.UTC,
            Locale.US,
        )
        assertEquals("2026-12-25", utcGroups.single().key)
        assertEquals("Today", utcGroups.single().label)
    }

    @Test
    fun displayRedactionDefaultsToNoneAndSearchUsesRedactedText() {
        val rawLog = SyncLogEntry(
            id = "l1",
            timestampEpochMs = 10L,
            title = "Sync: Photos",
            message = "Uploaded docs/Report.pdf password=hunter2 for alice@example.com",
            success = true,
            outcome = LogOutcome.SUCCESS,
            ruleId = "r1",
        )
        val baseState = com.webdavsync.data.AppState(
            profiles = listOf(
                com.webdavsync.data.ServerProfile(
                    "p1", "Home", "https://dav.example.com/dav", "alice", "ENC",
                ),
            ),
            rules = listOf(rule("r1", "Photos")),
            syncedFiles = listOf(
                com.webdavsync.data.SyncedFileRecord(
                    "content://doc/1", "r1", "docs/Report.pdf", 1L, "UPLOAD",
                ),
            ),
            logs = listOf(rawLog),
            settings = AppSettings(),
        )
        // Legacy/default NONE hides secrets but keeps paths/names visible.
        val none = SyncPresentation.redactLogsForDisplay(baseState).single()
        assertFalse(none.message.contains("hunter2"))
        assertTrue(none.message.contains("Report.pdf"))
        assertTrue(none.title.contains("Photos"))

        // PATHS hides file paths in display and search cannot probe hidden paths.
        val pathsState = baseState.copy(settings = AppSettings(logRedactionLevel = "PATHS"))
        val paths = SyncPresentation.redactLogsForDisplay(pathsState).single()
        assertFalse(paths.message.contains("Report.pdf"))
        assertTrue(paths.message.contains("<path:"))
        assertTrue(
            SyncPresentation.filterLogsForDisplay(
                pathsState,
                filter = SyncPresentation.LogFilter.ALL,
                query = "Report",
            ).isEmpty(),
        )
        assertEquals(
            1,
            SyncPresentation.filterLogsForDisplay(
                pathsState,
                filter = SyncPresentation.LogFilter.ALL,
                query = "path:",
            ).size,
        )
        // STRICT hides the rule name and e-mail in the displayed title/message.
        val strictState = baseState.copy(settings = AppSettings(logRedactionLevel = "STRICT"))
        val strict = SyncPresentation.redactLogsForDisplay(strictState).single()
        assertFalse(strict.title.contains("Photos"))
        assertFalse(strict.message.contains("alice@example.com"))
        assertTrue(strict.title.contains("<name:"))
    }

    @Test
    fun displayRedactionUsesStateContextForRuleFolderMetadataAndUnsyncedPaths() {
        val baseLog = SyncLogEntry(
            id = "l-failed",
            timestampEpochMs = 20L,
            title = "Sync: Photos",
            message = "Failed upload photos/2026/unsynced.jpg in DCIM " +
                "content://tree/primary%3ADCIM remote photos/2026 on dav.example.com " +
                "for alice; password=hunter2",
            success = false,
            outcome = LogOutcome.ERROR,
            ruleId = "r1",
        )
        val state = com.webdavsync.data.AppState(
            profiles = listOf(
                com.webdavsync.data.ServerProfile(
                    "p1", "Home", "https://dav.example.com/dav/files/alice", "alice", "ENC",
                ),
            ),
            rules = listOf(
                rule("r1", "Photos").copy(
                    localLabel = "DCIM",
                    localTreeUri = "content://tree/primary%3ADCIM",
                    remotePath = "photos/2026",
                ),
            ),
            syncedFiles = emptyList(),
            logs = listOf(baseLog),
            settings = AppSettings(logRedactionLevel = "PATHS"),
        )
        val shown = SyncPresentation.redactLogsForDisplay(state).single()
        for (hidden in listOf(
            "unsynced.jpg",
            "photos/2026",
            "DCIM",
            "primary%3ADCIM",
            "primary:DCIM",
            "hunter2",
        )) {
            assertFalse("leaked $hidden: ${shown.message}", shown.message.contains(hidden))
        }
        assertTrue(shown.message.contains("<path:"))
        assertTrue(shown.message.contains("dav.example.com"))
        assertTrue(shown.message.contains("alice"))
        // Prepared context warm-up does not change output and is idempotent.
        val context = SecurityUi.redactionContext(state)
        context.warmUp()
        assertEquals(shown, SecurityUi.redactLogForDisplay(baseLog, context))
        assertEquals(shown.message, SecurityUi.redactTextForDisplay(shown.message, context))
    }

}
