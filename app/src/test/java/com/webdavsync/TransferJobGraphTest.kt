package com.webdavsync

import com.webdavsync.data.SyncMode
import com.webdavsync.sync.AtomicJobGroup
import com.webdavsync.sync.JobBaseline
import com.webdavsync.sync.JobGraph
import com.webdavsync.sync.JobGraphBuilder
import com.webdavsync.sync.JobLifecycle
import com.webdavsync.sync.JobKind
import com.webdavsync.sync.JobPhase
import com.webdavsync.sync.JobPlanInput
import com.webdavsync.sync.JobScope
import com.webdavsync.sync.JobStage
import com.webdavsync.sync.JobStateMachine
import com.webdavsync.sync.JobStages
import com.webdavsync.sync.JobTransitionException
import com.webdavsync.sync.JobValidationCode
import com.webdavsync.sync.JobValidationError
import com.webdavsync.sync.JobValidationException
import com.webdavsync.sync.PathKey
import com.webdavsync.sync.StageKind
import com.webdavsync.sync.StageSpec
import com.webdavsync.sync.TransferJob
import com.webdavsync.sync.JobKeys
import com.webdavsync.sync.JobPaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Locale

class TransferJobGraphTest {

    private val scope = JobScope(profileAccount = "acct-1", remoteRoot = "sync")

    private fun key(
        path: String,
        account: String = "acct-1",
        root: String = "sync",
        local: String? = null,
    ): PathKey = PathKey.create(account, root, path, local).getOrThrow()

    private fun baseJob(
        id: String = "j1",
        kind: JobKind = JobKind.UPLOAD,
        pathKey: PathKey = key("a.txt"),
        dedupeKey: String? = null,
        baseline: JobBaseline = JobBaseline(),
        dependencies: List<String> = emptyList(),
    ) = TransferJob(
        id = id,
        kind = kind,
        pathKey = pathKey,
        dedupeKey = dedupeKey,
        baseline = baseline,
        dependencies = dependencies,
    )

    private fun baseGroup(
        id: String = "g1",
        kind: JobKind = JobKind.UPLOAD,
        jobs: List<TransferJob> = listOf(baseJob()),
        stages: List<StageSpec> = JobStages.forKind(kind),
        dedupeKey: String? = null,
        dependencies: List<String> = emptyList(),
        extraPathKeys: List<PathKey> = emptyList(),
    ) = AtomicJobGroup(
        id = id,
        kind = kind,
        jobs = jobs,
        stages = stages,
        dedupeKey = dedupeKey,
        dependencies = dependencies,
        extraPathKeys = extraPathKeys,
    )

    private fun failureCodes(result: Result<*>): Set<JobValidationCode> {
        val ex = result.exceptionOrNull()
        assertTrue("expected JobValidationException but was $ex", ex is JobValidationException)
        return (ex as JobValidationException).errors.map { it.code }.toSet()
    }

    // ---- PathKey / normalization / hashing ---------------------------------

    @Test
    fun pathKeyNormalizesCanonicalRootAndLocalIdentityAndComparesDeterministically() {
        val a = PathKey.create("acct-1", " /sync/ ", "dir/a b.txt").getOrThrow()
        val b = PathKey.create("acct-1", "sync", "dir/a b.txt").getOrThrow()
        assertEquals("sync", a.remoteRoot)
        assertEquals("dir/a b.txt", a.relativePath)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertEquals(0, a.compareTo(b))

        val withLocal = PathKey.create("acct-1", "sync", "dir/a b.txt", "content://doc/1").getOrThrow()
        assertNotEquals(a, withLocal)
        assertNotEquals(a.hashCode(), withLocal.hashCode())
        assertTrue(a < withLocal)

        val otherRoot = PathKey.create("acct-1", "other", "dir/a b.txt").getOrThrow()
        val otherAccount = PathKey.create("acct-2", "sync", "dir/a b.txt").getOrThrow()
        assertNotEquals(a, otherRoot)
        assertNotEquals(a, otherAccount)
        val sorted = listOf(withLocal, otherRoot, otherAccount, a).sorted()
        assertEquals(listOf(otherRoot, a, withLocal, otherAccount), sorted)

        // Account-root binding can be empty; leading/trailing slashes trim.
        assertEquals("", PathKey.create("acct-1", "", "a.txt").getOrThrow().remoteRoot)
        assertEquals("", PathKey.create("acct-1", "/", "a.txt").getOrThrow().remoteRoot)

        // Legal edge names preserved exactly (no trimming).
        for (legal in listOf(
            " leading.txt", "trailing.txt ", " .dot", ".hidden", "..prefix",
            "file:name.txt", "100% done.txt", "日本語 😀.txt", "dir with space/a.txt",
        )) {
            assertEquals(
                legal,
                PathKey.create("acct-1", "sync", legal).getOrThrow().relativePath,
            )
        }
    }

    @Test
    fun pathKeyRejectsUnsafeRootsPathsLocalIdentitiesAndAccounts() {
        // Account token safety/bounds.
        for (badAccount in listOf(
            "", " ", "acct 1", "acct/1", "acct@host", "a".repeat(129), "a\u0000b", "a\nb",
        )) {
            val r = PathKey.create(badAccount, "sync", "a.txt")
            assertTrue(r.isFailure)
            assertTrue(JobValidationCode.INVALID_ACCOUNT_BINDING in failureCodes(r))
        }
        // Remote roots: traversal/duplicate separator/backslash/control/overlong.
        for (badRoot in listOf(
            "../x", "a/../b", "./sync", "a//b", "a\\b", "a\u0000b", "a\nb", "x".repeat(4097),
        )) {
            val codes = failureCodes(PathKey.create("acct-1", badRoot, "a.txt"))
            assertTrue(
                "root '$badRoot' should be rejected with structured code, got $codes",
                codes.any {
                    it == JobValidationCode.INVALID_REMOTE_ROOT ||
                        it == JobValidationCode.PATH_TOO_LONG
                },
            )
        }
        // Relative paths: root forms and traversal/control/absolute/overlong.
        for (rootForm in listOf("", " ", ".", "./", "/")) {
            assertTrue(
                JobValidationCode.ROOT_PATH_NOT_ALLOWED in failureCodes(
                    PathKey.create("acct-1", "sync", rootForm),
                ),
            )
        }
        for (badPath in listOf(
            "..", "../a", "a/../b", "./a", "a/./b", "/abs", "a/", "a//b",
            "a\\b", "a\u0000b", "a\nb", "a\tb", "a\u007fb",
        )) {
            assertTrue(
                "path '$badPath' should be unsafe",
                JobValidationCode.INVALID_RELATIVE_PATH in failureCodes(
                    PathKey.create("acct-1", "sync", badPath),
                ),
            )
        }
        assertTrue(
            JobValidationCode.PATH_TOO_LONG in failureCodes(
                PathKey.create("acct-1", "sync", "a".repeat(4097)),
            ),
        )
        // Local identity bounds/control/blank.
        for (badLocal in listOf("", "   ", "a\u0000b", "a\nb", "x".repeat(4097))) {
            assertTrue(
                JobValidationCode.INVALID_LOCAL_IDENTITY in failureCodes(
                    PathKey.create("acct-1", "sync", "a.txt", badLocal),
                ),
            )
        }
    }

