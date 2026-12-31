package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.ConflictInfo
import com.webdavsync.data.FolderRule
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.sync.TransferOutcome
import com.webdavsync.sync.TransferErrorClass
import com.webdavsync.sync.TransferDirection
import com.webdavsync.sync.SyncMetrics
import com.webdavsync.data.TransferDiagnosticEntry
import com.webdavsync.data.SyncRunMetric
import com.webdavsync.sync.LogRedactionLevel
import com.webdavsync.ui.SecurityUi
import com.webdavsync.ui.SyncPresentation
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityUiTest {

    private val logMessage = """
        Uploaded docs/Report.pdf and /storage/emulated/0/TaxReturn.pdf for alice_cloud on HomeWiFi
        via https://alice_cloud:s3cretPass@dav.example.com/remote.php/dav/files/alice_cloud/docs/Report.pdf?token=querySecret123
        home server Home NAS email alice@example.com
        Authorization: Bearer abcdefghijklmnop1234567890
        password=hunter2
        cipher=ENC_PASS_CIPHER
        -----BEGIN PRIVATE KEY-----
        MIIESecretBodyLine
        -----END PRIVATE KEY-----
    """.trimIndent()

    private fun state(level: String = "PATHS"): AppState = AppState(
        profiles = listOf(
            ServerProfile(
                id = "p1",
                name = "Home NAS",
                baseUrl = "https://dav.example.com/remote.php/dav/files/alice_cloud",
                username = "alice_cloud",
                encryptedPassword = "ENC_PASS_CIPHER",
                proxyHost = "proxy.internal",
                proxyUsername = "proxyuser",
                encryptedProxyPassword = "ENC_PROXY_CIPHER",
            ),
        ),
        rules = listOf(
            FolderRule(
                id = "r1",
                profileId = "p1",
                name = "Photos Backup",
                localTreeUri = "content://tree/primary%3ADCIM",
                localLabel = "DCIM",
                remotePath = "photos/2026",
                allowedWifiNames = listOf("HomeWiFi"),
                encryptedPassphrase = "ENC_RULE_CIPHER",
            ),
        ),
        syncedFiles = listOf(
            SyncedFileRecord(
                localUri = "content://doc/1",
                ruleId = "r1",
                relativePath = "docs/Report.pdf",
                syncedAtEpochMs = 1000L,
                direction = "UPLOAD",
                localSize = 10L,
                remoteSize = 20L,
            ),
            SyncedFileRecord(
                localUri = "content://doc/2",
                ruleId = "r1",
                relativePath = "TaxReturn.pdf",
                syncedAtEpochMs = 1000L,
                direction = "UPLOAD",
                localSize = 5L,
                remoteSize = 6L,
            ),
        ),
        logs = listOf(
            SyncLogEntry(
                id = "l1",
                timestampEpochMs = 1000L,
                title = "Sync: Photos Backup",
                message = logMessage,
                success = false,
                outcome = LogOutcome.CONFLICTS,
                ruleId = "r1",
                conflicts = listOf(ConflictInfo("docs/Report.pdf", 10L, 20L)),
            ),
        ),
        settings = AppSettings(logRedactionLevel = level),
    )

    @Test
    fun redactionLabelsDescriptionsAndLimitsAreAccurate() {
        assertEquals(
            listOf(LogRedactionLevel.NONE, LogRedactionLevel.PATHS, LogRedactionLevel.STRICT),
            SecurityUi.REDACTION_LEVELS,
        )
        val none = SecurityUi.redactionLevelDescription(LogRedactionLevel.NONE)
        assertTrue(none.contains("secrets"))
        assertTrue(none.contains("File paths", ignoreCase = true))
        assertTrue(none.contains("hosts", ignoreCase = true))
        assertTrue(none.contains("usernames", ignoreCase = true))
        val paths = SecurityUi.redactionLevelDescription(LogRedactionLevel.PATHS)
        assertTrue(paths.contains("paths", ignoreCase = true))
        assertTrue(paths.contains("file names", ignoreCase = true))
        assertTrue(paths.contains("hosts", ignoreCase = true))
        assertTrue(
            "PATHS description must not promise rule/profile names stay visible",
            !paths.contains("rule/profile names, hosts and usernames stay visible"),
        )
        assertTrue(paths.contains("may also be hidden", ignoreCase = true))
        val strict = SecurityUi.redactionLevelDescription(LogRedactionLevel.STRICT)
        assertTrue(strict.contains("URLs", ignoreCase = true))
        assertTrue(strict.contains("rule", ignoreCase = true))
        assertTrue(strict.contains("usernames", ignoreCase = true))
        assertTrue(strict.contains("Wi-Fi", ignoreCase = true))
        assertTrue(SecurityUi.redactionLevelLabel(LogRedactionLevel.NONE).contains("secrets"))
        assertEquals("Paths", SecurityUi.redactionLevelLabel(LogRedactionLevel.PATHS))
        assertEquals("Strict", SecurityUi.redactionLevelLabel(LogRedactionLevel.STRICT))
        assertTrue(SecurityUi.REDACTION_LIMITS_NOTE.contains("search", ignoreCase = true))
        assertTrue(SecurityUi.REDACTION_LIMITS_NOTE.contains("Paths"))
        assertTrue(SecurityUi.REDACTION_LIMITS_NOTE.contains("not encryption", ignoreCase = true))
        assertTrue(SecurityUi.REDACTION_LIMITS_NOTE.contains("rule/profile names", ignoreCase = true))
        assertTrue(SecurityUi.REDACTION_LIMITS_NOTE.contains("may still be hidden", ignoreCase = true))
        // Invalid-config guidance is accurate about normalized persisted
        // timeouts and does not promise Settings/save behind the lock gate.
        val invalidGuidance = SecurityUi.INVALID_APP_LOCK_CONFIG_GUIDANCE
        assertTrue(invalidGuidance.contains("invalid", ignoreCase = true))
        assertTrue(invalidGuidance.contains("stays locked"))
        assertTrue(invalidGuidance.contains("normalized", ignoreCase = true))
        assertTrue(invalidGuidance.contains("programmatic", ignoreCase = true))
        assertTrue(invalidGuidance.contains("clear the app's data", ignoreCase = true))
        assertTrue(invalidGuidance.contains("system settings", ignoreCase = true))
        assertFalse(invalidGuidance.contains("re-open", ignoreCase = true))
        assertFalse(invalidGuidance.contains("save valid", ignoreCase = true))
    }

    @Test
    fun parseRedactionLevelIsSafeForLegacyAndCorruptValues() {
        assertEquals("NONE", AppSettings().logRedactionLevel)
        assertEquals(LogRedactionLevel.NONE, SecurityUi.parseRedactionLevel(null))
        assertEquals(LogRedactionLevel.NONE, SecurityUi.parseRedactionLevel(""))
        assertEquals(LogRedactionLevel.NONE, SecurityUi.parseRedactionLevel("   "))
        assertEquals(LogRedactionLevel.NONE, SecurityUi.parseRedactionLevel("none"))
        assertEquals(LogRedactionLevel.PATHS, SecurityUi.parseRedactionLevel(" Paths "))
        assertEquals(LogRedactionLevel.STRICT, SecurityUi.parseRedactionLevel("STRICT"))
        // Unknown/corrupt levels fail closed to PATHS (privacy) instead of crashing.
        assertEquals(LogRedactionLevel.PATHS, SecurityUi.parseRedactionLevel("BOGUS"))
        assertEquals(LogRedactionLevel.PATHS, SecurityUi.parseRedactionLevel("OFF"))
        assertEquals("NONE", SecurityUi.redactionLevelName(AppSettings()))
        assertEquals(
            "STRICT",
            SecurityUi.redactionLevelName(AppSettings(logRedactionLevel = "strict")),
        )
        assertEquals(
            "PATHS",
            SecurityUi.redactionLevelName(AppSettings(logRedactionLevel = "corrupt")),
        )
    }

    @Test
    fun exportedBundleRedactionIsNeverBelowPaths() {
        assertEquals(
            LogRedactionLevel.PATHS,
            SecurityUi.effectiveBundleRedactionLevel(LogRedactionLevel.NONE),
        )
        assertEquals(
            LogRedactionLevel.PATHS,
            SecurityUi.effectiveBundleRedactionLevel(LogRedactionLevel.PATHS),
        )
        assertEquals(
            LogRedactionLevel.STRICT,
            SecurityUi.effectiveBundleRedactionLevel(LogRedactionLevel.STRICT),
        )
    }

    @Test
    fun contextCollectsStateDerivedDictionariesWithoutDecryptingBlobs() {
        val ctx = SecurityUi.redactionContext(state())
        assertEquals(LogRedactionLevel.PATHS, ctx.level)
        assertTrue(ctx.profileNames.contains("Home NAS"))
        assertTrue(ctx.ruleNames.contains("Photos Backup"))
        assertTrue(ctx.sensitiveValues.contains("alice_cloud"))
        assertTrue(ctx.sensitiveValues.contains("proxyuser"))
        assertTrue(ctx.sensitiveValues.contains("HomeWiFi"))
        assertTrue(ctx.sensitiveValues.contains("dav.example.com"))
        assertTrue(ctx.sensitiveValues.contains("proxy.internal"))
        assertTrue(ctx.filePaths.contains("docs/Report.pdf"))
        assertTrue(ctx.filePaths.contains("TaxReturn.pdf"))
        assertTrue(ctx.filePaths.contains("content://doc/1"))
        // Rule folder metadata (raw, decoded and display components) and the
        // non-root profile base-URL path are part of the state-derived paths.
        assertTrue(ctx.filePaths.contains("DCIM"))
        assertTrue(ctx.filePaths.contains("content://tree/primary%3ADCIM"))
        assertTrue(ctx.filePaths.contains("content://tree/primary:DCIM"))
        assertTrue(ctx.filePaths.contains("photos/2026"))
        assertTrue(ctx.filePaths.contains("/remote.php/dav/files/alice_cloud"))
        assertTrue(ctx.filePaths.none { it == "alice_cloud" })
        assertTrue(ctx.knownSecrets.contains("ENC_PASS_CIPHER"))
        assertTrue(ctx.knownSecrets.contains("ENC_RULE_CIPHER"))
        assertTrue(ctx.knownSecrets.contains("ENC_PROXY_CIPHER"))
        // Plaintext is never derived/decrypted from the encrypted blob.
        assertFalse(ctx.knownSecrets.any { it == "s3cretPass" || it == "hunter2" })
        // Context is reusable and matcher warm-up is idempotent.
        ctx.warmUp()
        val once = SecurityUi.redactLogsForDisplay(state().logs, ctx)
        val twice = SecurityUi.redactLogsForDisplay(state().logs, ctx)
        assertEquals(once, twice)
    }

    @Test
    fun displayRedactionAtNoneOnlyRemovesSecrets() {
        val redacted = SecurityUi.redactLogsForDisplay(state("NONE")).single()
        val msg = redacted.message
        // Secrets always gone, even at NONE.
        for (secret in listOf(
            "s3cretPass", "querySecret123", "abcdefghijklmnop1234567890", "hunter2",
            "ENC_PASS_CIPHER", "MIIESecretBodyLine", "BEGIN PRIVATE KEY",
        )) {
            assertFalse("leaked $secret", msg.contains(secret))
        }
        // Paths/names/host/username/SSID/email stay visible at NONE.
        assertTrue(msg.contains("Report.pdf"))
        assertTrue(msg.contains("TaxReturn.pdf"))
        assertTrue(msg.contains("alice_cloud"))
        assertTrue(msg.contains("HomeWiFi"))
        assertTrue(msg.contains("dav.example.com"))
        assertTrue(msg.contains("alice@example.com"))
        assertEquals("Sync: Photos Backup", redacted.title)
        assertEquals("r1", redacted.ruleId)
        assertEquals("docs/Report.pdf", redacted.conflicts.single().relativePath)
    }

    @Test
    fun displayRedactionAtPathsHidesPathsButKeepsHostAndNames() {
        val redacted = SecurityUi.redactLogsForDisplay(state("PATHS")).single()
        val msg = redacted.message
        for (secret in listOf(
            "s3cretPass", "querySecret123", "abcdefghijklmnop1234567890", "hunter2",
            "ENC_PASS_CIPHER", "MIIESecretBodyLine",
        )) {
            assertFalse("leaked $secret", msg.contains(secret))
        }
        assertFalse(msg.contains("Report.pdf"))
        assertFalse(msg.contains("TaxReturn.pdf"))
        assertTrue(msg.contains("<path:"))
        // PATHS keeps host, username and SSID. Rule name "Photos Backup"
        // collides with the rule's remotePath segment "photos" at this level
        // (conservative dictionary over-redaction, matching LogRedaction's
        // existing path-segment behavior); "Backup" remains visible.
        assertTrue(msg.contains("dav.example.com"))
        assertTrue(msg.contains("example.com"))
        assertTrue(msg.contains("alice_cloud"))
        assertTrue(msg.contains("HomeWiFi"))
        assertTrue(redacted.title.startsWith("Sync: "))
        assertTrue(redacted.title.endsWith(" Backup"))
        assertTrue(Regex("""<path:[0-9a-f]{12}>""").containsMatchIn(redacted.title))
        assertEquals("r1", redacted.ruleId)
        assertTrue(redacted.conflicts.single().relativePath.startsWith("<path:"))
    }

    @Test
    fun pathsLevelKeepsRuleAndProfileNamesWhenTheyDoNotCollideWithPathSegments() {
        val base = state("PATHS")
        val nonColliding = base.copy(
            rules = base.rules.map {
                it.copy(name = "Family Archive", remotePath = "travel/2025")
            },
            logs = base.logs.map {
                it.copy(title = "Sync: Family Archive", message = it.message + "\nFamily Archive on Home NAS")
            },
        )
        val redacted = SecurityUi.redactLogsForDisplay(nonColliding).single()
        assertEquals("Sync: Family Archive", redacted.title)
        assertTrue(redacted.message.contains("Family Archive"))
        assertTrue(redacted.message.contains("Home NAS"))
        assertTrue(redacted.message.contains("dav.example.com"))
        assertTrue(redacted.message.contains("alice_cloud"))
        assertTrue(redacted.message.contains("HomeWiFi"))
        // Path metadata from the rule is still hidden.
        assertFalse(redacted.message.contains("travel/2025"))
        assertFalse(redacted.message.contains("2025"))
    }

    @Test
    fun pathsLevelHidesUnsyncedFailedRunPathsAndRuleFolderMetadata() {
        val base = state("PATHS")
        val failed = base.copy(
            syncedFiles = base.syncedFiles.drop(1), // failed-run file not recorded as synced
            logs = listOf(
                SyncLogEntry(
                    id = "failed-1",
                    timestampEpochMs = 2000L,
                    title = "Sync: Photos Backup",
                    message = """
                        Failed upload photos/2026/new-unsynced.jpg from /sdcard/Download/private/notes.txt
                        Folder list failed for DCIM at content://tree/primary%3ADCIM (decoded content://tree/primary:DCIM)
                        Remote path photos/2026 standalone report.pdf and IMG_1234.JPG
                        Spaced report (1).pdf docs/report (1).pdf docs/My Report final.pdf
                        Multi-segment photos/2026/My Report final.pdf C:\Users\A\My Report final.pdf \\server\share\My Report final.pdf a/b/My Report final.pdf
                        URL https://example.com/report (1).pdf and https://example.com/docs/My Report final.pdf
                        Local URI file:///storage/emulated/0/My Report final.pdf
                        Wrapped <docs/My Report final.pdf> and "docs/My Report final.pdf" and docs/Bob's Report.pdf and docs/My "Report final".pdf
                        Windows C:\Users\Alice\Documents\secret.txt and file:///storage/emulated/0/Documents/Report.pdf
                        At/eq /sdcard/Download/photo@2x.png C:\Users\Alice\Documents\report=final.txt photos/icon@2x.png backup=2026.zip
                        Profile base path /remote.php/dav/files/alice_cloud user alice_cloud host dav.example.com handle user@host
                    """.trimIndent(),
                    success = false,
                    outcome = LogOutcome.ERROR,
                    ruleId = "r1",
                ),
            ),
        )
        val rawMessage = failed.logs.single().message
        // Ensure the Windows/file-URI/multi-segment inputs are actually present
        // in the fixture (no vacuous absence assertions).
        for (actualInput in listOf(
            "C:\\Users\\Alice\\Documents\\secret.txt",
            "C:\\Users\\A\\My Report final.pdf",
            "\\\\server\\share\\My Report final.pdf",
            "file:///storage/emulated/0/Documents/Report.pdf",
            "file:///storage/emulated/0/My Report final.pdf",
            "photos/2026/My Report final.pdf",
            "https://example.com/report (1).pdf",
            "docs/Bob's Report.pdf",
            "<docs/My Report final.pdf>",
            "\"docs/My Report final.pdf\"",
        )) {
            assertTrue("fixture missing input [$actualInput]", rawMessage.contains(actualInput))
        }
        val msg = SecurityUi.redactLogsForDisplay(failed).single().message
        for (hidden in listOf(
            "new-unsynced.jpg",
            "photos/2026",
            "/sdcard/Download/private/notes.txt",
            "notes.txt",
            "DCIM",
            "primary%3ADCIM",
            "primary:DCIM",
            "report.pdf",
            "IMG_1234.JPG",
            "report (1).pdf",
            "docs/report (1).pdf",
            "docs/My Report final.pdf",
            "My Report final.pdf",
            "photos/2026/My Report final.pdf",
            "C:\\Users\\A\\My Report final.pdf",
            "\\\\server\\share\\My Report final.pdf",
            "a/b/My Report final.pdf",
            "https://example.com/report (1).pdf",
            "https://example.com/docs/My Report final.pdf",
            "file:///storage/emulated/0/My Report final.pdf",
            "docs/Bob's Report.pdf",
            "Bob's Report",
            "Report final\".pdf",
            "photo@2x.png",
            "/sdcard/Download/photo@2x.png",
            "C:\\Users\\Alice\\Documents\\report=final.txt",
            "report=final.txt",
            "photos/icon@2x.png",
            "backup=2026.zip",
            "C:\\Users\\Alice\\Documents\\secret.txt",
            "secret.txt",
            "file:///storage/emulated/0/Documents/Report.pdf",
            "/remote.php/dav/files/alice_cloud",
        )) {
            assertFalse("leaked $hidden: $msg", msg.contains(hidden, ignoreCase = true))
        }
        assertTrue(msg.contains("<path:"))
        assertTrue("standalone user@host stays non-path prose: $msg", msg.contains("user@host"))
        // Still-visible PATHS values and secrets remain handled.
        assertTrue(msg.contains("dav.example.com"))
        assertTrue(msg.contains("example.com"))
        assertTrue(msg.contains("alice_cloud"))
        assertFalse(msg.contains("Report final\".pdf"))
        assertFalse(msg.contains("s3cretPass"))
        assertEquals(
            msg,
            SecurityUi.redactTextForDisplay(msg, SecurityUi.redactionContext(failed)),
        )
    }

    @Test
    fun displayRedactionAtStrictHidesUrlsHostsNamesUsernamesAndEmails() {
        val redacted = SecurityUi.redactLogsForDisplay(state("STRICT")).single()
        val msg = redacted.message
        val title = redacted.title
        for (hidden in listOf(
            "s3cretPass", "querySecret123", "abcdefghijklmnop1234567890", "hunter2",
            "ENC_PASS_CIPHER", "MIIESecretBodyLine", "Report.pdf", "TaxReturn.pdf",
            "Photos Backup", "Home NAS", "alice_cloud", "proxyuser", "HomeWiFi",
            "dav.example.com", "alice@example.com",
        )) {
            assertFalse("leaked $hidden", msg.contains(hidden) || title.contains(hidden))
        }
        assertTrue(title.contains("<name:"))
        assertTrue(msg.contains("<name:"))
        assertTrue(msg.contains("<url:") || msg.contains("<host:"))
        assertTrue(msg.contains("<user:"))
        assertTrue(redacted.ruleId!!.startsWith("<id:"))
        assertTrue(redacted.conflicts.single().relativePath.startsWith("<path:"))
    }

    @Test
    fun displayHelpersAreIdempotentAndSyncPresentationDelegates() {
        val state = state("STRICT")
        val once = SecurityUi.redactLogsForDisplay(state)
        val context = SecurityUi.redactionContext(state)
        val twice = SecurityUi.redactLogsForDisplay(once, context)
        // Title/message/conflicts are idempotent (rule ids are rehashed by
        // LogRedaction at STRICT, so compare fields other than the rule id).
        assertEquals(once.single().title, twice.single().title)
        assertEquals(once.single().message, twice.single().message)
        assertEquals(once.single().conflicts, twice.single().conflicts)
        assertEquals(once, SyncPresentation.redactLogsForDisplay(state))
        assertEquals(once.single(), SecurityUi.redactLogForDisplay(state.logs.single(), state))
        assertEquals(once.single(), SyncPresentation.redactLogForDisplay(state.logs.single(), context))
        val text = SecurityUi.redactTextForDisplay("secret password=hunter2 docs/Report.pdf", context)
        assertFalse(text.contains("hunter2"))
        assertFalse(text.contains("Report.pdf"))
    }

    @Test
    fun logSearchMatchesRedactedDisplayTextNotHiddenPaths() {
        val state = state("PATHS")
        // A hidden path/secret must not be discoverable via search matches.
        assertTrue(
            SyncPresentation.filterLogsForDisplay(
                state,
                filter = SyncPresentation.LogFilter.ALL,
                query = "Report.pdf",
            ).isEmpty(),
        )
        assertTrue(
            SyncPresentation.filterLogsForDisplay(
                state,
                filter = SyncPresentation.LogFilter.ALL,
                query = "hunter2",
            ).isEmpty(),
        )
        // Placeholder text and still-visible titles match.
        assertEquals(
            1,
            SyncPresentation.filterLogsForDisplay(
                state,
                filter = SyncPresentation.LogFilter.ALL,
                query = "path:",
            ).size,
        )
        // The colliding remotePath segment hides "Photos" in the title too;
        // the still-visible part of the title matches search.
        assertEquals(
            0,
            SyncPresentation.filterLogsForDisplay(
                state,
                filter = SyncPresentation.LogFilter.ALL,
                query = "Photos",
            ).size,
        )
        assertEquals(
            1,
            SyncPresentation.filterLogsForDisplay(
                state,
                filter = SyncPresentation.LogFilter.ALL,
                query = "Backup",
            ).size,
        )
        // Outcome/rule filters still use the original outcome/rule id.
        assertEquals(
            1,
            SyncPresentation.filterLogsForDisplay(
                state,
                filter = SyncPresentation.LogFilter.CONFLICTS,
                query = "",
            ).size,
        )
    }

    @Test
    fun redactionContextSnapshotCoversAllInputsAndMatchesStateBuilder() {
        val base = state("PATHS")
        val snapshot = SecurityUi.redactionSnapshot(base)
        assertEquals(SecurityUi.redactionContext(base), SecurityUi.redactionContext(snapshot))
        val baseProfileCtx = SecurityUi.redactionContext(snapshot)
        baseProfileCtx.warmUp()

        // Every state-derived input affects snapshot equality (keys cover all
        // inputs used to build the context, including log conflicts/level).
        val changedProfiles = base.copy(profiles = base.profiles.map { it.copy(name = "Other NAS") })
        assertNotEquals(snapshot, SecurityUi.redactionSnapshot(changedProfiles))
        val changedRules = base.copy(rules = base.rules.map { it.copy(remotePath = "other/2027") })
        assertNotEquals(snapshot, SecurityUi.redactionSnapshot(changedRules))
        val changedSynced = base.copy(syncedFiles = base.syncedFiles.drop(1))
        assertNotEquals(snapshot, SecurityUi.redactionSnapshot(changedSynced))
        val changedLogs = base.copy(
            logs = base.logs.map {
                it.copy(conflicts = listOf(ConflictInfo("changed/conflict.txt", 1L, 2L)))
            },
        )
        assertNotEquals(snapshot, SecurityUi.redactionSnapshot(changedLogs))
        val changedLevel = base.copy(settings = base.settings.copy(logRedactionLevel = "STRICT"))
        assertNotEquals(snapshot, SecurityUi.redactionSnapshot(changedLevel))

        // A changed conflict path in logs updates the dictionary/redaction.
        val conflictOnly = "ConflictOnlyFolder"
        val conflictState = base.copy(
            syncedFiles = emptyList(),
            rules = emptyList(),
            logs = listOf(
                SyncLogEntry(
                    id = "conflict-only",
                    timestampEpochMs = 3L,
                    title = "Sync: conflict",
                    message = "Conflict at $conflictOnly and $conflictOnly/file.bin",
                    success = false,
                    outcome = LogOutcome.CONFLICTS,
                    conflicts = listOf(ConflictInfo(conflictOnly, 1L, 2L)),
                ),
            ),
        )
        val redactedConflict = SecurityUi.redactLogsForDisplay(conflictState).single()
        assertFalse(redactedConflict.message.contains(conflictOnly))
        assertFalse(redactedConflict.conflicts.single().relativePath.contains(conflictOnly))
    }

    @Test
    fun redactionContextIsSafeForConcurrentWarmUpAndRedaction() {
        val ctx = SecurityUi.redactionContext(state("STRICT"))
        val threads = 8
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val errors = CopyOnWriteArrayList<Throwable>()
        val outputs = CopyOnWriteArrayList<String>()
        val workers = (0 until threads).map {
            Thread {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    ctx.warmUp()
                    outputs.add(
                        SecurityUi.redactTextForDisplay(
                            "password=hunter2 docs/Report.pdf report (1).pdf user alice_cloud",
                            ctx,
                        ),
                    )
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    done.countDown()
                }
            }.also { it.start() }
        }
        start.countDown()
        assertTrue("workers did not finish", done.await(10, TimeUnit.SECONDS))
        workers.forEach { it.join(1000) }
        assertTrue("concurrent errors: $errors", errors.isEmpty())
        assertEquals(threads, outputs.size)
        assertEquals(1, outputs.distinct().size)
        val output = outputs.first()
        assertFalse(output.contains("hunter2"))
        assertFalse(output.contains("Report.pdf"))
        assertFalse(output.contains("report (1).pdf"))
        assertFalse(output.contains("alice_cloud"))
    }

    @Test
    fun observabilityDisplayHelpersBoundAndRedactCorruptPersistedFields() {
        val hugePath = "SecretDir/SecretReport.pdf/password=hunter2/" + "x".repeat(5_000)
        val diag = TransferDiagnosticEntry(
            timestampEpochMs = 1L,
            ruleId = "rule-secret-id-" + "r".repeat(5_000),
            relativePath = hugePath,
            direction = "SECRET_DIRECTION_PROSE",
            outcome = "SECRET_OUTCOME_PROSE",
            errorClass = "SECRET_ERROR_PROSE",
            localBytes = 10L,
            wireBytes = 20L,
        )
        val run = SyncRunMetric(
            timestampEpochMs = 1L,
            ruleId = "rule-secret-id-" + "r".repeat(5_000),
            outcome = SyncMetrics.Outcome.DEFERRED,
            deferredReason = "SECRET_REASON password=hunter2",
        )
        for (level in LogRedactionLevel.values()) {
            val ctx = SecurityUi.redactionContext(state(level.name), level)
            val outDiag = SecurityUi.redactTransferDiagnosticsForDisplay(listOf(diag), ctx).single()
            assertTrue(outDiag.relativePath.length <= SyncMetrics.MAX_RELATIVE_PATH_CHARS)
            assertTrue(outDiag.ruleId!!.length <= SyncMetrics.MAX_RULE_ID_CHARS)
            assertFalse(outDiag.relativePath.contains("hunter2"))
            assertFalse(outDiag.ruleId!!.contains("SECRET"))
            assertEquals(TransferDirection.UNKNOWN, outDiag.direction)
            assertEquals(TransferOutcome.UNKNOWN, outDiag.outcome)
            assertEquals(TransferErrorClass.UNKNOWN, outDiag.errorClass)
            if (level == LogRedactionLevel.NONE) {
                assertTrue(outDiag.relativePath.startsWith("SecretDir/"))
                assertTrue(outDiag.ruleId!!.startsWith("rule-secret-id-"))
            } else {
                assertTrue(outDiag.relativePath, outDiag.relativePath.contains("<path:"))
                assertFalse(outDiag.relativePath.contains("SecretDir"))
                assertFalse(outDiag.relativePath.contains("SecretReport.pdf"))
                if (level == LogRedactionLevel.STRICT) {
                    assertTrue(outDiag.ruleId!!.startsWith("<id:"))
                    assertFalse(outDiag.ruleId!!.contains("rule-secret-id"))
                }
            }

            val outRun = SecurityUi.redactRunMetricsForDisplay(listOf(run), ctx).single()
            assertEquals(SyncMetrics.Outcome.DEFERRED, outRun.outcome)
            assertEquals(SyncMetrics.DeferredReason.UNKNOWN, outRun.deferredReason)
            assertTrue(outRun.ruleId!!.length <= SyncMetrics.MAX_RULE_ID_CHARS)
            assertFalse(outRun.deferredReason!!.contains("SECRET"))
            assertFalse(outRun.deferredReason!!.contains("hunter2"))
            if (level == LogRedactionLevel.STRICT) {
                assertTrue(outRun.ruleId!!.startsWith("<id:"))
                assertFalse(outRun.ruleId!!.contains("rule-secret-id"))
            }

            val summary = SyncMetrics.summarize(listOf(outRun))
            val summaryLines = SyncPresentation.metricsSummaryLines(summary)
            assertTrue(summaryLines.any { it.contains("Unknown deferral reason") })
            assertFalse(summaryLines.joinToString(" ").contains("SECRET"))
            val historyRow = SyncPresentation.historyRow(outRun, "Rule")
            assertFalse(historyRow.contains("SECRET"))
            assertFalse(historyRow.contains("hunter2"))
            val diagLine = SyncPresentation.transferDiagnosticLine(outDiag)
            assertFalse(diagLine.contains("SECRET_"))
            assertTrue(diagLine.contains("Unknown error"))
        }
    }
}
