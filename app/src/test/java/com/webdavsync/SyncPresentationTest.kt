package com.webdavsync

import com.webdavsync.data.FolderRule
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.data.SyncMode
import com.webdavsync.ui.SyncHealth
import com.webdavsync.ui.SyncPresentation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.util.Locale

class SyncPresentationTest {

    private fun rule(id: String = "r1", name: String = "Rule", enabled: Boolean = true) = FolderRule(
        id = id, profileId = "p1", name = name, localTreeUri = "content://tree/x",
        localLabel = "X", remotePath = "sync", mode = SyncMode.TWO_WAY, enabled = enabled,
    )

    private fun log(id: String, outcome: String, ruleId: String? = "r1", title: String = "t", message: String = "m") =
        SyncLogEntry(id, 1L, title, message, outcome == LogOutcome.SUCCESS, outcome, ruleId)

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
    fun latestLogIgnoresEntriesOfOtherRulesAndLegacyUnattributedLogs() {
        val logs = listOf(
            log("a", LogOutcome.SUCCESS, ruleId = "r2"),
            log("b", LogOutcome.ERROR, ruleId = null), // legacy / app-level
            log("c", LogOutcome.CONFLICTS, ruleId = "r1"),
            log("d", LogOutcome.SUCCESS, ruleId = "r2"),
        )
        assertEquals("c", SyncPresentation.latestLogForRule(logs, "r1")?.id)
        assertEquals("d", SyncPresentation.latestLogForRule(logs, "r2")?.id)
        assertEquals(null, SyncPresentation.latestLogForRule(logs, "r3"))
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
}