    @Test
    fun accountBindingHashesOpaqueIdentityAndNeverStoresPlaintext() {
        val h1 = JobKeys.accountBinding("https://example.test/dav/", " alice ")
        val h2 = JobKeys.accountBinding("HTTPS://EXAMPLE.TEST/dav", "alice")
        assertEquals(h1, h2)
        assertEquals(64, h1.length)
        assertTrue(h1.all { it in '0'..'9' || it in 'a'..'f' })
        assertNotEquals(h1, JobKeys.accountBinding("https://example.test/dav/", "bob"))
        assertNotEquals(h1, JobKeys.accountBinding("https://other.test/dav", "alice"))
        // Path case is preserved (WebDAV base paths are case-sensitive); only
        // scheme/host are normalized and default ports are dropped.
        assertNotEquals(
            JobKeys.accountBinding("https://example.test/Dav", "alice"),
            JobKeys.accountBinding("https://example.test/dav", "alice"),
        )
        assertEquals(
            JobKeys.accountBinding("HTTPS://EXAMPLE.TEST:443/Dav/", " alice "),
            JobKeys.accountBinding("https://example.test/Dav", "alice"),
        )
        assertEquals(
            JobKeys.accountBinding("HTTP://EXAMPLE.TEST:80/Dav/", "alice"),
            JobKeys.accountBinding("http://example.test/Dav", "alice"),
        )
        assertNotEquals(
            JobKeys.accountBinding("https://example.test:8443/Dav", "alice"),
            JobKeys.accountBinding("https://example.test/Dav", "alice"),
        )
        // Helper accepts opaque token in PathKey; rendered key has hash, not raw URL/user.
        val k = PathKey.create(PathKey.accountBinding("https://x.test"), "sync", "a.txt").getOrThrow()
        assertFalse(k.toString().contains("https://"))
        assertTrue(JobPaths.isValidToken(PathKey.accountBinding("identity"), 128))
    }

    // ---- Lifecycle state machine ------------------------------------------

    @Test
    fun jobStateMachineAllowsOnlyDeclaredTransitionsAndRejectsTerminals() {
        val lifecycle = listOf(
            JobStage.DISCOVERED,
            JobStage.PREFLIGHT,
            JobStage.READY,
            JobStage.RUNNING,
            JobStage.VERIFYING,
            JobStage.COMMITTING,
            JobStage.DONE,
        )
        for (i in 0 until lifecycle.lastIndex) {
            val from = lifecycle[i]
            val to = lifecycle[i + 1]
            assertTrue("$from -> $to", JobStateMachine.canTransition(from, to))
            assertEquals(to, JobStateMachine.transition(from, to).getOrThrow())
            assertEquals(to, JobStateMachine.requireTransition(from, to))
        }
        // Short valid paths.
        assertTrue(JobStateMachine.canTransition(JobStage.DISCOVERED, JobStage.READY))
        assertTrue(JobStateMachine.canTransition(JobStage.RUNNING, JobStage.COMMITTING))
        assertTrue(JobStateMachine.canTransition(JobStage.RUNNING, JobStage.DONE))
        assertTrue(JobStateMachine.canTransition(JobStage.VERIFYING, JobStage.DONE))
        assertTrue(JobStateMachine.canTransition(JobStage.DISCOVERED, JobStage.BLOCKED))
        assertTrue(JobStateMachine.canTransition(JobStage.DISCOVERED, JobStage.FAILED))
        assertTrue(JobStateMachine.canTransition(JobStage.PREFLIGHT, JobStage.BLOCKED))
        assertTrue(JobStateMachine.canTransition(JobStage.READY, JobStage.SKIPPED))
        assertTrue(JobStateMachine.canTransition(JobStage.RUNNING, JobStage.CANCELLED))

        // Lightweight lifecycle tracker enforces the same transitions.
        val tracker = JobLifecycle()
        assertEquals(JobStage.DISCOVERED, tracker.stage)
        tracker.transition(JobStage.PREFLIGHT)
        tracker.transition(JobStage.READY)
        tracker.transition(JobStage.RUNNING)
        tracker.transition(JobStage.COMMITTING)
        tracker.transition(JobStage.DONE)
        assertEquals(JobStage.DONE, tracker.stage)
        try {
            tracker.transition(JobStage.RUNNING)
            fail("expected JobTransitionException")
        } catch (_: JobTransitionException) {
            // expected
        }

        val terminals = listOf(
            JobStage.DONE, JobStage.FAILED, JobStage.SKIPPED,
            JobStage.CANCELLED, JobStage.BLOCKED,
        )
        for (terminal in terminals) {
            assertTrue("$terminal should be terminal", JobStateMachine.isTerminal(terminal))
            for (target in JobStage.entries) {
                assertFalse("$terminal -> $target must be rejected", JobStateMachine.canTransition(terminal, target))
                assertTrue(JobStateMachine.transition(terminal, target).isFailure)
            }
        }
        val illegal = listOf(
            JobStage.DISCOVERED to JobStage.RUNNING,
            JobStage.DISCOVERED to JobStage.DISCOVERED,
            JobStage.PREFLIGHT to JobStage.RUNNING,
            JobStage.READY to JobStage.DONE,
            JobStage.READY to JobStage.PREFLIGHT,
            JobStage.RUNNING to JobStage.READY,
            JobStage.RUNNING to JobStage.PREFLIGHT,
            JobStage.VERIFYING to JobStage.RUNNING,
            JobStage.COMMITTING to JobStage.VERIFYING,
            JobStage.FAILED to JobStage.DISCOVERED,
            JobStage.SKIPPED to JobStage.RUNNING,
            JobStage.CANCELLED to JobStage.DONE,
            JobStage.BLOCKED to JobStage.PREFLIGHT,
        )
        for ((from, to) in illegal) {
            assertFalse("$from -> $to must be illegal", JobStateMachine.canTransition(from, to))
            assertTrue(JobStateMachine.transition(from, to).isFailure)
        }
        assertTrue(JobStateMachine.transition(JobStage.RUNNING, JobStage.RUNNING).isFailure)
        try {
            JobStateMachine.requireTransition(JobStage.DONE, JobStage.RUNNING)
            fail("expected JobTransitionException")
        } catch (e: JobTransitionException) {
            assertEquals(JobStage.DONE, e.from)
            assertEquals(JobStage.RUNNING, e.to)
        }
    }

    // ---- Model validation --------------------------------------------------

