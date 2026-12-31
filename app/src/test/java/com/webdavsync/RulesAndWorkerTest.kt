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
import com.webdavsync.sync.ActiveTransferControl
import com.webdavsync.sync.EngineRules
import com.webdavsync.sync.MimeTypes
import com.webdavsync.sync.RuleConditions
import com.webdavsync.sync.RuleIdentity
import com.webdavsync.sync.RuleOverlap
import com.webdavsync.sync.RunSummary
import com.webdavsync.sync.SafetyApproval
import com.webdavsync.sync.SyncPhase
import com.webdavsync.sync.SyncProgressSnapshot
import com.webdavsync.sync.TransferControl
import com.webdavsync.sync.TransferSource
import com.webdavsync.sync.TransferState
import com.webdavsync.worker.NotificationAction
import com.webdavsync.worker.NotificationActionRouter
import com.webdavsync.worker.NotificationContentBuilder
import com.webdavsync.worker.NotificationUpdatePolicy
import com.webdavsync.worker.ScheduleReschedule
import com.webdavsync.worker.SyncScheduler
import com.webdavsync.worker.SyncWorker
import com.webdavsync.worker.WorkerDecision
import com.webdavsync.worker.WorkerDeferrals
import com.webdavsync.worker.WorkerGate
import com.webdavsync.worker.WorkerNotificationPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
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
    fun ruleIdentityIgnoresBandwidthLimitOverrides() {
        val base = rule()
        val limited = base.copy(
            uploadLimitKiBps = 512,
            downloadLimitKiBps = 0,
            meteredUploadLimitKiBps = 128,
            meteredDownloadLimitKiBps = 64,
        )
        assertTrue(RuleIdentity.sameIdentity(base, limited))
        assertTrue(RuleIdentity.sameIdentity(limited, base.copy(uploadLimitKiBps = 0)))
        assertTrue(RuleIdentity.sameIdentity(limited, limited.copy(meteredDownloadLimitKiBps = null)))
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
        // Automation requests are independent accepted work items: busy must
        // never become SUCCESS and drop the request, no matter the attempt.
        assertEquals(WorkerDecision.Outcome.RETRY, WorkerDecision.decide(busy, 0, automation = true))
        assertEquals(WorkerDecision.Outcome.RETRY, WorkerDecision.decide(busy, 2, automation = true))
        assertEquals(WorkerDecision.Outcome.RETRY, WorkerDecision.decide(busy, 100, automation = true))
        // Real sync errors remain bounded but cannot cancel other independent
        // automation work items.
        assertEquals(WorkerDecision.Outcome.FAILURE, WorkerDecision.decide(failed, 2, automation = true))
        // Battery deferral: retry twice then let the next period run.
        assertEquals(WorkerDecision.Outcome.RETRY, WorkerDecision.decideDeferred(0))
        assertEquals(WorkerDecision.Outcome.RETRY, WorkerDecision.decideDeferred(1))
        assertEquals(WorkerDecision.Outcome.FAILURE, WorkerDecision.decideDeferred(2))
    }

    @Test
    fun workerDecisionTreatsSafetyBlockedRunAsSuccessWithoutRetryOrFlood() {
        val blocked = RunSummary(
            safetyBlocked = true,
            safetyReason = "MASS_DELETE_PERCENT",
            safetyDeleteCount = 6,
            safetyTotalCount = 10,
            safetyPercent = 60.0,
            safetyFingerprint = "fp",
            safetyMessage = "Sync blocked by safety brake: 6 deletions (60% of 10 items)",
            safetyRuleId = "r1",
        )
        assertEquals(WorkerDecision.Outcome.SUCCESS, WorkerDecision.decide(blocked, 0))
        assertEquals(WorkerDecision.Outcome.SUCCESS, WorkerDecision.decide(blocked, 2))
        // Mixed safety-blocked + retryable errors must not suppress retries.
        assertEquals(
            WorkerDecision.Outcome.RETRY,
            WorkerDecision.decide(blocked.copy(errors = 2), 0),
        )
        assertEquals(
            WorkerDecision.Outcome.RETRY,
            WorkerDecision.decide(blocked.copy(errors = 2), 1),
        )
        assertEquals(
            WorkerDecision.Outcome.FAILURE,
            WorkerDecision.decide(blocked.copy(errors = 2), 2),
        )
        assertEquals(
            WorkerDecision.Outcome.SUCCESS,
            WorkerDecision.decide(blocked.copy(errors = 2, uploaded = 1), 0),
        )
        assertTrue(
            WorkerNotificationPolicy.shouldNotify(
                listOf(rule().copy(perFolderConditions = true, notifyErrors = true)),
                blocked,
            ),
        )
        val content = NotificationContentBuilder.buildResult(blocked, hideContent = false)
        assertTrue(content.title.contains("needs attention"))
        assertTrue(content.text.contains("Blocked by safety brake"))
        assertTrue(content.actions.none { it.name == "RETRY" })
    }

    @Test
    fun workerApprovalParserBoundsNonceFieldsAndLifetime() {
        val now = 1_000_000L
        val fp = "a".repeat(64)
        val valid = SafetyApproval.parse("r1", fp, now + 60_000L, "nonce-1", now)
        assertNotNull(valid)
        assertEquals("r1", valid!!.ruleId)
        assertEquals(fp, valid.fingerprint)
        assertEquals(now + 60_000L, valid.expiresAtEpochMs)
        assertEquals("nonce-1", valid.nonce)
        assertNull(SafetyApproval.parse("r1", fp, now + SafetyApproval.MAX_TTL_MS + 1L, "n", now))
        assertNull(SafetyApproval.parse("r1", fp, now, "n", now))
        assertNull(SafetyApproval.parse("r1", fp, now - 1L, "n", now))
        assertNull(SafetyApproval.parse("r1", fp, now + 60_000L, null, now))
        assertNull(SafetyApproval.parse("r1", fp, now + 60_000L, "   ", now))
        assertNull(SafetyApproval.parse("r".repeat(201), fp, now + 60_000L, "n", now))
        assertNull(SafetyApproval.parse("r1", "f".repeat(129), now + 60_000L, "n", now))
        assertNull(SafetyApproval.parse("r1", fp, now + 60_000L, "n".repeat(129), now))
        assertEquals("safety_approval_nonce", SyncWorker.KEY_SAFETY_NONCE)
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

    // ---- v0.7 Phase 4a notifications / pause-cancel worker policy ----------

    @Test
    fun workerDecisionTreatsPausedAndCancelledRunsAsSuccess() {
        assertEquals(
            WorkerDecision.Outcome.SUCCESS,
            WorkerDecision.decide(RunSummary(paused = true, errors = 2), runAttemptCount = 0),
        )
        assertEquals(
            WorkerDecision.Outcome.SUCCESS,
            WorkerDecision.decide(RunSummary(cancelled = true, errors = 2), runAttemptCount = 2),
        )
        assertEquals(
            WorkerDecision.Outcome.SUCCESS,
            WorkerDecision.decide(RunSummary(paused = true, uploaded = 0, errors = 0), runAttemptCount = 2),
        )
        assertEquals(
            WorkerDecision.Outcome.SUCCESS,
            WorkerDecision.decide(RunSummary(cancelled = true, uploaded = 1), runAttemptCount = 2),
        )
    }

    @Test
    fun notificationProgressShowsCountsSpeedEtaPathAndPauseCancelActions() {
        val snapshot = SyncProgressSnapshot(
            phase = SyncPhase.UPLOADING,
            ruleId = "r1",
            ruleName = "Private Rule",
            currentRelativePath = "secret/folder/private.txt",
            currentRuleIndex = 1,
            rulesTotal = 2,
            queuedRules = 1,
            filesCompleted = 1,
            filesTotal = 3,
            bytesTransferred = 1_500L,
            bytesTotal = 3_000L,
            currentFileBytes = 500L,
            currentFileTotal = 1_000L,
            speedBytesPerSec = 1_024L,
            etaSeconds = 2L,
            errors = 1,
        )
        val content = NotificationContentBuilder.buildProgress(snapshot, hideContent = false)
        assertEquals(NotificationContentBuilder.PROGRESS_CHANNEL_ID, content.channelId)
        assertEquals(NotificationContentBuilder.PROGRESS_NOTIFICATION_ID, content.notificationId)
        assertTrue(content.title.contains("Uploading secret/folder/private.txt"))
        assertTrue(content.text.contains("Rule 1/2"))
        assertTrue(content.text.contains("1 queued"))
        assertTrue(content.text.contains("1/3 files"))
        assertTrue(content.text.contains("ETA 2s"))
        assertTrue(content.text.contains("/s"))
        assertTrue(content.text.contains("errors 1"))
        assertTrue(content.showProgress)
        assertFalse(content.indeterminate)
        assertEquals(1_500L, content.progressCurrent)
        assertEquals(3_000L, content.progressMax)
        assertEquals(listOf(NotificationAction.PAUSE, NotificationAction.CANCEL), content.actions)
        assertTrue(content.ongoing)
        assertFalse(content.autoCancel)
        assertTrue(content.groupKey.startsWith("com.webdavsync.sync.progress"))
    }

    @Test
    fun notificationProgressPrivacyHidesRuleNamesPathsAndUsesGenericTitle() {
        val snapshot = SyncProgressSnapshot(
            phase = SyncPhase.DOWNLOADING,
            ruleId = "secret-rule-id",
            ruleName = "Confidential Project",
            currentRelativePath = "Clients/Acme/merger.pdf",
            currentRuleIndex = 1,
            rulesTotal = 2,
            queuedRules = 1,
            filesCompleted = 2,
            filesTotal = 5,
            bytesTransferred = 200L,
            bytesTotal = 500L,
            speedBytesPerSec = 100L,
            etaSeconds = 3L,
            errors = 1,
        )
        val content = NotificationContentBuilder.buildProgress(snapshot, hideContent = true)
        val allText = listOfNotNull(content.title, content.text, content.bigText).joinToString("\n")
        assertFalse(allText.contains("Confidential"))
        assertFalse(allText.contains("Clients"))
        assertFalse(allText.contains("merger"))
        assertFalse(allText.contains("secret-rule-id"))
        assertTrue(content.title == "Downloading files…")
        assertTrue(content.text.contains("2/5 files"))
        assertTrue(content.text.contains("ETA 3s"))
        assertTrue(content.groupKey == NotificationContentBuilder.progressGroupKey(null))
        assertEquals(listOf(NotificationAction.PAUSE, NotificationAction.CANCEL), content.actions)
        assertEquals(200L, content.progressCurrent)
        assertEquals(500L, content.progressMax)
    }

    @Test
    fun notificationProgressFallsBackToFilesThenIndeterminateWithoutDivideByZero() {
        val scanning = SyncProgressSnapshot(phase = SyncPhase.SCANNING, ruleName = "Scan Me")
        val indeterminate = NotificationContentBuilder.buildProgress(scanning, hideContent = false)
        assertTrue(indeterminate.showProgress)
        assertTrue(indeterminate.indeterminate)
        assertEquals(0L, indeterminate.progressMax)
        assertTrue(indeterminate.text.contains("Scanning"))
        assertEquals(listOf(NotificationAction.PAUSE, NotificationAction.CANCEL), indeterminate.actions)

        val filesOnly = SyncProgressSnapshot(
            phase = SyncPhase.DOWNLOADING,
            filesCompleted = 1,
            filesTotal = 4,
            bytesTransferred = 50L,
            bytesTotal = null,
        )
        val fileBar = NotificationContentBuilder.buildProgress(filesOnly, hideContent = true)
        assertFalse(fileBar.indeterminate)
        assertEquals(1L, fileBar.progressCurrent)
        assertEquals(4L, fileBar.progressMax)

        val zero = SyncProgressSnapshot(
            phase = SyncPhase.UPLOADING,
            filesCompleted = 0,
            filesTotal = 0,
            bytesTransferred = 0L,
            bytesTotal = 0L,
        )
        val zeroContent = NotificationContentBuilder.buildProgress(zero, hideContent = true)
        assertTrue(zeroContent.showProgress)
        assertTrue(zeroContent.indeterminate)
        assertEquals(0L, zeroContent.progressMax)
    }

    @Test
    fun notificationPausedAndCancelledContentOfferCorrectActionsAndIds() {
        val pausedSnapshot = SyncProgressSnapshot(
            phase = SyncPhase.PAUSED,
            ruleId = "r1",
            ruleName = "Rule One",
            currentRelativePath = "a.txt",
            filesCompleted = 1,
            filesTotal = 2,
            bytesTransferred = 10L,
            bytesTotal = 20L,
        )
        val paused = NotificationContentBuilder.buildProgress(pausedSnapshot, hideContent = false)
        assertEquals(SyncPhase.PAUSED, pausedSnapshot.phase)
        assertEquals(NotificationContentBuilder.PAUSED_NOTIFICATION_ID, paused.notificationId)
        assertEquals("Sync paused: Rule One", paused.title)
        assertTrue(paused.text.contains("Paused"))
        assertEquals(listOf(NotificationAction.RESUME, NotificationAction.CANCEL), paused.actions)
        assertTrue(paused.ongoing)
        assertFalse(paused.autoCancel)
        assertTrue(paused.showProgress)
        assertEquals(10L, paused.progressCurrent)
        assertEquals(20L, paused.progressMax)

        val hiddenPaused = NotificationContentBuilder.buildProgress(pausedSnapshot, hideContent = true)
        assertFalse(hiddenPaused.title.contains("Rule One"))
        assertFalse(hiddenPaused.text.contains("a.txt"))
        assertEquals("Sync paused", hiddenPaused.title)

        val cancelledSnapshot = pausedSnapshot.copy(phase = SyncPhase.CANCELLED, currentRelativePath = null)
        val cancelled = NotificationContentBuilder.buildProgress(cancelledSnapshot, hideContent = false)
        assertTrue(cancelled.actions.isEmpty())
        assertFalse(cancelled.showProgress)
        assertFalse(cancelled.ongoing)
        assertTrue(cancelled.autoCancel)
        assertEquals("Sync cancelled: Rule One", cancelled.title)
        assertEquals(NotificationContentBuilder.PROGRESS_NOTIFICATION_ID, cancelled.notificationId)
    }

    @Test
    fun notificationDeletingPhaseIsDistinctFromUploadAndDownload() {
        val deleting = SyncProgressSnapshot(
            phase = SyncPhase.DELETING,
            ruleId = "r1",
            ruleName = "Rule One",
            currentRelativePath = "obsolete.txt",
            filesCompleted = 1,
            filesTotal = 3,
        )
        val content = NotificationContentBuilder.buildProgress(deleting, hideContent = false)
        assertEquals(SyncPhase.DELETING, deleting.phase)
        assertEquals("Deleting obsolete.txt", content.title)
        assertTrue(content.text.contains("Deleting obsolete.txt"))
        assertFalse(content.title.contains("Uploading"))
        assertFalse(content.title.contains("Downloading"))
        assertEquals(listOf(NotificationAction.PAUSE, NotificationAction.CANCEL), content.actions)
        assertTrue(content.showProgress)
        assertTrue(content.ongoing)
        val hidden = NotificationContentBuilder.buildProgress(deleting, hideContent = true)
        assertEquals("Deleting files…", hidden.title)
        assertFalse(hidden.title.contains("obsolete"))
    }

    @Test
    fun pausedAndProgressNotificationsCancelStaleSlotIdsExplicitly() {
        val pausedSnapshot = SyncProgressSnapshot(phase = SyncPhase.PAUSED, ruleName = "Rule")
        val paused = NotificationContentBuilder.buildProgress(pausedSnapshot, hideContent = false)
        assertEquals(NotificationContentBuilder.PAUSED_NOTIFICATION_ID, paused.notificationId)
        assertEquals(
            listOf(NotificationContentBuilder.PROGRESS_NOTIFICATION_ID),
            NotificationContentBuilder.staleNotificationIdsFor(paused),
        )
        val uploading = SyncProgressSnapshot(phase = SyncPhase.UPLOADING, ruleName = "Rule")
        val progress = NotificationContentBuilder.buildProgress(uploading, hideContent = false)
        assertEquals(NotificationContentBuilder.PROGRESS_NOTIFICATION_ID, progress.notificationId)
        assertEquals(
            listOf(NotificationContentBuilder.PAUSED_NOTIFICATION_ID),
            NotificationContentBuilder.staleNotificationIdsFor(progress),
        )
        val result = NotificationContentBuilder.buildResult(RunSummary(uploaded = 1), hideContent = false)
        assertTrue(NotificationContentBuilder.staleNotificationIdsFor(result).isEmpty())
    }

    @Test
    fun notificationUpdatePolicySuppressesProgressAfterCancelTerminalAndBackground() {
        val uploading = SyncProgressSnapshot(phase = SyncPhase.UPLOADING, ruleName = "Rule")
        assertTrue(
            NotificationUpdatePolicy.shouldPostProgress(
                uploading, controlCancelled = false, updatesAllowed = true,
                foreground = true, registered = true,
            ),
        )
        // Cancel is terminal: no non-terminal progress updates after cancel.
        assertFalse(
            NotificationUpdatePolicy.shouldPostProgress(
                uploading, controlCancelled = true, updatesAllowed = true,
                foreground = true, registered = true,
            ),
        )
        assertFalse(
            NotificationUpdatePolicy.shouldPostProgress(
                uploading.copy(phase = SyncPhase.CANCELLED), controlCancelled = false,
                updatesAllowed = true, foreground = true, registered = true,
            ),
        )
        assertFalse(
            NotificationUpdatePolicy.shouldPostProgress(
                uploading.copy(phase = SyncPhase.PAUSED), controlCancelled = false,
                updatesAllowed = true, foreground = true, registered = true,
            ),
        )
        assertFalse(
            NotificationUpdatePolicy.shouldPostProgress(
                uploading, controlCancelled = false, updatesAllowed = false,
                foreground = true, registered = true,
            ),
        )
        assertFalse(
            NotificationUpdatePolicy.shouldPostProgress(
                uploading, controlCancelled = false, updatesAllowed = true,
                foreground = false, registered = true,
            ),
        )
        assertFalse(
            NotificationUpdatePolicy.shouldPostProgress(
                uploading, controlCancelled = false, updatesAllowed = true,
                foreground = true, registered = false,
            ),
        )
    }

    @Test
    fun retryWorkPolicyUsesManualBypassAndImmediateConstraints() {
        val policy = SyncScheduler.RETRY_WORK_POLICY
        assertEquals("manual", SyncWorker.KEY_MANUAL)
        assertEquals("retry", SyncWorker.KEY_RETRY)
        assertTrue(policy.manualInput)
        assertTrue(policy.retryInput)
        assertTrue("retry must not require UNMETERED", policy.requireNetworkConnected)
        assertFalse("retry must not require charging", policy.requiresCharging)
        assertTrue(policy.requiresStorageNotLow)
        assertEquals(
            mapOf(SyncWorker.KEY_MANUAL to true, SyncWorker.KEY_RETRY to true),
            SyncScheduler.retryInputFlags(policy),
        )
        assertEquals(
            TransferSource.RETRY,
            TransferSource.fromWorkerFlags(policy.manualInput, policy.retryInput),
        )

        // Manual/retry bypasses the scheduled gate entirely; scheduled runs use it.
        assertFalse(WorkerGate.requiresScheduleGate(manual = true))
        assertTrue(WorkerGate.requiresScheduleGate(manual = false))

        // A manual-only rule (and a deferred paused rule) is blocked by the
        // scheduled gate, which is exactly why Retry/Resume must set KEY_MANUAL.
        val manualOnly = rule("manual").copy(perFolderConditions = true, scheduleHours = 0)
        val deferred = rule("deferred").copy(
            perFolderConditions = true,
            scheduleHours = 4,
            pauseInPowerSave = true,
        )
        val gate = WorkerGate.evaluate(
            rules = listOf(manualOnly, deferred),
            logs = emptyList(),
            settings = AppSettings(scheduleHours = 0),
            batteryPercent = 80,
            charging = false,
            network = RuleConditions.NetworkSnapshot(
                connected = true, unmetered = true, powerSave = true,
            ),
            nowMs = 100_000_000_000L,
            zone = ZoneOffset.UTC,
        )
        assertFalse("scheduled gate must block manual-only/deferred", gate.hasEligible)
        // Deferred rule is blocked; MANUAL_ONLY is a routine state (no deferral log).
        assertEquals(1, gate.blocked.size)
        assertEquals("deferred", gate.blocked.single().first.id)
        assertEquals(RuleConditions.Status.MANUAL_ONLY, WorkerGate.evaluate(
            rules = listOf(manualOnly),
            logs = emptyList(),
            settings = AppSettings(scheduleHours = 0),
            batteryPercent = 80,
            charging = false,
            network = RuleConditions.NetworkSnapshot(connected = true, unmetered = true),
            nowMs = 100_000_000_000L,
            zone = ZoneOffset.UTC,
        ).let { decision ->
            // Evaluate status via blocked/eligible omission: neither eligible nor
            // a transient deferral -> routine not-due state.
            when {
                decision.hasEligible -> RuleConditions.Status.ELIGIBLE
                else -> RuleConditions.status(
                    rule = manualOnly,
                    settings = AppSettings(scheduleHours = 0),
                    lastRunAtMs = null,
                    nowMs = 100_000_000_000L,
                    batteryPercent = 80,
                    charging = false,
                    network = RuleConditions.NetworkSnapshot(connected = true, unmetered = true),
                    zone = ZoneOffset.UTC,
                )
            }
        })
        // With the manual flag set, SyncWorker skips this gate and runs all
        // enabled rules (including previously paused/failed/manual-only ones).
        assertFalse(WorkerGate.requiresScheduleGate(manual = policy.manualInput))

        // A rule whose last run errored recently is NOT_DUE by schedule; an
        // explicit Retry/Resume manual run still bypasses that gate.
        val now = 100_000_000_000L
        val errorRule = rule("errored").copy(perFolderConditions = true, scheduleHours = 4)
        val errorLog = SyncLogEntry(
            id = "e1",
            timestampEpochMs = now - 60_000L,
            title = "Sync failed: errored",
            message = "boom",
            success = false,
            outcome = LogOutcome.ERROR,
            ruleId = "errored",
        )
        val errorGate = WorkerGate.evaluate(
            rules = listOf(errorRule),
            logs = listOf(errorLog),
            settings = AppSettings(scheduleHours = 0),
            batteryPercent = 80,
            charging = false,
            network = RuleConditions.NetworkSnapshot(connected = true, unmetered = true),
            nowMs = now,
            zone = ZoneOffset.UTC,
        )
        assertFalse("recent error run is NOT_DUE for scheduled gate", errorGate.hasEligible)
        assertTrue(errorGate.blocked.isEmpty())
        assertFalse(WorkerGate.requiresScheduleGate(manual = policy.manualInput))
    }

    @Test
    fun notificationActionRouterMapsPauseResumeCancelRetryAndAbsentRuns() {
        assertEquals(
            NotificationActionRouter.Effect.PAUSE_ACTIVE,
            NotificationActionRouter.decide(NotificationAction.PAUSE, TransferState.RUNNING),
        )
        assertEquals(
            NotificationActionRouter.Effect.PAUSE_ACTIVE,
            NotificationActionRouter.decide(NotificationAction.PAUSE, TransferState.PAUSED),
        )
        assertEquals(
            NotificationActionRouter.Effect.PAUSE_ACTIVE,
            NotificationActionRouter.decide(NotificationAction.PAUSE, TransferState.IDLE),
        )
        assertEquals(
            NotificationActionRouter.Effect.NONE,
            NotificationActionRouter.decide(NotificationAction.PAUSE, TransferState.CANCELLED),
        )
        assertEquals(
            NotificationActionRouter.Effect.NONE,
            NotificationActionRouter.decide(NotificationAction.PAUSE, null),
        )
        assertEquals(
            NotificationActionRouter.Effect.RESUME_ACTIVE,
            NotificationActionRouter.decide(NotificationAction.RESUME, TransferState.PAUSED),
        )
        assertEquals(
            NotificationActionRouter.Effect.ACTIVE_NOOP,
            NotificationActionRouter.decide(NotificationAction.RESUME, TransferState.RUNNING),
        )
        assertEquals(
            NotificationActionRouter.Effect.ENQUEUE_IMMEDIATE,
            NotificationActionRouter.decide(NotificationAction.RESUME, null),
        )
        assertEquals(
            NotificationActionRouter.Effect.ENQUEUE_IMMEDIATE,
            NotificationActionRouter.decide(NotificationAction.RESUME, TransferState.CANCELLED),
        )
        assertEquals(
            NotificationActionRouter.Effect.ENQUEUE_IMMEDIATE,
            NotificationActionRouter.decide(NotificationAction.RETRY, TransferState.RUNNING),
        )
        assertEquals(
            NotificationActionRouter.Effect.CANCEL_ACTIVE,
            NotificationActionRouter.decide(NotificationAction.CANCEL, null),
        )
        assertEquals(
            NotificationActionRouter.Effect.NONE,
            NotificationActionRouter.decide(NotificationAction.CONFLICT_REVIEW, TransferState.RUNNING),
        )
    }

    @Test
    fun notificationCancelActionPreservesRunningRetryWorkerCooperatively() {
        // Active retry: cooperative cancel only; WorkManager work is NOT cancelled
        // (cancelUniqueWork would abort the running coroutine mid-transfer).
        val retryRunning = NotificationActionRouter.decideCancel(
            activeState = TransferState.RUNNING,
            activeSource = TransferSource.RETRY,
        )
        assertTrue(retryRunning.requestCancel)
        assertFalse(retryRunning.cancelRetryWork)
        val retryPaused = NotificationActionRouter.decideCancel(
            activeState = TransferState.PAUSED,
            activeSource = TransferSource.RETRY,
        )
        assertTrue(retryPaused.requestCancel)
        assertFalse(retryPaused.cancelRetryWork)
        val retryAlreadyCancelled = NotificationActionRouter.decideCancel(
            activeState = TransferState.CANCELLED,
            activeSource = TransferSource.RETRY,
        )
        assertTrue(retryAlreadyCancelled.requestCancel)
        assertFalse(retryAlreadyCancelled.cancelRetryWork)

        // Active periodic/manual run: cooperative cancel + pending retry work cancel.
        for (source in listOf(TransferSource.PERIODIC, TransferSource.MANUAL)) {
            val plan = NotificationActionRouter.decideCancel(
                activeState = TransferState.RUNNING,
                activeSource = source,
            )
            assertTrue("active $source should request cancel", plan.requestCancel)
            assertTrue("active $source may cancel pending retry work", plan.cancelRetryWork)
        }

        // No active run: no control to cancel, but pending retry work is cancelled.
        val absent = NotificationActionRouter.decideCancel(activeState = null, activeSource = null)
        assertFalse(absent.requestCancel)
        assertTrue(absent.cancelRetryWork)
        val noControlEvenWithSource = NotificationActionRouter.decideCancel(
            activeState = null,
            activeSource = TransferSource.RETRY,
        )
        assertFalse(noControlEvenWithSource.requestCancel)
        assertTrue(noControlEvenWithSource.cancelRetryWork)
    }

    @Test
    fun pausedCardCancelPlanDismissesNotificationAndUsesSafeRetryGuard() {
        val absent = NotificationActionRouter.decidePausedCardCancel(
            activeState = null,
            activeSource = null,
        )
        assertTrue(absent.dismissPausedNotification)
        assertTrue(absent.cancelRetryWork)

        val retainedPausedRetry = NotificationActionRouter.decidePausedCardCancel(
            activeState = null,
            activeSource = TransferSource.RETRY,
        )
        assertTrue(retainedPausedRetry.dismissPausedNotification)
        assertTrue("no active retry worker -> pending retry work may be cancelled", retainedPausedRetry.cancelRetryWork)

        // Same safe guard as receiver: an actively running retry worker must
        // never have its unique work cancelled (cooperative cancel only).
        val activeRetry = NotificationActionRouter.decidePausedCardCancel(
            activeState = TransferState.RUNNING,
            activeSource = TransferSource.RETRY,
        )
        assertTrue(activeRetry.dismissPausedNotification)
        assertFalse(activeRetry.cancelRetryWork)
    }

    @Test
    fun activeTransferControlReleaseIfOwnerNeverReleasesOtherRun() {
        ActiveTransferControl.clearAll()
        val first = TransferControl()
        val second = TransferControl()
        assertTrue(ActiveTransferControl.registerIfAbsent(first, TransferSource.RETRY))
        assertFalse(ActiveTransferControl.releaseIfOwner(second))
        assertEquals(first, ActiveTransferControl.current())
        assertTrue(ActiveTransferControl.releaseIfOwner(first))
        assertNull(ActiveTransferControl.current())
        assertFalse(ActiveTransferControl.releaseIfOwner(first))
        ActiveTransferControl.clearAll()
    }

    @Test
    fun cooperativeCancelOutcomeIsSuccessNotSystemStop() {
        // Cancelled summary maps to SUCCESS even after retries/errors; no
        // system-stop failure path is triggered for cooperative cancel.
        assertEquals(
            WorkerDecision.Outcome.SUCCESS,
            WorkerDecision.decide(RunSummary(cancelled = true, errors = 3), runAttemptCount = 2),
        )
        assertFalse(
            WorkerNotificationPolicy.shouldNotify(
                listOf(rule("global")),
                RunSummary(cancelled = true, errors = 1),
            ),
        )
    }

    @Test
    fun notificationActionReceiverIsDeclaredNonExportedInManifest() {
        val candidates = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
        )
        val manifest = candidates.firstOrNull { it.isFile }
        assertTrue("AndroidManifest.xml not found", manifest != null)
        val text = manifest!!.readText()
        val receiverDecl = Regex(
            """<receiver\s+[^>]*android:name="\.worker\.SyncNotificationActionReceiver"[^>]*>""",
            RegexOption.DOT_MATCHES_ALL,
        ).find(text)?.value
        assertTrue("receiver declaration missing", receiverDecl != null)
        assertTrue("notification receiver must be exported=false", receiverDecl!!.contains("android:exported=\"false\""))
        assertTrue(receiverDecl.contains("android:enabled=\"true\""))
    }

    @Test
    fun notificationResultSummaryPreservesCountsAndAddsReviewRetryHintsAndPrivacy() {
        val clean = RunSummary(uploaded = 2, downloaded = 1)
        val cleanContent = NotificationContentBuilder.buildResult(
            clean, hideContent = false, ruleId = null, ruleName = "Secret Rule",
        )
        assertEquals(NotificationContentBuilder.RESULT_CHANNEL_ID, cleanContent.channelId)
        assertEquals(NotificationContentBuilder.RESULT_SUMMARY_NOTIFICATION_ID, cleanContent.notificationId)
        assertTrue(cleanContent.groupSummary)
        assertTrue(cleanContent.title.contains("finished"))
        assertTrue(cleanContent.title.contains("Secret Rule"))
        assertTrue(cleanContent.text.contains("Uploaded 2, downloaded 1"))
        assertTrue(cleanContent.actions.isEmpty())
        assertFalse(cleanContent.silent)
        assertTrue(cleanContent.autoCancel)

        val problem = RunSummary(uploaded = 1, downloaded = 0, conflicts = 2, errors = 3, deletedExpired = 1)
        val problemContent = NotificationContentBuilder.buildResult(
            problem, hideContent = false, ruleId = "rule-a", ruleName = "Private Rule",
        )
        assertTrue(problemContent.title.contains("needs attention"))
        assertTrue(problemContent.title.contains("Private Rule"))
        assertTrue(problemContent.text.contains("conflicts 2"))
        assertTrue(problemContent.text.contains("errors 3"))
        assertTrue(problemContent.text.contains("expired-deleted 1"))
        assertEquals(
            listOf(NotificationAction.CONFLICT_REVIEW, NotificationAction.RETRY),
            problemContent.actions,
        )
        assertTrue(problemContent.errorRemediationHint!!.contains("Logs"))
        assertTrue(problemContent.bigText!!.contains(problemContent.text))
        assertTrue(problemContent.bigText!!.contains(problemContent.errorRemediationHint!!))
        assertEquals(NotificationContentBuilder.resultNotificationId("rule-a"), problemContent.notificationId)
        assertFalse(problemContent.groupSummary)

        val hidden = NotificationContentBuilder.buildResult(
            problem, hideContent = true, ruleId = "rule-a", ruleName = "Private Rule",
        )
        val hiddenText = listOfNotNull(hidden.title, hidden.text, hidden.bigText).joinToString("\n")
        assertFalse(hiddenText.contains("Private Rule"))
        assertTrue(hidden.title == "WebDAV Sync needs attention")
        assertTrue(hidden.text.contains("errors 3"))
        assertEquals(
            listOf(NotificationAction.CONFLICT_REVIEW, NotificationAction.RETRY),
            hidden.actions,
        )

        val conflictOnly = NotificationContentBuilder.buildResult(RunSummary(conflicts = 1), hideContent = true)
        assertEquals(listOf(NotificationAction.CONFLICT_REVIEW), conflictOnly.actions)
        val errorOnly = NotificationContentBuilder.buildResult(RunSummary(errors = 1), hideContent = true)
        assertEquals(listOf(NotificationAction.RETRY), errorOnly.actions)
        assertTrue(errorOnly.bigText!!.contains("Logs"))
    }

    @Test
    fun notificationIdsGroupsActionsAndWireValuesAreUniqueStableAndSafe() {
        val idA = NotificationContentBuilder.resultNotificationId("rule-a")
        val idB = NotificationContentBuilder.resultNotificationId("rule-b")
        assertEquals(idA, NotificationContentBuilder.resultNotificationId("rule-a"))
        assertTrue(idA != idB)
        assertTrue(idA != NotificationContentBuilder.PROGRESS_NOTIFICATION_ID)
        assertTrue(idA != NotificationContentBuilder.RESULT_SUMMARY_NOTIFICATION_ID)
        assertEquals(
            NotificationContentBuilder.RESULT_SUMMARY_NOTIFICATION_ID,
            NotificationContentBuilder.resultNotificationId(null),
        )
        assertEquals(
            NotificationContentBuilder.resultGroupKey("rule-a"),
            NotificationContentBuilder.resultGroupKey("rule-a"),
        )
        assertTrue(
            NotificationContentBuilder.resultGroupKey("rule-a") !=
                NotificationContentBuilder.resultGroupKey("rule-b"),
        )
        assertTrue(NotificationContentBuilder.progressGroupKey("rule-a") !=
            NotificationContentBuilder.progressGroupKey(null))

        for (action in NotificationAction.entries) {
            assertEquals(action, NotificationAction.fromWire(action.wireValue))
            assertTrue(action.wireValue.startsWith("com.webdavsync.action."))
            assertTrue(action.label.isNotBlank())
        }
        assertNull(NotificationAction.fromWire("com.webdavsync.action.UNKNOWN"))
        assertNull(NotificationAction.fromWire(null))
        assertEquals("com.webdavsync.action.SYNC_PAUSE", NotificationAction.PAUSE.wireValue)
        assertEquals("com.webdavsync.action.SYNC_RESUME", NotificationAction.RESUME.wireValue)
        assertEquals("com.webdavsync.action.SYNC_CANCEL", NotificationAction.CANCEL.wireValue)
        assertEquals("com.webdavsync.action.SYNC_RETRY", NotificationAction.RETRY.wireValue)
    }

    @Test
    fun workerNotificationPolicyPreservesPerRuleFlagsAndSuppressesStoppedRuns() {
        val global = rule("global")
        val perFolderOn = rule("on").copy(
            perFolderConditions = true,
            notifySuccess = true,
            notifyChanges = true,
            notifyErrors = true,
        )
        val perFolderOff = rule("off").copy(
            perFolderConditions = true,
            notifySuccess = false,
            notifyChanges = false,
            notifyErrors = false,
        )
        assertTrue(WorkerNotificationPolicy.shouldNotify(listOf(global), RunSummary(uploaded = 1)))
        assertTrue(WorkerNotificationPolicy.shouldNotify(listOf(global), RunSummary(errors = 1)))
        assertFalse(WorkerNotificationPolicy.shouldNotify(listOf(perFolderOff), RunSummary(uploaded = 1)))
        assertFalse(WorkerNotificationPolicy.shouldNotify(listOf(perFolderOff), RunSummary(errors = 2)))
        assertTrue(WorkerNotificationPolicy.shouldNotify(listOf(perFolderOn), RunSummary(errors = 1)))
        assertTrue(WorkerNotificationPolicy.shouldNotify(listOf(perFolderOn), RunSummary(downloaded = 1)))
        assertTrue(WorkerNotificationPolicy.shouldNotify(listOf(perFolderOn), RunSummary()))
        // A global (non-per-folder) enabled rule still allows the app summary.
        assertTrue(WorkerNotificationPolicy.shouldNotify(listOf(global, perFolderOff), RunSummary(errors = 1)))
        // Paused/cancelled/overlapping-busy runs do not post completion summaries.
        assertFalse(WorkerNotificationPolicy.shouldNotify(listOf(global), RunSummary(paused = true)))
        assertFalse(WorkerNotificationPolicy.shouldNotify(listOf(global), RunSummary(cancelled = true)))
        assertFalse(WorkerNotificationPolicy.shouldNotify(listOf(global), RunSummary(skippedBusy = true)))

        val changesOnly = rule("changes").copy(
            perFolderConditions = true,
            notifySuccess = false,
            notifyChanges = true,
            notifyErrors = false,
        )
        assertTrue(WorkerNotificationPolicy.shouldNotify(listOf(changesOnly), RunSummary(uploaded = 1)))
        assertFalse(WorkerNotificationPolicy.shouldNotify(listOf(changesOnly), RunSummary()))
        assertNoticeRetryWorkNameIsDistinct()
    }

    @Test
    fun workerMeteredNetworkHintFallbackAndLiveSnapshotPrecedence() {
        assertEquals("metered_network", SyncWorker.KEY_METERED_NETWORK)
        val wifi = RuleConditions.NetworkSnapshot(connected = true, unmetered = true, metered = false)
        val mobile = RuleConditions.NetworkSnapshot(connected = true, unmetered = false, metered = true)
        val conflicting = RuleConditions.NetworkSnapshot(connected = true, unmetered = true, metered = true)
        val unavailable = RuleConditions.NetworkSnapshot(connected = false)

        // Live connected snapshot always wins over the UI/manual-sync hint.
        assertFalse(SyncWorker.resolveMeteredNetwork(wifi, inputHint = true))
        assertTrue(SyncWorker.resolveMeteredNetwork(mobile, inputHint = false))
        assertTrue(SyncWorker.resolveMeteredNetwork(conflicting, inputHint = false))
        // No live network/capabilities -> hint fallback, else conservative metered.
        assertFalse(SyncWorker.resolveMeteredNetwork(unavailable, inputHint = false))
        assertTrue(SyncWorker.resolveMeteredNetwork(unavailable, inputHint = true))
        assertTrue(SyncWorker.resolveMeteredNetwork(unavailable, inputHint = null))
    }

    private fun assertNoticeRetryWorkNameIsDistinct() {
        assertTrue(SyncScheduler.RETRY_WORK_NAME.isNotBlank())
        assertTrue(SyncScheduler.RETRY_WORK_NAME != SyncScheduler.CATCH_UP_WORK_NAME)
        assertTrue(SyncScheduler.RETRY_WORK_NAME != SyncScheduler.PERIODIC_WORK_NAME)
        assertEquals("webdav-sync-retry", SyncScheduler.RETRY_WORK_NAME)
    }
}
