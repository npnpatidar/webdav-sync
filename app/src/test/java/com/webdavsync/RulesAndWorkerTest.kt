package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.FolderRule
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.NetworkMode
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.data.ScheduleSpec
import com.webdavsync.data.SyncMode
import com.webdavsync.data.TimeWindow
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.sync.EngineRules
import com.webdavsync.sync.MimeTypes
import com.webdavsync.sync.RuleConditions
import com.webdavsync.sync.RuleIdentity
import com.webdavsync.sync.RuleOverlap
import com.webdavsync.sync.RunSummary
import com.webdavsync.worker.ScheduleReschedule
import com.webdavsync.worker.SyncScheduler
import com.webdavsync.worker.WorkerDecision
import com.webdavsync.worker.WorkerDeferrals
import com.webdavsync.worker.WorkerGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class RulesAndWorkerTest {

    private fun rule(
        id: String = "r1",
        treeUri: String = "content://com.android.externalstorage.documents/tree/primary%3ATest",
        remote: String = "sync",
        include: List<String> = emptyList(),
        exclude: List<String> = emptyList(),
        recursive: Boolean = true,
        deleteAfter: Int = 0,
        encryption: Boolean = false,
        enabled: Boolean = true,
        profileId: String = "p1",
    ) = FolderRule(
        id = id, profileId = profileId, name = "Rule $id", localTreeUri = treeUri, localLabel = "T",
        remotePath = remote, mode = SyncMode.TWO_WAY, includeExtensions = include, excludeExtensions = exclude,
        recursive = recursive, deleteAfterDays = deleteAfter, encryptionEnabled = encryption, enabled = enabled,
    )

    private fun record(ruleId: String, uri: String, relativePath: String = "a.jpg", tombstone: Boolean = false, syncedAt: Long = 1_000L) =
        SyncedFileRecord(uri, ruleId, relativePath, syncedAt, "UPLOAD", 10, 20, 10, tombstone)

    // ---- RuleIdentity -------------------------------------------------------

    @Test
    fun ruleIdentityIgnoresNameEnabledAndExpiryButNotBehaviour() {
        val base = rule()
        assertTrue(
            RuleIdentity.sameIdentity(
                base,
                base.copy(name = "Renamed", enabled = false, deleteAfterDays = 30, trashRetentionDays = 0),
            ),
        )
        // Include lists compare as case-insensitive normalised sets.
        assertTrue(
            RuleIdentity.sameIdentity(
                base.copy(includeExtensions = listOf("jpg", "PNG")),
                base.copy(includeExtensions = listOf(".png", "jpg", "jpg")),
            ),
        )
        assertFalse(RuleIdentity.sameIdentity(base, base.copy(includeExtensions = listOf("png"))))
        assertFalse(RuleIdentity.sameIdentity(base, base.copy(excludeExtensions = listOf("tmp"))))
        assertFalse(RuleIdentity.sameIdentity(base, base.copy(recursive = false)))
        assertFalse(RuleIdentity.sameIdentity(base, base.copy(remotePath = "other")))
        assertFalse(RuleIdentity.sameIdentity(base, base.copy(encryptionEnabled = true)))
        assertFalse(RuleIdentity.sameIdentity(base, base.copy(localTreeUri = "content://other/tree/x")))
        assertFalse(RuleIdentity.sameIdentity(base, base.copy(profileId = "p2")))
        assertFalse(RuleIdentity.sameIdentity(base, base.copy(includeHidden = true)))
        assertFalse(RuleIdentity.sameIdentity(base, base.copy(encryptionEnabled = true)))
        assertFalse(
            RuleIdentity.sameIdentity(
                base.copy(encryptionEnabled = true, encryptFilenames = false),
                base.copy(encryptionEnabled = true, encryptFilenames = true),
            ),
        )
        // Passphrase change is identity-defining for encrypted rules (engine
        // must not keep/delete records written with the old passphrase).
        assertFalse(RuleIdentity.sameIdentity(base, base.copy(encryptedPassphrase = "old-pass")))
        assertFalse(
            RuleIdentity.sameIdentity(
                base.copy(encryptionEnabled = true, encryptedPassphrase = "one"),
                base.copy(encryptionEnabled = true, encryptedPassphrase = "two"),
            ),
        )
        // Trailing/outer whitespace in remote path is irrelevant.
        assertTrue(RuleIdentity.sameIdentity(base.copy(remotePath = " sync "), base.copy(remotePath = "sync")))
    }

    @Test
    fun ruleIdentityIncludesSizePaddingAndFolderNameEncryptionFlags() {
        val encrypted = rule(encryption = true)
        assertFalse(
            RuleIdentity.sameIdentity(
                encrypted.copy(padEncryptedSizes = false),
                encrypted.copy(padEncryptedSizes = true),
            ),
        )
        assertFalse(
            RuleIdentity.sameIdentity(
                encrypted.copy(encryptFolderNames = false),
                encrypted.copy(encryptFolderNames = true),
            ),
        )
        assertTrue(
            RuleIdentity.sameIdentity(
                encrypted.copy(padEncryptedSizes = true, encryptFolderNames = true),
                encrypted.copy(padEncryptedSizes = true, encryptFolderNames = true),
            ),
        )
        assertTrue(
            RuleIdentity.sameIdentity(
                encrypted.copy(padEncryptedSizes = false, encryptFolderNames = false),
                encrypted.copy(padEncryptedSizes = false, encryptFolderNames = false),
            ),
        )
    }

    // ---- overlap with duplicate profiles --------------------------------------

    @Test
    fun duplicateProfilesForTheSameAccountAreTreatedAsTheSameAccount() {
        val profileA = ServerProfile("p1", "A", "https://host/dav/", "me", "x")
        val profileB = ServerProfile("p2", "B", "https://HOST/dav", "me", "y")
        val other = ServerProfile("p3", "C", "https://host/dav", "other-user", "z")
        fun tree(n: String) = "content://com.android.externalstorage.documents/tree/primary%3A$n"
        val a = rule(id = "a", remote = "photos", profileId = "p1", treeUri = tree("One"))
        val b = rule(id = "b", remote = "photos", profileId = "p2", treeUri = tree("Two"))
        val c = rule(id = "c", remote = "photos", profileId = "p3", treeUri = tree("Three"))
        assertTrue(RuleOverlap.rulesConflict(a, b, listOf(profileA, profileB, other)))
        assertFalse(RuleOverlap.rulesConflict(a, c, listOf(profileA, profileB, other)))
        // Without profile details only identical profileIds are comparable.
        assertFalse(RuleOverlap.rulesConflict(a, b))
    }

    // ---- EngineRules ----------------------------------------------------------

    @Test
    fun docIdParsingDecodesPercentEncodedDocumentIds() {
        val uri = "content://com.android.externalstorage.documents/tree/primary%3ATest/document/primary%3ATest%2Fsub%2Fmy%20file.jpg"
        assertEquals("primary:Test/sub/my file.jpg", EngineRules.docIdOf(uri))
        assertEquals("doc:primary:Test/sub/my file.jpg", EngineRules.docIdentity(uri))
        // Same physical doc via a child-tree grant resolves to the SAME identity.
        val childGrant = "content://com.android.externalstorage.documents/tree/primary%3ATest%2Fsub/document/primary%3ATest%2Fsub%2Fmy%20file.jpg"
        assertEquals(EngineRules.docIdentity(uri), EngineRules.docIdentity(childGrant))
        // Opaque provider ids use authority + document id (tree grant excluded),
        // so the same document reached via nested grants has one identity.
        val opaque = "content://com.example.cloud/tree/abc/document/opaque-123"
        assertEquals("uri:com.example.cloud|opaque-123", EngineRules.docIdentity(opaque))
        val nestedGrant = "content://com.example.cloud/tree/abc%2Fsub/document/opaque-123"
        assertEquals(EngineRules.docIdentity(opaque), EngineRules.docIdentity(nestedGrant))
    }

    @Test
    fun recordBelongsToRuleChecksTreeFiltersAndRecursion() {
        val r = rule(include = listOf("jpg"), recursive = false)
        val base = "content://com.android.externalstorage.documents/tree/primary%3ATest/document/primary%3ATest%2F"
        assertTrue(EngineRules.recordBelongsToRule(record("r1", base + "a.jpg", "a.jpg"), r))
        assertFalse("filter mismatch", EngineRules.recordBelongsToRule(record("r1", base + "a.png", "a.png"), r))
        assertFalse("non-recursive rule", EngineRules.recordBelongsToRule(record("r1", base + "sub%2Fa.jpg", "sub/a.jpg"), r))
        assertFalse("outside the tree", EngineRules.recordBelongsToRule(record("r1", "content://x/document/primary%3AOther%2Fa.jpg"), r))
        assertTrue(
            "recursive rule accepts nested files",
            EngineRules.recordBelongsToRule(record("r1", base + "sub%2Fa.jpg", "sub/a.jpg"), r.copy(recursive = true)),
        )
        // Opaque provider ids cannot be compared — the record is kept.
        val opaqueUri = "content://com.example.cloud/tree/abc/document/opaque-123"
        val opaqueRule = r.copy(localTreeUri = "content://com.example.cloud/tree/abc")
        assertTrue(EngineRules.recordBelongsToRule(record("r1", opaqueUri, "a.jpg"), opaqueRule))
    }

    @Test
    fun otherRuleNeedsDocumentMatchesByPhysicalDocumentAndSkipsTombstonesAndDisabledRules() {
        val uri = "content://com.android.externalstorage.documents/tree/primary%3ATest/document/primary%3ATest%2Fa.jpg"
        val recA = record("rA", uri, syncedAt = 1_000L)
        val recB = record("rB", uri, syncedAt = 9_000L)
        val ruleA = rule(id = "rA", deleteAfter = 7)
        val ruleB = rule(id = "rB", deleteAfter = 0)
        val now = 30 * 24L * 60 * 60 * 1000

        assertTrue(
            "enabled non-expiring rule B protects the document",
            EngineRules.otherRuleNeedsDocument(recA, "rA", listOf(recA, recB), listOf(ruleA, ruleB), now),
        )
        assertFalse(
            "disabled rule B does not block",
            EngineRules.otherRuleNeedsDocument(recA, "rA", listOf(recA, recB), listOf(ruleA, ruleB.copy(enabled = false)), now),
        )
        assertFalse(
            "a tombstone of another rule does not block",
            EngineRules.otherRuleNeedsDocument(recA, "rA", listOf(recA, recB.copy(tombstone = true)), listOf(ruleA, ruleB), now),
        )
        // Unrelated document with the same relative name must not block.
        val otherUri = "content://com.android.externalstorage.documents/tree/primary%3AOther/document/primary%3AOther%2Fa.jpg"
        assertFalse(
            EngineRules.otherRuleNeedsDocument(recA, "rA", listOf(recA, record("rB", otherUri)), listOf(ruleA, ruleB), now),
        )
        // Expired record of another expiring rule does not block either.
        val recBExpired = record("rB", uri, syncedAt = 1_000L)
        assertFalse(
            EngineRules.otherRuleNeedsDocument(recA, "rA", listOf(recA, recBExpired), listOf(ruleA, rule("rB", deleteAfter = 7)), now),
        )
    }

    @Test
    fun mimeTypesMapCommonExtensions() {
        assertEquals("image/jpeg", MimeTypes.of("a.JPG"))
        assertEquals("image/png", MimeTypes.of("b.png"))
        assertEquals("application/pdf", MimeTypes.of("doc.pdf"))
        assertEquals("application/octet-stream", MimeTypes.of("file.unknownext"))
        assertEquals("application/octet-stream", MimeTypes.of("noext"))
    }

    // ---- worker decision mapping ---------------------------------------------------

    @Test
    fun workerDecisionMapsSummariesToWorkManagerResults() {
        val clean = RunSummary(uploaded = 1)
        assertEquals(WorkerDecision.Outcome.SUCCESS, WorkerDecision.decide(clean, 0))
        // Conflicts / partial success count as success for WorkManager (no retry storm).
        assertEquals(WorkerDecision.Outcome.SUCCESS, WorkerDecision.decide(RunSummary(conflicts = 1), 0))
        assertEquals(WorkerDecision.Outcome.SUCCESS, WorkerDecision.decide(RunSummary(uploaded = 1, errors = 1), 0))
        // All-rules failure: retry bounded, then failure.
        val failed = RunSummary(errors = 2)
        assertEquals(WorkerDecision.Outcome.RETRY, WorkerDecision.decide(failed, 0))
        assertEquals(WorkerDecision.Outcome.RETRY, WorkerDecision.decide(failed, 1))
        assertEquals(WorkerDecision.Outcome.FAILURE, WorkerDecision.decide(failed, 2))
        // Busy skip: bounded retry, then success (another run is doing the work).
        val busy = RunSummary(skippedBusy = true)
        assertEquals(WorkerDecision.Outcome.RETRY, WorkerDecision.decide(busy, 0))
        assertEquals(WorkerDecision.Outcome.SUCCESS, WorkerDecision.decide(busy, 2))
        // Battery deferral: retry twice then let the next period run.
        assertEquals(WorkerDecision.Outcome.RETRY, WorkerDecision.decideDeferred(0))
        assertEquals(WorkerDecision.Outcome.RETRY, WorkerDecision.decideDeferred(1))
        assertEquals(WorkerDecision.Outcome.FAILURE, WorkerDecision.decideDeferred(2))
    }

    @Test
    fun ruleIdentityIncludesAllAdvancedFilterFieldsAndNormalizesGlobSets() {
        val base = rule()
        // Glob lists compare as order-insensitive sets after stripping leading '/' only;
        // whitespace is significant (targets file names beginning/ending with spaces).
        assertTrue(
            RuleIdentity.sameIdentity(
                base.copy(includePatterns = listOf("docs/**", "*.txt")),
                base.copy(includePatterns = listOf("/docs/**", "docs/**", "*.txt")),
            ),
        )
        assertFalse(
            RuleIdentity.sameIdentity(
                base.copy(includePatterns = listOf("*.txt")),
                base.copy(includePatterns = listOf(" *.txt ")),
            ),
        )
        assertFalse(
            "adding a blank-only pattern changes identity (and fails validation)",
            RuleIdentity.sameIdentity(base, base.copy(includePatterns = listOf("   "))),
        )
        assertTrue(
            RuleIdentity.sameIdentity(
                base.copy(excludePatterns = listOf("**/*.tmp", "docs/private/**")),
                base.copy(excludePatterns = listOf("docs/private/**", "**/*.tmp", "/**/*.tmp")),
            ),
        )
        assertFalse(RuleIdentity.sameIdentity(base, base.copy(includePatterns = listOf("*.tmp"))))
        assertFalse(RuleIdentity.sameIdentity(base, base.copy(excludePatterns = listOf("*.tmp"))))
        assertFalse(RuleIdentity.sameIdentity(base, base.copy(includeRegex = ".*\\.txt")))
        assertFalse(RuleIdentity.sameIdentity(base, base.copy(excludeRegex = ".*\\.bak")))
        assertFalse(
            RuleIdentity.sameIdentity(
                base.copy(includeRegex = "a.b"),
                base.copy(includeRegex = "a.bc"),
            ),
        )
        assertFalse(RuleIdentity.sameIdentity(base, base.copy(minFileSizeBytes = 0)))
        assertFalse(RuleIdentity.sameIdentity(base, base.copy(maxFileSizeBytes = 100)))
        assertFalse(RuleIdentity.sameIdentity(base, base.copy(modifiedAfterEpochMs = 1_000)))
        assertFalse(RuleIdentity.sameIdentity(base, base.copy(modifiedBeforeEpochMs = 2_000)))
        // Changing any single value while another is set still changes identity.
        val filtered = base.copy(
            includePatterns = listOf("docs/**"),
            includeRegex = ".*\\.txt",
            minFileSizeBytes = 10,
            maxFileSizeBytes = 100,
            modifiedAfterEpochMs = 1_000,
            modifiedBeforeEpochMs = 2_000,
        )
        assertFalse(RuleIdentity.sameIdentity(filtered, filtered.copy(includePatterns = listOf("docs/*.txt"))))
        assertFalse(RuleIdentity.sameIdentity(filtered, filtered.copy(includeRegex = ".*\\.md")))
        assertFalse(RuleIdentity.sameIdentity(filtered, filtered.copy(minFileSizeBytes = 11)))
        assertFalse(RuleIdentity.sameIdentity(filtered, filtered.copy(maxFileSizeBytes = 101)))
        assertFalse(RuleIdentity.sameIdentity(filtered, filtered.copy(modifiedAfterEpochMs = 1_001)))
        assertFalse(RuleIdentity.sameIdentity(filtered, filtered.copy(modifiedBeforeEpochMs = 2_001)))
        assertTrue(RuleIdentity.sameIdentity(filtered, filtered.copy()))
    }

    @Test
    fun recordBelongsToRuleChecksAdvancedPathFiltersButNotMetadata() {
        val base = rule()
        val uriBase = "content://com.android.externalstorage.documents/tree/primary%3ATest/document/primary%3ATest%2F"
        val docsRecord = record("r1", uriBase + "docs%2Fa.txt", "docs/a.txt")
        val otherRecord = record("r1", uriBase + "other%2Fa.txt", "other/a.txt")
        val tmpRecord = record("r1", uriBase + "docs%2Fa.tmp", "docs/a.tmp")

        val globRule = base.copy(includePatterns = listOf("docs/**"))
        assertTrue(EngineRules.recordBelongsToRule(docsRecord, globRule))
        assertFalse(EngineRules.recordBelongsToRule(otherRecord, globRule))

        val excludeRule = base.copy(excludePatterns = listOf("**/*.tmp"))
        assertTrue(EngineRules.recordBelongsToRule(docsRecord, excludeRule))
        assertFalse(EngineRules.recordBelongsToRule(tmpRecord, excludeRule))

        val regexRule = base.copy(includeRegex = """docs/.*""", excludeRegex = """.*\.tmp""")
        assertTrue(EngineRules.recordBelongsToRule(docsRecord, regexRule))
        assertFalse(EngineRules.recordBelongsToRule(otherRecord, regexRule))
        assertFalse(EngineRules.recordBelongsToRule(tmpRecord, regexRule))

        // Metadata filters are intentionally not evaluated against the
        // historical record snapshot (planner/expiry handle them per run).
        val metadataRule = base.copy(minFileSizeBytes = 1_000_000, modifiedAfterEpochMs = Long.MAX_VALUE)
        assertTrue(EngineRules.recordBelongsToRule(docsRecord, metadataRule))
    }

    @Test
    fun workerDeferralsEmitPerRuleAttributedLogsAndKeepGlobalSummary() {
        val batteryRule = rule("r-batt").copy(
            perFolderConditions = true,
            scheduleHours = 4,
            chargingOnly = true,
        )
        val networkRule = rule("r-net").copy(
            perFolderConditions = true,
            scheduleHours = 4,
            networkMode = NetworkMode.WIFI_ONLY,
            syncOnRoaming = true,
        )
        val settings = AppSettings(scheduleHours = 0)
        val blocked = listOf(
            batteryRule to RuleConditions.Status.BATTERY,
            networkRule to RuleConditions.Status.NETWORK,
        )
        val notices = WorkerDeferrals.notices(blocked, settings, runAttemptCount = 0)
        assertEquals(3, notices.size)
        // App-level summary stays first with no ruleId.
        assertNull(notices[0].ruleId)
        assertEquals("Sync deferred", notices[0].title)
        assertTrue(notices[0].message.contains("Rule r-batt"))
        assertTrue(notices[0].message.contains("Rule r-net"))
        assertTrue(notices[0].message.contains("Will retry with backoff"))
        // Per-rule DEFERRED attribution so each inspector shows Deferred.
        val perRule = notices.drop(1)
        assertEquals(listOf("r-batt", "r-net"), perRule.map { it.ruleId })
        assertEquals("Sync deferred: Rule r-batt", perRule[0].title)
        assertTrue(perRule[0].message.contains("battery/charging"))
        assertEquals("Sync deferred: Rule r-net", perRule[1].title)
        assertTrue(perRule[1].message.contains("Wi-Fi"))
        assertTrue(perRule.all { it.message.contains("Will retry with backoff") })

        val skipped = WorkerDeferrals.notices(blocked, settings, runAttemptCount = 2)
        assertTrue(skipped.all { it.message.contains("Skipped for this period") })
        assertTrue(WorkerDeferrals.notices(emptyList(), settings, 0).isEmpty())
    }

    @Test
    fun workerGateKeepsDeferredRuleBlockedForRetryAndNotDueOnlyAfterActualRun() {
        val now = 100_000_000_000L
        val hour = 3_600_000L
        val settings = AppSettings(scheduleHours = 12, networkMode = NetworkMode.WIFI_ONLY)
        val blockedRule = rule("r-blocked").copy(
            perFolderConditions = true,
            scheduleHours = 4,
            networkMode = NetworkMode.WIFI_ONLY,
            syncOnRoaming = true,
        )
        val mobile = RuleConditions.NetworkSnapshot(connected = true, unmetered = false)
        val deferredLog = SyncLogEntry(
            id = "d1", timestampEpochMs = now - hour, title = "Sync deferred: Rule r-blocked",
            message = "waiting for Wi-Fi", success = false, outcome = LogOutcome.DEFERRED,
            ruleId = "r-blocked",
        )
        // Deferred log must not make the rule NOT_DUE; it remains blocked on
        // network and the worker retries with WorkManager backoff.
        val gate = WorkerGate.evaluate(
            rules = listOf(blockedRule),
            logs = listOf(deferredLog),
            settings = settings,
            batteryPercent = 80,
            charging = false,
            network = mobile,
            nowMs = now,
        )
        assertFalse(gate.hasEligible)
        assertEquals(listOf("r-blocked" to RuleConditions.Status.NETWORK), gate.blocked.map { it.first.id to it.second })
        assertEquals(WorkerDecision.Outcome.RETRY, WorkerDecision.decideDeferred(0))
        val notices = WorkerDeferrals.notices(gate.blocked, settings, runAttemptCount = 0)
        assertTrue(notices.first().message.contains("waiting for Wi-Fi"))
        assertTrue(notices.first().message.contains("Will retry with backoff"))
        assertTrue(notices.drop(1).single().message.contains("Will retry with backoff"))

        // Retry on Wi-Fi still runs because only DEFERRED logs exist.
        val wifi = RuleConditions.NetworkSnapshot(connected = true, unmetered = true, wifiName = "Home")
        val eligibleGate = WorkerGate.evaluate(
            rules = listOf(blockedRule),
            logs = listOf(deferredLog),
            settings = settings,
            batteryPercent = 80,
            charging = false,
            network = wifi,
            nowMs = now,
        )
        assertEquals(setOf("r-blocked"), eligibleGate.eligibleRuleIds)
        assertTrue(eligibleGate.blocked.isEmpty())

        // After an actual run, the per-folder interval makes it NOT_DUE (and
        // not blocked, so the worker returns success without retrying).
        val actualRun = SyncLogEntry(
            id = "s1", timestampEpochMs = now - hour, title = "Sync: Rule r-blocked",
            message = "done", success = true, outcome = LogOutcome.SUCCESS,
            ruleId = "r-blocked",
        )
        val notDueGate = WorkerGate.evaluate(
            rules = listOf(blockedRule),
            logs = listOf(actualRun, deferredLog.copy(timestampEpochMs = now - 30 * 60_000L)),
            settings = settings,
            batteryPercent = 80,
            charging = false,
            network = wifi,
            nowMs = now,
        )
        assertFalse(notDueGate.hasEligible)
        assertTrue(notDueGate.blocked.isEmpty())
    }

    // ---- schedule/condition fields: identity, priority, diagnostics, scheduler ----

    @Test
    fun ruleIdentityIgnoresSchedulePriorityAndConditionFlags() {
        val base = rule()
        val changed = base.copy(
            scheduleSpec = ScheduleSpec(
                intervalMinutes = 15,
                weekdays = setOf(1, 3, 5),
                windows = listOf(TimeWindow(9 * 60, 17 * 60)),
                cron = null,
                skipIfRecentMinutes = 30,
            ),
            priority = 7,
            allowEthernet = false,
            allowUsb = false,
            allowVpn = false,
            pauseInPowerSave = true,
            pauseOnThermalStress = true,
            minNetworkSpeedKbps = 500,
        )
        assertTrue(RuleIdentity.sameIdentity(base, changed))
        assertTrue(
            RuleIdentity.sameIdentity(
                base.copy(perFolderConditions = true, scheduleHours = 4),
                base.copy(perFolderConditions = false, scheduleHours = 0),
            ),
        )
    }

    @Test
    fun workerGateOrdersEligibleRulesByPriorityDescendingThenStoredOrder() {
        val now = 100_000_000_000L
        val rules = listOf(
            rule("r1").copy(priority = 0),
            rule("r2").copy(priority = 5),
            rule("r3").copy(priority = 5),
            rule("r4").copy(priority = -2),
            rule("off").copy(priority = 10, enabled = false),
        )
        val gate = WorkerGate.evaluate(
            rules = rules,
            logs = emptyList(),
            settings = AppSettings(scheduleHours = 1),
            batteryPercent = 80,
            charging = false,
            network = RuleConditions.NetworkSnapshot(connected = true, unmetered = true),
            nowMs = now,
            zone = ZoneOffset.UTC,
        )
        assertEquals(setOf("r1", "r2", "r3", "r4"), gate.eligibleRuleIds)
        assertEquals(listOf("r2", "r3", "r1", "r4"), gate.orderedEligibleRuleIds)
    }

    @Test
    fun workerGateClampsCorruptPriorityAndPreservesTieStability() {
        val now = 100_000_000_000L
        val rules = listOf(
            rule("low").copy(priority = -100),
            rule("midA").copy(priority = 0),
            rule("highA").copy(priority = 100),
            rule("midB").copy(priority = 0),
            rule("highB").copy(priority = 50),
        )
        val gate = WorkerGate.evaluate(
            rules = rules,
            logs = emptyList(),
            settings = AppSettings(scheduleHours = 1),
            batteryPercent = 80,
            charging = false,
            network = RuleConditions.NetworkSnapshot(connected = true, unmetered = true),
            nowMs = now,
            zone = ZoneOffset.UTC,
        )
        // 100 and 50 clamp to 10 -> stored order highA, highB; mid ties keep
        // stored order; -100 clamps to -10 and runs last.
        assertEquals(listOf("highA", "highB", "midA", "midB", "low"), gate.orderedEligibleRuleIds)
        assertTrue(
            com.webdavsync.sync.ScheduleEvaluator.validatePriority(100).isNotEmpty(),
        )
    }

    @Test
    fun workerGateBlocksOnlyTransientDeferralStatusesAndExcludesRoutineScheduleStates() {
        // Monday 2026-01-05 11:00 UTC.
        val now = java.time.ZonedDateTime.of(2026, 1, 5, 11, 0, 0, 0, ZoneOffset.UTC)
            .toInstant().toEpochMilli()
        val minute = 60_000L
        fun perFolder(id: String) = rule(id).copy(
            perFolderConditions = true,
            scheduleHours = 4,
            networkMode = NetworkMode.ANY_NETWORK,
        )
        val vpnRule = perFolder("vpn").copy(allowVpn = false)
        val powerRule = perFolder("power").copy(pauseInPowerSave = true)
        val thermalRule = perFolder("thermal").copy(pauseOnThermalStress = true)
        val speedRule = perFolder("speed").copy(minNetworkSpeedKbps = 1000)
        val batteryRule = perFolder("battery").copy(chargingOnly = true)
        val windowRule = perFolder("window").copy(
            scheduleSpec = ScheduleSpec(windows = listOf(TimeWindow(9 * 60, 10 * 60))),
        )
        val weekdayRule = perFolder("weekday").copy(
            scheduleSpec = ScheduleSpec(weekdays = setOf(2)),
        )
        val skipRule = perFolder("skip").copy(
            scheduleSpec = ScheduleSpec(intervalMinutes = 15, skipIfRecentMinutes = 60),
        )
        val invalidRule = perFolder("invalid").copy(
            scheduleSpec = ScheduleSpec(cron = "not a cron"),
        )
        val notDueRule = perFolder("notDue").copy(
            scheduleSpec = ScheduleSpec(intervalMinutes = 15),
        )
        val logs = listOf(
            SyncLogEntry(
                "s1", now - 10 * minute, "Sync: Rule skip", "done", true,
                LogOutcome.SUCCESS, "skip",
            ),
            SyncLogEntry(
                "s2", now - 5 * minute, "Sync: Rule notDue", "done", true,
                LogOutcome.SUCCESS, "notDue",
            ),
        )
        val settings = AppSettings(scheduleHours = 0)
        val network = RuleConditions.NetworkSnapshot(
            connected = true,
            unmetered = true,
            vpn = true,
            powerSave = true,
            thermalStatus = 2,
            networkSpeedKbps = 500,
        )
        val gate = WorkerGate.evaluate(
            rules = listOf(
                vpnRule, powerRule, thermalRule, speedRule, batteryRule, windowRule,
                weekdayRule, skipRule, invalidRule, notDueRule,
            ),
            logs = logs,
            settings = settings,
            batteryPercent = 80,
            charging = false,
            network = network,
            nowMs = now,
            zone = ZoneOffset.UTC,
        )
        assertFalse(gate.hasEligible)
        val blockedById = gate.blocked.associate { (rule, status) -> rule.id to status }
        assertEquals(RuleConditions.Status.VPN, blockedById["vpn"])
        assertEquals(RuleConditions.Status.POWER_SAVE, blockedById["power"])
        assertEquals(RuleConditions.Status.THERMAL, blockedById["thermal"])
        assertEquals(RuleConditions.Status.SPEED, blockedById["speed"])
        assertEquals(RuleConditions.Status.BATTERY, blockedById["battery"])
        // Routine schedule states and invalid schedules are NOT retryable blocks.
        for (id in listOf("window", "weekday", "skip", "invalid", "notDue")) {
            assertFalse("$id must not be blocked", blockedById.containsKey(id))
        }

        val notices = WorkerDeferrals.notices(gate.blocked, settings, runAttemptCount = 0)
        val summary = notices.first()
        assertNull(summary.ruleId)
        assertTrue(summary.message.contains("VPN"))
        assertTrue(summary.message.contains("battery saver"))
        assertTrue(summary.message.contains("thermal"))
        assertTrue(summary.message.contains("kbps"))
        assertFalse(summary.message.contains("outside schedule window"))
        assertFalse(summary.message.contains("invalid schedule"))
        assertEquals(gate.blocked.size + 1, notices.size)
        assertTrue(
            RuleConditions.describeStatus(RuleConditions.Status.INVALID_SCHEDULE, invalidRule, settings)!!
                .contains("invalid schedule"),
        )
    }

    @Test
    fun routineScheduleStatesProduceSuccessWithoutBlockedOrDeferredLogs() {
        val now = java.time.ZonedDateTime.of(2026, 1, 5, 11, 0, 0, 0, ZoneOffset.UTC)
            .toInstant().toEpochMilli()
        val minute = 60_000L
        fun perFolder(id: String) = rule(id).copy(
            perFolderConditions = true,
            scheduleHours = 4,
            networkMode = NetworkMode.ANY_NETWORK,
        )
        val rules = listOf(
            perFolder("window").copy(scheduleSpec = ScheduleSpec(windows = listOf(TimeWindow(540, 600)))),
            perFolder("weekday").copy(scheduleSpec = ScheduleSpec(weekdays = setOf(2))),
            perFolder("skip").copy(scheduleSpec = ScheduleSpec(intervalMinutes = 15, skipIfRecentMinutes = 60)),
            perFolder("invalid").copy(scheduleSpec = ScheduleSpec(cron = "bad")),
            perFolder("notDue").copy(scheduleSpec = ScheduleSpec(intervalMinutes = 15)),
        )
        val logs = listOf(
            SyncLogEntry("s1", now - 10 * minute, "done", "done", true, LogOutcome.SUCCESS, "skip"),
            SyncLogEntry("s2", now - 5 * minute, "done", "done", true, LogOutcome.SUCCESS, "notDue"),
        )
        val gate = WorkerGate.evaluate(
            rules = rules,
            logs = logs,
            settings = AppSettings(scheduleHours = 0),
            batteryPercent = 80,
            charging = false,
            network = RuleConditions.NetworkSnapshot(connected = true, unmetered = true),
            nowMs = now,
            zone = ZoneOffset.UTC,
        )
        assertFalse(gate.hasEligible)
        assertTrue(gate.blocked.isEmpty())
        assertTrue(WorkerDeferrals.notices(gate.blocked, AppSettings(scheduleHours = 0), 0).isEmpty())
        // Worker path: no eligible and blocked empty -> Result.success(), no log writes.
        assertTrue(gate.blocked.all { RuleConditions.isDeferralStatus(it.second) })
        assertFalse(RuleConditions.isDeferralStatus(RuleConditions.Status.SCHEDULE_WINDOW))
        assertFalse(RuleConditions.isDeferralStatus(RuleConditions.Status.SCHEDULE_WEEKDAY))
        assertFalse(RuleConditions.isDeferralStatus(RuleConditions.Status.SKIP_RECENT))
        assertFalse(RuleConditions.isDeferralStatus(RuleConditions.Status.INVALID_SCHEDULE))
        assertFalse(RuleConditions.isDeferralStatus(RuleConditions.Status.NOT_DUE))
        assertFalse(RuleConditions.isDeferralStatus(RuleConditions.Status.MANUAL_ONLY))
    }

    @Test
    fun mixedEligibleAndBlockedRulesRunEligibleWithoutDeferralFlood() {
        val now = 100_000_000_000L
        val eligible = rule("eligible").copy(
            perFolderConditions = true,
            scheduleHours = 4,
            networkMode = NetworkMode.ANY_NETWORK,
        )
        val blocked = rule("blocked").copy(
            perFolderConditions = true,
            scheduleHours = 4,
            networkMode = NetworkMode.ANY_NETWORK,
            chargingOnly = true,
        )
        val gate = WorkerGate.evaluate(
            rules = listOf(eligible, blocked),
            logs = emptyList(),
            settings = AppSettings(scheduleHours = 0),
            batteryPercent = 80,
            charging = false,
            network = RuleConditions.NetworkSnapshot(connected = true, unmetered = true),
            nowMs = now,
            zone = ZoneOffset.UTC,
        )
        assertTrue(gate.hasEligible)
        assertEquals(listOf("eligible"), gate.orderedEligibleRuleIds)
        assertEquals(setOf("eligible"), gate.eligibleRuleIds)
        assertTrue(gate.blocked.isEmpty())
    }

    @Test
    fun schedulerRelaxationAndWorkerMeteredChecksAreConsistent() {
        val wifiRule = rule("wifi").copy(
            perFolderConditions = true,
            scheduleHours = 4,
            networkMode = NetworkMode.WIFI_ONLY,
            allowEthernet = true,
        )
        val anyRule = rule("any").copy(
            perFolderConditions = true,
            scheduleHours = 4,
            networkMode = NetworkMode.ANY_NETWORK,
        )
        // Only WIFI_ONLY sources: WorkManager requires UNMETERED.
        assertFalse(
            SyncScheduler.plan(AppSettings(scheduleHours = 0), listOf(wifiRule)).requireNetworkConnected,
        )
        // Any ANY_NETWORK source relaxes WorkManager to CONNECTED, but the
        // worker still enforces WIFI_ONLY's unmetered requirement per rule.
        val mixedPlan = SyncScheduler.plan(AppSettings(scheduleHours = 0), listOf(wifiRule, anyRule))
        assertTrue(mixedPlan.requireNetworkConnected)
        val meteredEthernet = RuleConditions.NetworkSnapshot(
            connected = true, ethernet = true, unmetered = false, metered = true,
        )
        val gate = WorkerGate.evaluate(
            rules = listOf(wifiRule, anyRule),
            logs = emptyList(),
            settings = AppSettings(scheduleHours = 0),
            batteryPercent = 80,
            charging = false,
            network = meteredEthernet,
            nowMs = 100_000_000_000L,
            zone = ZoneOffset.UTC,
        )
        assertTrue(gate.hasEligible)
        assertEquals(setOf("any"), gate.eligibleRuleIds)
        assertEquals(listOf("any"), gate.orderedEligibleRuleIds)
    }

    @Test
    fun schedulerPlanComputesMinimumIntervalAndConstraintsFromLegacyAndSpecs() {
        val legacyGlobal = AppSettings(
            scheduleHours = 4,
            networkMode = NetworkMode.ANY_NETWORK,
            chargingOnly = true,
        )
        val p1 = SyncScheduler.plan(legacyGlobal, emptyList())
        assertTrue(p1.scheduled)
        assertEquals(240, p1.intervalMinutes)
        assertTrue(p1.requireNetworkConnected)
        assertTrue(p1.requiresCharging)

        // Spec governs instead of scheduleHours for its scope.
        val specGlobal = AppSettings(
            scheduleHours = 1,
            scheduleSpec = ScheduleSpec(intervalMinutes = 15),
        )
        val p2 = SyncScheduler.plan(specGlobal, emptyList())
        assertEquals(15, p2.intervalMinutes)
        assertFalse(p2.requireNetworkConnected)
        assertFalse(p2.requiresCharging)

        // Per-folder minimum wins; cron/window-only specs tick at the 15-min floor.
        val perFolder = rule("short").copy(perFolderConditions = true, scheduleHours = 2)
        assertEquals(120, SyncScheduler.plan(AppSettings(scheduleHours = 12), listOf(perFolder)).intervalMinutes)
        assertEquals(
            15,
            SyncScheduler.plan(
                AppSettings(scheduleHours = 12),
                listOf(perFolder.copy(scheduleSpec = ScheduleSpec(cron = "*/15 * * * *"))),
            ).intervalMinutes,
        )
        assertEquals(
            15,
            SyncScheduler.plan(
                AppSettings(scheduleHours = 0),
                listOf(perFolder.copy(scheduleSpec = ScheduleSpec(windows = listOf(TimeWindow(540, 600))))),
            ).intervalMinutes,
        )
        // A per-folder spec interval overrides its legacy scheduleHours.
        assertEquals(
            60,
            SyncScheduler.plan(
                AppSettings(scheduleHours = 0),
                listOf(perFolder.copy(scheduleHours = 1, scheduleSpec = ScheduleSpec(intervalMinutes = 60))),
            ).intervalMinutes,
        )
        // Disabled rules do not schedule; constraints relax when any source allows.
        val disabled = perFolder.copy(id = "off", enabled = false, scheduleSpec = ScheduleSpec(intervalMinutes = 15))
        val p3 = SyncScheduler.plan(AppSettings(scheduleHours = 12), listOf(disabled))
        assertEquals(720, p3.intervalMinutes)
        val relaxed = rule("any").copy(
            perFolderConditions = true,
            scheduleHours = 4,
            networkMode = NetworkMode.ANY_NETWORK,
            chargingOnly = false,
        )
        val p4 = SyncScheduler.plan(
            AppSettings(scheduleHours = 12, networkMode = NetworkMode.WIFI_ONLY, chargingOnly = true),
            listOf(relaxed),
        )
        assertEquals(240, p4.intervalMinutes)
        assertTrue(p4.requireNetworkConnected)
        assertFalse(p4.requiresCharging)

        // Invalid specs are not scheduled.
        assertFalse(
            SyncScheduler.plan(
                AppSettings(scheduleSpec = ScheduleSpec(cron = "bad")),
                emptyList(),
            ).scheduled,
        )
        assertFalse(
            SyncScheduler.plan(
                AppSettings(scheduleHours = 0),
                listOf(perFolder.copy(scheduleSpec = ScheduleSpec(intervalMinutes = 5))),
            ).scheduled,
        )
        assertFalse(SyncScheduler.plan(AppSettings(), emptyList()).scheduled)
    }

    @Test
    fun schedulerCalendarRestrictionsUseBoundedTickAndIntervalOnlyUsesInterval() {
        val windowed = rule("windowed").copy(
            perFolderConditions = true,
            scheduleHours = 0,
            scheduleSpec = ScheduleSpec(
                intervalMinutes = 1440,
                windows = listOf(TimeWindow(9 * 60, 10 * 60)),
            ),
        )
        // 24h interval + 09:00-10:00 window must tick every 15 min (bounded),
        // otherwise fixed periodic phase could permanently miss the window.
        assertEquals(
            15,
            SyncScheduler.plan(AppSettings(scheduleHours = 0), listOf(windowed)).intervalMinutes,
        )
        val monday = rule("monday").copy(
            perFolderConditions = true,
            scheduleHours = 0,
            scheduleSpec = ScheduleSpec(intervalMinutes = 10080, weekdays = setOf(1)),
        )
        assertEquals(
            15,
            SyncScheduler.plan(AppSettings(scheduleHours = 0), listOf(monday)).intervalMinutes,
        )
        val intervalOnly = rule("interval").copy(
            perFolderConditions = true,
            scheduleHours = 0,
            scheduleSpec = ScheduleSpec(intervalMinutes = 60),
        )
        // Interval-only with no calendar restrictions may use the full interval.
        assertEquals(
            60,
            SyncScheduler.plan(AppSettings(scheduleHours = 0), listOf(intervalOnly)).intervalMinutes,
        )
        assertEquals(
            60,
            SyncScheduler.plan(
                AppSettings(scheduleHours = 0, scheduleSpec = ScheduleSpec(intervalMinutes = 60)),
                emptyList(),
            ).intervalMinutes,
        )
        // Min across mixed global/per-folder sources.
        val globalHourly = AppSettings(
            scheduleHours = 0,
            scheduleSpec = ScheduleSpec(intervalMinutes = 120),
        )
        assertEquals(
            60,
            SyncScheduler.plan(globalHourly, listOf(intervalOnly)).intervalMinutes,
        )
        assertEquals(
            15,
            SyncScheduler.plan(globalHourly, listOf(windowed)).intervalMinutes,
        )
    }

    @Test
    fun schedulerLegacyIntervalUsesLongMathAndClampsCorruptValues() {
        assertEquals(
            180,
            SyncScheduler.plan(AppSettings(scheduleHours = 3), emptyList()).intervalMinutes,
        )
        val huge = SyncScheduler.plan(AppSettings(scheduleHours = Int.MAX_VALUE), emptyList())
        assertTrue(huge.scheduled)
        assertEquals(SyncScheduler.MAX_PERIODIC_INTERVAL_MINUTES, huge.intervalMinutes)
        assertTrue(huge.intervalMinutes > 0)
        // Negative/zero legacy scheduleHours is manual-only (not scheduled).
        assertFalse(SyncScheduler.plan(AppSettings(scheduleHours = Int.MIN_VALUE), emptyList()).scheduled)
        assertFalse(SyncScheduler.plan(AppSettings(scheduleHours = 0), emptyList()).scheduled)
        // Per-folder corrupt scheduleHours also clamps safely.
        val hugeRule = rule("huge").copy(perFolderConditions = true, scheduleHours = Int.MAX_VALUE)
        val plan = SyncScheduler.plan(AppSettings(scheduleHours = 0), listOf(hugeRule))
        assertTrue(plan.scheduled)
        assertEquals(SyncScheduler.MAX_PERIODIC_INTERVAL_MINUTES, plan.intervalMinutes)
    }

    @Test
    fun rescheduleReceiverActionFilterAndCatchUpDecisionCoverBootPackageTimeAndTimezone() {
        assertTrue(ScheduleReschedule.shouldReschedule(ScheduleReschedule.ACTION_BOOT_COMPLETED))
        assertTrue(ScheduleReschedule.shouldReschedule(ScheduleReschedule.ACTION_MY_PACKAGE_REPLACED))
        assertTrue(ScheduleReschedule.shouldReschedule("android.intent.action.TIME_SET"))
        assertTrue(ScheduleReschedule.shouldReschedule("android.intent.action.TIMEZONE_CHANGED"))
        // Unused TIME_CHANGED alias was removed; manifest action is TIME_SET.
        assertFalse(ScheduleReschedule.shouldReschedule("android.intent.action.TIME_CHANGED"))
        assertFalse(ScheduleReschedule.shouldReschedule(null))
        assertFalse(ScheduleReschedule.shouldReschedule(""))
        assertFalse(ScheduleReschedule.shouldReschedule("android.intent.action.TIME_TICK"))
        assertFalse(ScheduleReschedule.shouldReschedule("com.example.UNRELATED"))

        // Transient/corrupt load failure skips update (must NOT cancel work).
        assertFalse(ScheduleReschedule.decide(null).updateSchedule)
        val corruptSettings = ScheduleReschedule.decide(AppState(corruptKeys = listOf("settings")))
        assertFalse(corruptSettings.updateSchedule)
        assertFalse(corruptSettings.catchUp)
        val corruptRules = ScheduleReschedule.decide(AppState(corruptKeys = listOf("folder rules")))
        assertFalse(corruptRules.updateSchedule)
        val reset = ScheduleReschedule.decide(AppState(storeReset = true))
        assertFalse(reset.updateSchedule)

        // Valid manual-only/empty state updates schedule (cancels) without catch-up.
        val emptyDecision = ScheduleReschedule.decide(AppState())
        assertTrue(emptyDecision.updateSchedule)
        assertFalse(emptyDecision.catchUp)

        // Valid scheduled state updates periodic AND enqueues one immediate catch-up.
        val scheduled = ScheduleReschedule.decide(
            AppState(settings = AppSettings(scheduleHours = 4)),
        )
        assertTrue(scheduled.updateSchedule)
        assertTrue(scheduled.catchUp)
        val perFolderScheduled = ScheduleReschedule.decide(
            AppState(
                rules = listOf(
                    rule("r").copy(
                        perFolderConditions = true,
                        scheduleHours = 0,
                        scheduleSpec = ScheduleSpec(cron = "0 9 * * *"),
                    ),
                ),
            ),
        )
        assertTrue(perFolderScheduled.updateSchedule)
        assertTrue(perFolderScheduled.catchUp)
        assertTrue(SyncScheduler.CATCH_UP_WORK_NAME != SyncScheduler.PERIODIC_WORK_NAME)
    }

    @Test
    fun schedulerPlanReflectsRuleToggleAndDeleteForImmediateReschedule() {
        val enabled = rule("short").copy(
            perFolderConditions = true,
            scheduleHours = 0,
            scheduleSpec = ScheduleSpec(intervalMinutes = 15),
        )
        val manualOnly = AppSettings(scheduleHours = 0)
        // Enabling a shorter per-folder schedule activates periodic work.
        val activePlan = SyncScheduler.plan(manualOnly, listOf(enabled))
        assertTrue(activePlan.scheduled)
        assertEquals(15, activePlan.intervalMinutes)
        assertTrue(ScheduleReschedule.decide(AppState(settings = manualOnly, rules = listOf(enabled))).catchUp)

        // Disabling that rule leaves no scheduled source -> cancel work, no catch-up.
        val disabled = enabled.copy(enabled = false)
        val disabledPlan = SyncScheduler.plan(manualOnly, listOf(disabled))
        assertFalse(disabledPlan.scheduled)
        val disabledDecision = ScheduleReschedule.decide(AppState(settings = manualOnly, rules = listOf(disabled)))
        assertTrue(disabledDecision.updateSchedule)
        assertFalse(disabledDecision.catchUp)

        // Re-enabling restores the schedule.
        val reenabledPlan = SyncScheduler.plan(manualOnly, listOf(disabled.copy(enabled = true)))
        assertTrue(reenabledPlan.scheduled)
        assertEquals(15, reenabledPlan.intervalMinutes)

        // Deleting the only rule (empty rule list) cancels the schedule.
        assertFalse(SyncScheduler.plan(manualOnly, emptyList()).scheduled)
        assertFalse(ScheduleReschedule.decide(AppState(settings = manualOnly, rules = emptyList())).catchUp)

        // Toggling a rule can also change interval/constraints immediately.
        val globalHourly = AppSettings(scheduleHours = 1)
        val longer = enabled.copy(scheduleHours = 3, scheduleSpec = null)
        assertEquals(60, SyncScheduler.plan(globalHourly, listOf(longer)).intervalMinutes)
        assertEquals(180, SyncScheduler.plan(manualOnly, listOf(longer)).intervalMinutes)
    }
}