    @Test
    fun modelValidationRejectsInvalidIdsDedupeBaselinePhasesDestructiveAndStages() {
        val job = baseJob()
        val group = baseGroup()
        assertEquals(emptyList<JobValidationError>(), job.validate())
        assertEquals(emptyList<JobValidationError>(), group.validate())

        val invalidIds = listOf(baseJob(id = ""), baseJob(id = "a b"), baseJob(id = "a".repeat(129)), baseJob(id = "a\nb"))
        for (bad in invalidIds) {
            assertTrue(JobValidationCode.INVALID_JOB_ID in bad.validate().map { it.code })
        }
        for (bad in listOf(baseGroup(id = ""), baseGroup(id = "bad id"), baseGroup(id = "g\n1"))) {
            assertTrue(JobValidationCode.INVALID_GROUP_ID in bad.validate().map { it.code })
        }
        for (badKey in listOf("", " ", "k".repeat(129), "k\n1")) {
            assertTrue(
                JobValidationCode.INVALID_DEDUPE_KEY in baseJob(dedupeKey = badKey).validate().map { it.code },
            )
            assertTrue(
                JobValidationCode.INVALID_DEDUPE_KEY in baseGroup(dedupeKey = badKey).validate().map { it.code },
            )
        }

        val badBaselines = listOf(
            JobBaseline(expectedLocalSize = -1L) to JobValidationCode.INVALID_BASELINE_SIZE,
            JobBaseline(expectedRemoteSize = -2L) to JobValidationCode.INVALID_BASELINE_SIZE,
            JobBaseline(expectedLocalModifiedMs = -1L) to JobValidationCode.INVALID_BASELINE_TIME,
            JobBaseline(expectedRemoteModifiedMs = -1L) to JobValidationCode.INVALID_BASELINE_TIME,
            JobBaseline(expectedRemoteEtag = "") to JobValidationCode.INVALID_BASELINE_ETAG,
            JobBaseline(expectedRemoteEtag = "e".repeat(513)) to JobValidationCode.INVALID_BASELINE_ETAG,
            JobBaseline(expectedRemoteEtag = "etag\n") to JobValidationCode.INVALID_BASELINE_ETAG,
            JobBaseline(expectedLocalHash = " ") to JobValidationCode.INVALID_BASELINE_HASH,
            JobBaseline(expectedRemoteHash = "h".repeat(129)) to JobValidationCode.INVALID_BASELINE_HASH,
            JobBaseline(expectedRemoteHash = "hash\u0000") to JobValidationCode.INVALID_BASELINE_HASH,
        )
        for ((baseline, expectedCode) in badBaselines) {
            val codes = baseJob(baseline = baseline).validate().map { it.code }
            assertTrue("$baseline expected $expectedCode got $codes", expectedCode in codes)
        }
        // Valid baseline accepted (including unknown nulls and zero-size).
        val validBaseline = JobBaseline(
            expectedLocalSize = 0,
            expectedLocalModifiedMs = 0,
            expectedLocalHash = "a".repeat(64),
            expectedRemoteSize = 10,
            expectedRemoteModifiedMs = 123L,
            expectedRemoteEtag = "\"abc\"",
            expectedRemoteHash = "sha256:deadbeef",
            integrityMismatch = true,
        )
        assertEquals(emptyList<JobValidationError>(), baseJob(baseline = validBaseline).validate())

        val deleteJob = baseJob(kind = JobKind.DELETE_LOCAL)
        assertTrue(JobValidationCode.INVALID_DESTRUCTIVE_FLAG in deleteJob.copy(destructive = false).validate().map { it.code })
        assertTrue(JobValidationCode.INVALID_DESTRUCTIVE_FLAG in job.copy(destructive = true).validate().map { it.code })
        assertTrue(JobValidationCode.INVALID_PHASE in job.copy(phaseGroup = JobPhase.DOWNLOADS).validate().map { it.code })

        // Dependencies: invalid/duplicate/self.
        assertTrue(JobValidationCode.SELF_DEPENDENCY in baseJob(dependencies = listOf("j1")).validate().map { it.code })
        assertTrue(JobValidationCode.INVALID_DEPENDENCY in baseJob(dependencies = listOf("j2", "j2")).validate().map { it.code })
        assertTrue(JobValidationCode.INVALID_DEPENDENCY in baseJob(dependencies = listOf("bad id")).validate().map { it.code })
        assertTrue(
            JobValidationCode.INVALID_DEPENDENCY in
                baseJob(dependencies = (0..300).map { "j$it" }).validate().map { it.code },
        )

        // Group validation.
        assertTrue(JobValidationCode.EMPTY_GROUP in baseGroup(jobs = emptyList()).validate().map { it.code })
        assertTrue(
            JobValidationCode.INVALID_GROUP_KIND in
                baseGroup(kind = JobKind.DOWNLOAD, jobs = listOf(job)).validate().map { it.code },
        )
        val delJob = TransferJob(
            id = "j2", kind = JobKind.DELETE_LOCAL, pathKey = key("b.txt"),
            destructive = true,
        )
        assertTrue(
            JobValidationCode.INVALID_DESTRUCTIVE_FLAG in AtomicJobGroup(
                id = "g2", kind = JobKind.DELETE_LOCAL, jobs = listOf(delJob),
                stages = JobStages.forKind(JobKind.DELETE_LOCAL), destructive = false,
            ).validate().map { it.code },
        )
        // Stages validation.
        assertTrue(JobValidationCode.INVALID_STAGE_LIST in baseGroup(stages = emptyList()).validate().map { it.code })
        assertTrue(
            JobValidationCode.INVALID_STAGE_LIST in baseGroup(
                stages = listOf(StageSpec(StageKind.PREFLIGHT), StageSpec(StageKind.UPLOAD)),
            ).validate().map { it.code },
        )
        assertTrue(
            JobValidationCode.INVALID_STAGE_LIST in baseGroup(
                stages = listOf(StageSpec(StageKind.UPLOAD), StageSpec(StageKind.COMMIT)),
            ).validate().map { it.code },
        )
        assertTrue(
            JobValidationCode.INVALID_STAGE_LIST in baseGroup(
                stages = listOf(
                    StageSpec(StageKind.PREFLIGHT), StageSpec(StageKind.UPLOAD),
                    StageSpec(StageKind.COMMIT), StageSpec(StageKind.UPLOAD),
                ),
            ).validate().map { it.code },
        )
        assertTrue(
            JobValidationCode.INVALID_STAGE_LIST in baseGroup(
                stages = listOf(StageSpec(StageKind.PREFLIGHT), StageSpec(StageKind.COMMIT)) +
                    List(20) { StageSpec(StageKind.UPLOAD) },
            ).validate().map { it.code },
        )
        assertTrue(
            JobValidationCode.INVALID_STAGE_LABEL in baseGroup(
                stages = listOf(
                    StageSpec(StageKind.PREFLIGHT), StageSpec(StageKind.UPLOAD, "bad\nlabel"),
                    StageSpec(StageKind.COMMIT),
                ),
            ).validate().map { it.code },
        )
        assertTrue(
            JobValidationCode.INVALID_STAGE_LABEL in baseGroup(
                stages = listOf(
                    StageSpec(StageKind.PREFLIGHT), StageSpec(StageKind.UPLOAD, " "),
                    StageSpec(StageKind.COMMIT),
                ),
            ).validate().map { it.code },
        )
        // Extra path keys must be distinct/bounded.
        assertTrue(
            JobValidationCode.INVALID_PATH_GROUP in baseGroup(
                extraPathKeys = listOf(key("b.txt"), key("b.txt")),
            ).validate().map { it.code },
        )
        // Group dependency self/duplicate; job phase mismatch inside group.
        assertTrue(JobValidationCode.SELF_DEPENDENCY in baseGroup(dependencies = listOf("g1")).validate().map { it.code })
        assertTrue(
            JobValidationCode.INVALID_DEPENDENCY in
                baseGroup(dependencies = listOf("g2", "g2")).validate().map { it.code },
        )
        assertTrue(
            JobValidationCode.INVALID_PHASE in
                baseGroup(
                    jobs = listOf(baseJob().copy(phaseGroup = JobPhase.DOWNLOADS)),
                ).validate().map { it.code },
        )
    }

    @Test
    fun compositeStagePlansContainRequiredAtomicStages() {
        for (kind in JobKind.entries) {
            val stages = JobStages.forKind(kind)
            assertEquals(emptyList<JobValidationError>(), JobStages.validate(stages))
            assertEquals(StageKind.PREFLIGHT, stages.first().kind)
            assertEquals(StageKind.COMMIT, stages.last().kind)
            assertEquals(1, stages.count { it.kind == StageKind.COMMIT })
            assertTrue(stages.size <= 16)
        }
        val conflict = JobStages.forKind(JobKind.CONFLICT_COPY)
        for (kind in JobKind.entries) {
            val stages = JobStages.forKind(kind)
            assertEquals(emptyList<JobValidationError>(), JobStages.validate(kind, stages))
            assertEquals(StageKind.PREFLIGHT, stages.first().kind)
            assertTrue(stages.first().stoppableBefore)
            assertEquals(StageKind.COMMIT, stages.last().kind)
            assertTrue(stages.last().commitBoundary)
            assertFalse(stages.last().stoppableBefore)
            assertEquals(1, stages.count { it.kind == StageKind.COMMIT })
            assertTrue(stages.size <= 16)
            // Once the terminal commit boundary is reached, all later stages
            // (none) would be part of the same non-stoppable span.
            val expectedCopyCommits = if (kind == JobKind.CONFLICT_COPY) 1 else 0
            assertEquals(expectedCopyCommits, stages.count {
                it.kind == StageKind.COMMIT_COPY && it.commitBoundary
            })
            assertEquals(0, stages.count { it.kind == StageKind.COMMIT_COPY && it.stoppableBefore })
        }
        val conflictKinds = conflict.map { it.kind }
        assertEquals(
            listOf(
                StageKind.PREFLIGHT, StageKind.COPY_LOCAL, StageKind.UPLOAD,
                StageKind.VERIFY_UPLOAD, StageKind.COMMIT_COPY, StageKind.DOWNLOAD,
                StageKind.VERIFY_DOWNLOAD, StageKind.BACKUP_LOCAL,
                StageKind.PROMOTE_LOCAL, StageKind.COMMIT,
            ),
            conflictKinds,
        )
        // Copy record commit is an intermediate safe boundary before restore;
        // once restore starts backup/promote/commit are non-stoppable.
        val copyCommitIdx = conflictKinds.indexOf(StageKind.COMMIT_COPY)
        assertTrue(conflict[copyCommitIdx].commitBoundary)
        assertFalse(conflict[copyCommitIdx].stoppableBefore)
        assertTrue(conflict[copyCommitIdx + 1].stoppableBefore)
        assertFalse(conflict.first { it.kind == StageKind.UPLOAD }.stoppableBefore)
        assertFalse(conflict.first { it.kind == StageKind.VERIFY_UPLOAD }.stoppableBefore)
        assertFalse(conflict.first { it.kind == StageKind.VERIFY_DOWNLOAD }.stoppableBefore)
        assertFalse(conflict.first { it.kind == StageKind.PROMOTE_LOCAL }.stoppableBefore)
        assertTrue(conflict.first { it.kind == StageKind.BACKUP_LOCAL }.stoppableBefore)

        val replaceUpStages = JobStages.forKind(JobKind.REPLACE_UPLOAD)
        val replaceUp = replaceUpStages.map { it.kind }
        assertEquals(
            listOf(
                StageKind.PREFLIGHT, StageKind.TRASH_REMOTE, StageKind.UPLOAD,
                StageKind.VERIFY_UPLOAD, StageKind.COMMIT,
            ),
            replaceUp,
        )
        // Must NEVER stop between trash and replacement PUT/verify.
        assertTrue(replaceUpStages.first { it.kind == StageKind.TRASH_REMOTE }.stoppableBefore)
        assertFalse(replaceUpStages.first { it.kind == StageKind.UPLOAD }.stoppableBefore)
        assertFalse(replaceUpStages.first { it.kind == StageKind.VERIFY_UPLOAD }.stoppableBefore)
        assertFalse(replaceUpStages.last().stoppableBefore)

        val replaceDownStages = JobStages.forKind(JobKind.REPLACE_DOWNLOAD)
        val replaceDown = replaceDownStages.map { it.kind }
        assertEquals(
            listOf(
                StageKind.PREFLIGHT, StageKind.DOWNLOAD, StageKind.VERIFY_DOWNLOAD,
                StageKind.BACKUP_LOCAL, StageKind.PROMOTE_LOCAL, StageKind.COMMIT,
            ),
            replaceDown,
        )
        val verifyIdx = replaceDown.indexOf(StageKind.VERIFY_DOWNLOAD)
        val backupIdx = replaceDown.indexOf(StageKind.BACKUP_LOCAL)
        assertTrue("backup must follow verified temp download", verifyIdx < backupIdx)
        assertFalse(replaceDownStages[verifyIdx].stoppableBefore)
        assertTrue(replaceDownStages[backupIdx].stoppableBefore)
        assertFalse(replaceDownStages.first { it.kind == StageKind.PROMOTE_LOCAL }.stoppableBefore)
    }

    @Test
    fun compositeStageValidationRejectsPerKindMalformedPlansAndTamperedFlags() {
        // Replace-download old (unsafe) order must be rejected.
        val oldReplaceDown = listOf(
            StageSpec(StageKind.PREFLIGHT),
            StageSpec(StageKind.BACKUP_LOCAL),
            StageSpec(StageKind.DOWNLOAD),
            StageSpec(StageKind.VERIFY_DOWNLOAD),
            StageSpec(StageKind.PROMOTE_LOCAL),
            StageSpec(StageKind.COMMIT, stoppableBefore = false, commitBoundary = true),
        )
        assertTrue(
            JobStages.validate(JobKind.REPLACE_DOWNLOAD, oldReplaceDown)
                .any { it.code == JobValidationCode.INVALID_STAGE_LIST },
        )
        // Conflict without intermediate copy commit.
        val noCopyCommit = JobStages.forKind(JobKind.CONFLICT_COPY)
            .filterNot { it.kind == StageKind.COMMIT_COPY }
        assertTrue(
            JobStages.validate(JobKind.CONFLICT_COPY, noCopyCommit)
                .any { it.code == JobValidationCode.INVALID_STAGE_LIST },
        )
        // Tampering safe-boundary flag on replace upload is rejected.
        val tamperedReplaceUpload = JobStages.forKind(JobKind.REPLACE_UPLOAD).map {
            if (it.kind == StageKind.UPLOAD) it.copy(stoppableBefore = true) else it
        }
        assertTrue(
            JobStages.validate(JobKind.REPLACE_UPLOAD, tamperedReplaceUpload)
                .any { it.code == JobValidationCode.INVALID_STAGE_LIST },
        )
        // Another kind's canonical stage list is rejected for the group kind.
        assertTrue(
            JobValidationCode.INVALID_STAGE_LIST in baseGroup(
                kind = JobKind.UPLOAD,
                stages = JobStages.forKind(JobKind.DOWNLOAD),
            ).validate().map { it.code },
        )
        // Malformed-looking generic lists still rejected structurally.
        assertTrue(
            JobStages.validate(
                listOf(
                    StageSpec(StageKind.PREFLIGHT),
                    StageSpec(StageKind.UPLOAD, commitBoundary = true),
                    StageSpec(StageKind.COMMIT, stoppableBefore = false, commitBoundary = true),
                ),
            ).any { it.code == JobValidationCode.INVALID_STAGE_LIST },
        )
    }

    // ---- Graph builder phase order/contract ---------------------------------

    @Test
    fun graphBuilderMatchesCurrentPhaseOrderSortsDeterministicallyAndCarriesBaselines() {
        val baseline = JobBaseline(
            expectedLocalSize = 42,
            expectedLocalModifiedMs = 1000,
            expectedLocalHash = "a".repeat(64),
            expectedRemoteSize = 42,
            expectedRemoteModifiedMs = 2000,
            expectedRemoteEtag = "\"e1\"",
            integrityMismatch = false,
        )
        val input = JobPlanInput(
            uploads = listOf("u2.txt", "u1.txt"),
            downloads = listOf("d2.txt", "d1.txt"),
            replaceUploads = listOf("ru2.txt", "ru1.txt"),
            replaceDownloads = listOf("rd2.txt", "rd1.txt"),
            deleteRemotes = listOf("dr2.txt", "dr1.txt"),
            deleteLocals = listOf("dl2.txt", "dl1.txt"),
            conflicts = listOf("c2.txt", "c1.txt"),
            lateConflicts = listOf("c3.txt"),
            expiryPaths = listOf("e2.txt", "e1.txt"),
            keepBothConflictCopies = true,
            baselines = mapOf(
                "u1.txt" to baseline,
                "dr1.txt" to JobBaseline(),
                "dr2.txt" to JobBaseline(),
                "dl1.txt" to JobBaseline(),
                "dl2.txt" to JobBaseline(),
                "e1.txt" to JobBaseline(),
                "e2.txt" to JobBaseline(),
            ),
            localIdentities = mapOf("u1.txt" to "content://doc/u1"),
            dedupeKeys = mapOf("u1.txt" to "dedupe-u1"),
        )
        val graph = JobGraphBuilder.build(scope, input).getOrThrow()
        assertEquals(emptyList<JobValidationError>(), graph.validate())

        val expected = listOf(
            JobKind.UPLOAD to "u1.txt", JobKind.UPLOAD to "u2.txt",
            JobKind.DOWNLOAD to "d1.txt", JobKind.DOWNLOAD to "d2.txt",
            JobKind.REPLACE_UPLOAD to "ru1.txt", JobKind.REPLACE_UPLOAD to "ru2.txt",
            JobKind.REPLACE_DOWNLOAD to "rd1.txt", JobKind.REPLACE_DOWNLOAD to "rd2.txt",
            JobKind.DELETE_REMOTE to "dr1.txt", JobKind.DELETE_REMOTE to "dr2.txt",
            JobKind.DELETE_LOCAL to "dl1.txt", JobKind.DELETE_LOCAL to "dl2.txt",
            JobKind.CONFLICT_COPY to "c1.txt", JobKind.CONFLICT_COPY to "c2.txt",
            JobKind.CONFLICT_COPY to "c3.txt",
            JobKind.EXPIRE_LOCAL to "e1.txt", JobKind.EXPIRE_LOCAL to "e2.txt",
        )
        assertEquals(expected, graph.groups.map { it.kind to it.primaryJob.pathKey.relativePath })
        assertEquals(
            listOf(
                JobPhase.UPLOADS, JobPhase.DOWNLOADS, JobPhase.REPLACE_UPLOADS,
                JobPhase.REPLACE_DOWNLOADS, JobPhase.DELETE_REMOTES, JobPhase.DELETE_LOCALS,
                JobPhase.CONFLICTS, JobPhase.EXPIRY,
            ).filter { p -> graph.groups.any { it.phaseGroup == p } }.toSet(),
            graph.groups.map { it.phaseGroup }.toSet(),
        )
        // Monotonic phase order.
        val phases = graph.groups.map { it.phaseGroup.order }
        assertEquals(phases.sorted(), phases)

        // Group/job identity, stage list, baseline, scope binding.
        for (group in graph.groups) {
            assertEquals(1, group.jobs.size)
            val job = group.primaryJob
            assertEquals(group.kind, job.kind)
            assertEquals(group.kind.phaseGroup, group.phaseGroup)
            assertEquals(group.kind.phaseGroup, job.phaseGroup)
            assertEquals(group.kind.destructive, group.destructive)
            assertEquals(group.kind.destructive, job.destructive)
            assertEquals(JobStages.forKind(group.kind), group.stages)
            val expectedLocal = if (job.pathKey.relativePath == "u1.txt") "content://doc/u1" else null
            assertEquals(listOf(key(job.pathKey.relativePath, local = expectedLocal)), group.pathKeys)
            assertEquals(1, group.pathKeys.size)
            assertEquals("acct-1", job.pathKey.profileAccount)
            assertEquals("sync", job.pathKey.remoteRoot)
            assertEquals("content://doc/u1".takeIf { job.pathKey.relativePath == "u1.txt" }, job.pathKey.localIdentity)
        }
        val u1 = graph.groups.first { it.kind == JobKind.UPLOAD && it.primaryJob.pathKey.relativePath == "u1.txt" }
        assertEquals(baseline, u1.primaryJob.baseline)
        assertEquals("dedupe-u1", u1.dedupeKey)
        assertEquals(null, u1.primaryJob.dedupeKey)
        // Deterministic IDs and ordering across builds.
        val graph2 = JobGraphBuilder.build(scope, input).getOrThrow()
        assertEquals(graph, graph2)
        assertEquals(graph.groups.map { it.id }, graph2.groups.map { it.id })
        assertEquals(graph.groups.map { it.primaryJob.id }, graph2.groups.map { it.primaryJob.id })
        assertEquals(graph.groups.size, graph.groups.map { it.id }.toSet().size)
        assertEquals(graph.groups.size, graph.groups.map { it.primaryJob.id }.toSet().size)
        assertTrue(graph.groups.all { it.id.length <= 128 && it.primaryJob.id.length <= 128 })

        // Summary.
        val summary = graph.summary()
        assertEquals(graph.groups.size, summary.groupCount)
        assertEquals(graph.groups.size, summary.jobCount)
        assertEquals(graph.groups.count { it.destructive }, summary.destructiveGroupCount)
        assertEquals(2, summary.phaseCounts[JobPhase.UPLOADS])
        assertEquals(3, summary.phaseCounts[JobPhase.CONFLICTS])
        assertEquals(2, summary.phaseCounts[JobPhase.EXPIRY])
    }

    @Test
    fun conflictCompositeGroupIsSingleAtomicGroupWithCopyAndRestoreStages() {
        val input = JobPlanInput(conflicts = listOf("photo.jpg"), keepBothConflictCopies = true)
        val graph = JobGraphBuilder.build(scope, input).getOrThrow()
        assertEquals(1, graph.groups.size)
        val group = graph.groups.single()
        assertEquals(JobKind.CONFLICT_COPY, group.kind)
        assertEquals(JobPhase.CONFLICTS, group.phaseGroup)
        assertTrue(group.destructive)
        assertEquals(listOf("photo.jpg"), group.pathKeys.map { it.relativePath })
        val kinds = group.stages.map { it.kind }
        assertEquals(
            listOf(
                StageKind.PREFLIGHT, StageKind.COPY_LOCAL, StageKind.UPLOAD,
                StageKind.VERIFY_UPLOAD, StageKind.COMMIT_COPY, StageKind.DOWNLOAD,
                StageKind.VERIFY_DOWNLOAD, StageKind.BACKUP_LOCAL,
                StageKind.PROMOTE_LOCAL, StageKind.COMMIT,
            ),
            kinds,
        )
        // All stages belong to one group/one job, so the scheduler treats copy+restore atomically.
        assertEquals(1, group.jobs.size)
        assertEquals(JobStages.forKind(JobKind.CONFLICT_COPY), group.stages)
        assertTrue(group.extraPathKeys.isEmpty())
    }

    @Test
    fun conflictCopyEligibilityHonorsModeIntegrityAndCopyPathKeys() {
        // One-way rules never emit destructive conflict-copy groups even when
        // the keep-both flag is set; paths are still validated/deduped.
        for (mode in listOf(SyncMode.UPLOAD_ONLY, SyncMode.DOWNLOAD_ONLY)) {
            val oneWay = JobGraphBuilder.build(
                scope,
                JobPlanInput(
                    conflicts = listOf("c.txt"),
                    keepBothConflictCopies = true,
                    syncMode = mode,
                ),
            ).getOrThrow()
            assertTrue("mode $mode must not emit CONFLICT_COPY", oneWay.groups.isEmpty())
            val badOneWay = JobGraphBuilder.build(
                scope,
                JobPlanInput(
                    conflicts = listOf("../evil"),
                    keepBothConflictCopies = true,
                    syncMode = mode,
                ),
            )
            assertTrue(badOneWay.isFailure)
        }
        // Integrity-mismatch marker blocks keep-both (engine leaves unresolved).
        val integrity = JobGraphBuilder.build(
            scope,
            JobPlanInput(
                conflicts = listOf("c.txt"),
                keepBothConflictCopies = true,
                baselines = mapOf("c.txt" to JobBaseline(integrityMismatch = true)),
            ),
        ).getOrThrow()
        assertTrue(integrity.groups.isEmpty())

        // Deterministic copy path key is included as an extra group path key.
        val copyPath = "c.conflict-phone-20270101-000000.txt"
        val withCopy = JobGraphBuilder.build(
            scope,
            JobPlanInput(
                conflicts = listOf("c.txt"),
                keepBothConflictCopies = true,
                conflictCopyPaths = mapOf("c.txt" to copyPath),
                localIdentities = mapOf(copyPath to "content://doc/copy"),
            ),
        ).getOrThrow()
        val copyGroup = withCopy.groups.single()
        assertEquals(listOf(key(copyPath, local = "content://doc/copy")), copyGroup.extraPathKeys)
        assertEquals(
            listOf(key(copyPath, local = "content://doc/copy"), key("c.txt")),
            copyGroup.pathKeys,
        )
        assertEquals(emptyList<JobValidationError>(), withCopy.validate())
        // Helper produces the same key for Slice B dynamic copy naming.
        assertEquals(
            key(copyPath, local = "content://doc/copy"),
            JobGraphBuilder.conflictCopyPathKey(scope, copyPath, "content://doc/copy").getOrThrow(),
        )
        assertTrue(JobGraphBuilder.conflictCopyPathKey(scope, "../evil").isFailure)

        // Collisions are rejected: canonical path itself, duplicate mapping,
        // another phase path, and a later phase path.
        fun expectFail(input: JobPlanInput): List<JobValidationCode> {
            val r = JobGraphBuilder.build(scope, input)
            assertTrue("expected failure for $input", r.isFailure)
            return (r.exceptionOrNull() as JobValidationException).codes
        }
        assertTrue(
            JobValidationCode.DUPLICATE_PATH in expectFail(
                JobPlanInput(
                    conflicts = listOf("c.txt"),
                    keepBothConflictCopies = true,
                    conflictCopyPaths = mapOf("c.txt" to "c.txt"),
                ),
            ),
        )
        assertTrue(
            JobValidationCode.DUPLICATE_PATH in expectFail(
                JobPlanInput(
                    conflicts = listOf("c1.txt", "c2.txt"),
                    keepBothConflictCopies = true,
                    conflictCopyPaths = mapOf("c1.txt" to "same-copy.txt", "c2.txt" to "same-copy.txt"),
                ),
            ),
        )
        assertTrue(
            JobValidationCode.DUPLICATE_PATH in expectFail(
                JobPlanInput(
                    uploads = listOf("u.txt"),
                    conflicts = listOf("c.txt"),
                    keepBothConflictCopies = true,
                    conflictCopyPaths = mapOf("c.txt" to "u.txt"),
                ),
            ),
        )
        assertTrue(
            JobValidationCode.DUPLICATE_PATH in expectFail(
                JobPlanInput(
                    conflicts = listOf("c.txt"),
                    expiryPaths = listOf("e.txt"),
                    keepBothConflictCopies = true,
                    baselines = mapOf("e.txt" to JobBaseline()),
                    conflictCopyPaths = mapOf("c.txt" to "e.txt"),
                ),
            ),
        )
        assertTrue(
            JobValidationCode.INVALID_RELATIVE_PATH in expectFail(
                JobPlanInput(
                    conflicts = listOf("c.txt"),
                    keepBothConflictCopies = true,
                    conflictCopyPaths = mapOf("c.txt" to "../evil"),
                ),
            ),
        )
    }

    @Test
    fun deleteAndExpiryKindsRequireBaselineRecords() {
        for ((input, code) in listOf(
            JobPlanInput(deleteRemotes = listOf("r.txt")) to JobValidationCode.MISSING_BASELINE_RECORD,
            JobPlanInput(deleteLocals = listOf("l.txt")) to JobValidationCode.MISSING_BASELINE_RECORD,
            JobPlanInput(expiryPaths = listOf("e.txt")) to JobValidationCode.MISSING_BASELINE_RECORD,
        )) {
            val result = JobGraphBuilder.build(scope, input)
            assertTrue(result.isFailure)
            assertTrue(code in failureCodes(result))
        }
        val valid = JobGraphBuilder.build(
            scope,
            JobPlanInput(
                deleteRemotes = listOf("r.txt"),
                deleteLocals = listOf("l.txt"),
                expiryPaths = listOf("e.txt"),
                baselines = mapOf(
                    "r.txt" to JobBaseline(expectedRemoteSize = 1),
                    "l.txt" to JobBaseline(expectedLocalSize = 1),
                    "e.txt" to JobBaseline(expectedLocalSize = 1),
                ),
            ),
        ).getOrThrow()
        assertEquals(3, valid.groups.size)
        assertEquals(emptyList<JobValidationError>(), valid.validate())
    }

    @Test
    fun keepBothDisabledValidatesConflictPathsButEmitsNoConflictGroups() {
        val valid = JobGraphBuilder.build(
            scope,
            JobPlanInput(conflicts = listOf("a.txt"), keepBothConflictCopies = false),
        ).getOrThrow()
        assertTrue(valid.groups.isEmpty())

        val bad = JobGraphBuilder.build(
            scope,
            JobPlanInput(conflicts = listOf("../evil"), keepBothConflictCopies = false),
        )
        assertTrue(bad.isFailure)
        assertTrue(JobValidationCode.INVALID_RELATIVE_PATH in failureCodes(bad))

        val overlap = JobGraphBuilder.build(
            scope,
            JobPlanInput(
                uploads = listOf("a.txt"),
                conflicts = listOf("a.txt"),
                keepBothConflictCopies = false,
            ),
        )
        assertTrue(overlap.isFailure)
        assertTrue(JobValidationCode.DUPLICATE_PATH in failureCodes(overlap))
    }

    @Test
    fun graphBuilderRejectsDuplicatesOverlapsInvalidPathsBaselinesLocalIdentitiesAndBounds() {
        fun failInput(input: JobPlanInput, vararg expected: JobValidationCode): List<JobValidationError> {
            val result = JobGraphBuilder.build(scope, input)
            assertTrue("expected failure $input", result.isFailure)
            val ex = result.exceptionOrNull() as JobValidationException
            for (code in expected) {
                assertTrue(
                    "expected $code in ${ex.errors.map { it.code }}",
                    ex.errors.any { it.code == code },
                )
            }
            return ex.errors
        }

        // Duplicates within one list and across phases/lists.
        failInput(JobPlanInput(uploads = listOf("a.txt", "a.txt")), JobValidationCode.DUPLICATE_PATH)
        failInput(JobPlanInput(uploads = listOf("a.txt"), downloads = listOf("a.txt")), JobValidationCode.DUPLICATE_PATH)
        failInput(JobPlanInput(downloads = listOf("a.txt"), expiryPaths = listOf("a.txt")), JobValidationCode.DUPLICATE_PATH)
        failInput(
            JobPlanInput(conflicts = listOf("a.txt"), lateConflicts = listOf("a.txt")),
            JobValidationCode.DUPLICATE_PATH,
        )
        failInput(
            JobPlanInput(replaceDownloads = listOf("a.txt"), deleteLocals = listOf("a.txt")),
            JobValidationCode.DUPLICATE_PATH,
        )
        // Invalid path safety in every list family + structured index/phase context.
        val errors = failInput(
            JobPlanInput(uploads = listOf("ok.txt", "../evil"), downloads = listOf("")),
            JobValidationCode.INVALID_RELATIVE_PATH,
            JobValidationCode.ROOT_PATH_NOT_ALLOWED,
        )
        assertTrue(errors.any { it.phaseGroup == JobPhase.UPLOADS && it.index == 1 })
        assertTrue(errors.any { it.phaseGroup == JobPhase.DOWNLOADS && it.index == 0 })
        failInput(JobPlanInput(uploads = listOf("a".repeat(4097))), JobValidationCode.PATH_TOO_LONG)
        // Invalid baselines / local identity / dedupe key / scope.
        failInput(
            JobPlanInput(uploads = listOf("a.txt"), baselines = mapOf("a.txt" to JobBaseline(expectedLocalSize = -1))),
            JobValidationCode.INVALID_BASELINE_SIZE,
        )
        failInput(
            JobPlanInput(downloads = listOf("a.txt"), baselines = mapOf("a.txt" to JobBaseline(expectedRemoteEtag = ""))),
            JobValidationCode.INVALID_BASELINE_ETAG,
        )
        failInput(
            JobPlanInput(uploads = listOf("a.txt"), localIdentities = mapOf("a.txt" to " ")),
            JobValidationCode.INVALID_LOCAL_IDENTITY,
        )
        failInput(
            JobPlanInput(uploads = listOf("a.txt"), dedupeKeys = mapOf("a.txt" to "bad\nkey")),
            JobValidationCode.INVALID_DEDUPE_KEY,
        )
        // Duplicate dedupe keys across two different paths collide in graph validation.
        failInput(
            JobPlanInput(
                uploads = listOf("a.txt", "b.txt"),
                dedupeKeys = mapOf("a.txt" to "same-key", "b.txt" to "same-key"),
            ),
            JobValidationCode.DUPLICATE_DEDUPE_KEY,
        )
        // Scope validation.
        assertTrue(
            JobValidationCode.INVALID_ACCOUNT_BINDING in failureCodes(
                JobGraphBuilder.build(JobScope("bad account"), JobPlanInput(uploads = listOf("a.txt"))),
            ),
        )
        assertTrue(
            JobValidationCode.INVALID_REMOTE_ROOT in failureCodes(
                JobGraphBuilder.build(JobScope("acct-1", "../root"), JobPlanInput(uploads = listOf("a.txt"))),
            ),
        )
        assertTrue(
            JobValidationCode.INVALID_LOCAL_IDENTITY in failureCodes(
                JobGraphBuilder.build(
                    JobScope("acct-1", "sync", "bad\nlocal"),
                    JobPlanInput(uploads = listOf("a.txt")),
                ),
            ),
        )
    }

    @Test
    fun graphValidationRejectsDuplicatesDependenciesCyclesDedupeAndPhaseOrder() {
        fun errors(graph: JobGraph): Set<JobValidationCode> =
            graph.validate().map { it.code }.toSet()

        assertEquals(
            setOf(JobValidationCode.DUPLICATE_GROUP_ID),
            errors(JobGraph(listOf(baseGroup(id = "g1"), baseGroup(id = "g1", jobs = listOf(baseJob(id = "j2", pathKey = key("b.txt"))))))),
        )
        assertEquals(
            setOf(JobValidationCode.DUPLICATE_JOB_ID),
            errors(
                JobGraph(
                    listOf(
                        baseGroup(id = "g1", jobs = listOf(baseJob(id = "j1", pathKey = key("a.txt")))),
                        baseGroup(id = "g2", jobs = listOf(baseJob(id = "j1", pathKey = key("b.txt")))),
                    ),
                ),
            ),
        )
        assertEquals(
            setOf(JobValidationCode.DUPLICATE_PATH_KEY),
            errors(
                JobGraph(
                    listOf(
                        baseGroup(id = "g1", jobs = listOf(baseJob(id = "j1", pathKey = key("a.txt")))),
                        baseGroup(id = "g2", jobs = listOf(baseJob(id = "j2", pathKey = key("a.txt")))),
                    ),
                ),
            ),
        )
        // Shared path inside one group is allowed.
        val shared = baseGroup(
            id = "g1",
            jobs = listOf(
                baseJob(id = "j1", pathKey = key("a.txt")),
                baseJob(id = "j2", pathKey = key("a.txt")),
            ),
        )
        assertEquals(emptyList<JobValidationError>(), JobGraph(listOf(shared)).validate())

        assertTrue(
            JobValidationCode.MISSING_DEPENDENCY in errors(
                JobGraph(listOf(baseGroup(id = "g1", dependencies = listOf("missing")))),
            ),
        )
        assertTrue(
            JobValidationCode.SELF_DEPENDENCY in errors(
                JobGraph(listOf(baseGroup(id = "g1", dependencies = listOf("g1")))),
            ),
        )
        val cyclic = JobGraph(
            listOf(
                baseGroup(
                    id = "g1",
                    jobs = listOf(baseJob(id = "j1", pathKey = key("a.txt"))),
                    dependencies = listOf("g2"),
                ),
                baseGroup(
                    id = "g2",
                    jobs = listOf(baseJob(id = "j2", pathKey = key("b.txt"))),
                    dependencies = listOf("g1"),
                ),
            ),
        )
        assertTrue(JobValidationCode.DEPENDENCY_CYCLE in errors(cyclic))

        // Job dependency cycle and missing dependency.
        val jobMissing = JobGraph(
            listOf(
                baseGroup(
                    id = "g1",
                    jobs = listOf(baseJob(id = "j1", dependencies = listOf("nope"))),
                ),
            ),
        )
        assertTrue(JobValidationCode.MISSING_DEPENDENCY in errors(jobMissing))
        val jobCycle = JobGraph(
            listOf(
                baseGroup(
                    id = "g1",
                    jobs = listOf(baseJob(id = "j1", pathKey = key("a.txt"), dependencies = listOf("j2"))),
                ),
                baseGroup(
                    id = "g2",
                    jobs = listOf(baseJob(id = "j2", pathKey = key("b.txt"), dependencies = listOf("j1"))),
                ),
            ),
        )
        assertTrue(JobValidationCode.DEPENDENCY_CYCLE in errors(jobCycle))

        // Duplicate dedupe keys across groups and job/group.
        val dupDedupe = JobGraph(
            listOf(
                baseGroup(id = "g1", dedupeKey = "k"),
                baseGroup(
                    id = "g2",
                    jobs = listOf(baseJob(id = "j2", pathKey = key("b.txt"))),
                    dedupeKey = "k",
                ),
            ),
        )
        assertTrue(JobValidationCode.DUPLICATE_DEDUPE_KEY in errors(dupDedupe))
        val jobGroupDedupe = JobGraph(
            listOf(
                baseGroup(
                    id = "g1",
                    jobs = listOf(baseJob(id = "j1", dedupeKey = "same")),
                    dedupeKey = "same",
                ),
            ),
        )
        assertTrue(JobValidationCode.DUPLICATE_DEDUPE_KEY in errors(jobGroupDedupe))

        // Phase order violation: download phase before upload phase.
        val downloadGroup = baseGroup(
            id = "g-d",
            kind = JobKind.DOWNLOAD,
            jobs = listOf(baseJob(id = "j-d", kind = JobKind.DOWNLOAD, pathKey = key("d.txt"))),
        )
        val uploadGroup = baseGroup(
            id = "g-u",
            kind = JobKind.UPLOAD,
            jobs = listOf(baseJob(id = "j-u", kind = JobKind.UPLOAD, pathKey = key("u.txt"))),
        )
        assertTrue(JobValidationCode.PHASE_ORDER_VIOLATION in errors(JobGraph(listOf(downloadGroup, uploadGroup))))
        assertEquals(emptyList<JobValidationError>(), JobGraph(listOf(uploadGroup, downloadGroup)).validate())
        assertEquals(emptyList<JobValidationError>(), JobGraph().validate())
    }

    @Test
    fun buildEmptyAndLargePlanDeterministicallyAndInputMutationIsIsolated() {
        val empty = JobGraphBuilder.build(scope, JobPlanInput()).getOrThrow()
        assertTrue(empty.groups.isEmpty())
        assertEquals(0, empty.summary().groupCount)
        assertEquals(emptyList<JobValidationError>(), empty.validate())

        val uploads = (0 until 10_000).map { String.format(Locale.ROOT, "dir/f%05d.txt", it) }
        val mutableUploads = uploads.toMutableList()
        val startNanos = System.nanoTime()
        val graph = JobGraphBuilder.build(scope, JobPlanInput(uploads = mutableUploads)).getOrThrow()
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000
        assertEquals(10_000, graph.groups.size)
        assertEquals(10_000, graph.groups.map { it.id }.toSet().size)
        assertEquals("dir/f00000.txt", graph.groups.first().primaryJob.pathKey.relativePath)
        assertEquals("dir/f09999.txt", graph.groups.last().primaryJob.pathKey.relativePath)
        assertEquals(10_000, graph.summary().phaseCounts[JobPhase.UPLOADS])
        // Generous bound: catches accidental quadratic validation on a large plan.
        assertTrue("10k group build took ${elapsedMs}ms", elapsedMs < 10_000)

        mutableUploads += "dir/added-after-build.txt"
        assertEquals(10_000, graph.groups.size)
        assertTrue(graph.groups.none { it.primaryJob.pathKey.relativePath.endsWith("added-after-build.txt") })
    }

    @Test
    fun callerCollectionsAreDefensivelyCopiedByModelsAndResults() {
        val deps = mutableListOf("other")
        val job = TransferJob(
            id = "j-copy",
            kind = JobKind.UPLOAD,
            pathKey = key("a.txt"),
            dependencies = deps,
        )
        deps += "mutated"
        assertEquals(listOf("other"), job.dependencies)

        val jobs = mutableListOf(job)
        val stages = JobStages.forKind(JobKind.UPLOAD).toMutableList()
        val groupDeps = mutableListOf("g-other")
        val extras = mutableListOf(key("extra.txt"))
        val group = AtomicJobGroup(
            id = "g-copy",
            kind = JobKind.UPLOAD,
            jobs = jobs,
            stages = stages,
            dependencies = groupDeps,
            extraPathKeys = extras,
        )
        jobs.clear()
        stages.clear()
        groupDeps += "mutated"
        extras.clear()
        assertEquals(1, group.jobs.size)
        assertEquals(JobStages.forKind(JobKind.UPLOAD), group.stages)
        assertEquals(listOf("g-other"), group.dependencies)
        assertEquals(1, group.extraPathKeys.size)
        assertEquals(listOf(key("a.txt"), key("extra.txt")), group.pathKeys)

        val groupList = mutableListOf(group)
        val graph = JobGraph(groupList)
        groupList.clear()
        assertEquals(1, graph.groups.size)

        val uploads = mutableListOf("a.txt")
        val baselines = mutableMapOf("a.txt" to JobBaseline(expectedLocalSize = 1))
        val copyPaths = mutableMapOf("a.txt" to "a-copy.txt")
        val input = JobPlanInput(
            uploads = uploads,
            baselines = baselines,
            conflictCopyPaths = copyPaths,
        )
        uploads += "b.txt"
        baselines["a.txt"] = JobBaseline(expectedLocalSize = 999)
        copyPaths["a.txt"] = "other-copy.txt"
        assertEquals(listOf("a.txt"), input.uploads)
        assertEquals(JobBaseline(expectedLocalSize = 1), input.baselines.getValue("a.txt"))
        assertEquals("a-copy.txt", input.conflictCopyPaths.getValue("a.txt"))

        val errorList = mutableListOf(
            JobValidationError(JobValidationCode.INVALID_JOB_ID, "bad"),
        )
        val exception = JobValidationException(errorList)
        errorList.clear()
        assertEquals(1, exception.errors.size)
        assertEquals(1, exception.codes.size)
    }

    @Test
    fun selfDependencyIsReportedOnceAndDeepChainValidationIsStackSafe() {
        val selfJob = baseJob(dependencies = listOf("j1", "j1"))
        val jobErrors = selfJob.validate()
        assertEquals(
            1,
            jobErrors.count { it.code == JobValidationCode.SELF_DEPENDENCY },
        )
        assertEquals(
            0,
            jobErrors.count { it.code == JobValidationCode.INVALID_DEPENDENCY },
        )
        val selfGroup = baseGroup(dependencies = listOf("g1", "g1"))
        val groupErrors = selfGroup.validate()
        assertEquals(
            1,
            groupErrors.count { it.code == JobValidationCode.SELF_DEPENDENCY },
        )
        assertEquals(
            0,
            groupErrors.count { it.code == JobValidationCode.INVALID_DEPENDENCY },
        )

        // 10k-deep group + job dependency chain must not StackOverflow.
        val count = 10_000
        val groups = (0 until count).map { index ->
            val deps = if (index == 0) emptyList() else listOf("gc-${index - 1}")
            val jobDeps = if (index == 0) emptyList() else listOf("jc-${index - 1}")
            AtomicJobGroup(
                id = "gc-$index",
                kind = JobKind.UPLOAD,
                jobs = listOf(
                    TransferJob(
                        id = "jc-$index",
                        kind = JobKind.UPLOAD,
                        pathKey = key("deep/f$index.txt"),
                        dependencies = jobDeps,
                    ),
                ),
                dependencies = deps,
            )
        }
        val startNanos = System.nanoTime()
        val deepErrors = JobGraph(groups).validate()
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000
        assertEquals(emptyList<JobValidationError>(), deepErrors)
        assertTrue("10k dependency validation took ${elapsedMs}ms", elapsedMs < 15_000)

        // Deep cycle is caught iteratively too.
        val cyclic = groups.toMutableList()
        cyclic[0] = cyclic[0].copy(dependencies = listOf("gc-${count - 1}"))
        val cycleErrors = JobGraph(cyclic).validate()
        assertTrue(cycleErrors.any { it.code == JobValidationCode.DEPENDENCY_CYCLE })
    }
}
