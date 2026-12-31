package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import com.webdavsync.data.SyncMode
import com.webdavsync.data.SyncedFileRecord
import com.webdavsync.sync.LocalEntry
import com.webdavsync.sync.Planner
import com.webdavsync.sync.RemoteEntry
import com.webdavsync.sync.RuleIdentity
import com.webdavsync.sync.SafetyApproval
import com.webdavsync.sync.SafetyApprovalRegistry
import com.webdavsync.sync.SafetyBrake
import com.webdavsync.sync.SafetyDirection
import com.webdavsync.sync.SafetyLimits
import com.webdavsync.sync.SafetyPaths
import com.webdavsync.sync.SafetyReason
import com.webdavsync.sync.SafetyTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyTest {

    private fun rule(
        id: String = "r1",
        allow: Boolean = false,
        maxPercent: Int? = null,
        maxCount: Int? = null,
    ) = FolderRule(
        id = id,
        profileId = "p1",
        name = "Rule",
        localTreeUri = "content://com.android.externalstorage.documents/tree/primary%3ATest",
        localLabel = "Test",
        remotePath = "sync",
        mode = SyncMode.TWO_WAY,
        allowMassDeletes = allow,
        massDeleteMaxPercent = maxPercent,
        massDeleteMaxCount = maxCount,
    )

    private fun targets(vararg paths: String, direction: SafetyDirection = SafetyDirection.LOCAL_DELETE) =
        paths.map { SafetyTarget(it, direction) }

    // ---- SYNC-15 path/root validation --------------------------------------

    @Test
    fun pathSafetyRejectsRootBlankTraversalAbsoluteControlAndSeparators() {
        for (root in listOf("", " ", ".", "./", "/")) {
            assertEquals("root form '$root'", SafetyReason.ROOT_PROTECTED, SafetyPaths.validateRelativePath(root))
        }
        for (bad in listOf(
            "..", "../a", "a/../b", "./a", "a/./b", "/abs", "a/", "a//b",
            "a\\b", "a\u0000b", "a\nb", "a\tb", "a\u007fb",
        )) {
            assertEquals("unsafe '$bad'", SafetyReason.UNSAFE_PATH, SafetyPaths.validateRelativePath(bad))
        }
        assertNull(SafetyPaths.validateRelativePath("a.txt"))
        assertNull(SafetyPaths.validateRelativePath("dir/sub/a b.txt"))
        assertFalse(SafetyPaths.isSafeSegment(""))
        assertFalse(SafetyPaths.isSafeSegment("."))
        assertFalse(SafetyPaths.isSafeSegment(".."))
        assertFalse(SafetyPaths.isSafeSegment("a/b"))
        assertFalse(SafetyPaths.isSafeSegment("a\\b"))
        assertFalse(SafetyPaths.isSafeSegment("a\u0000b"))
        assertTrue(SafetyPaths.isSafeSegment("a b.txt"))
    }

    @Test
    fun pathSafetyAllowsLegalEdgeNamesIncludingSpacesDotsUnicodeColonAndPercent() {
        val legal = listOf(
            " leading.txt",
            "trailing.txt ",
            " .leading-dot",
            "trailing-dot. ",
            ".hidden",
            "..double-prefix",
            "suffix..",
            "file:name.txt",
            "100% done.txt",
            "internal spaces.txt",
            "日本語ファイル 😀.txt",
            "a+b=c&d#e.txt",
            "dir with space/. dotted/файл:100%.txt",
        )
        for (name in legal) {
            assertNull("legal name '$name'", SafetyPaths.validateRelativePath(name))
            if ('/' !in name) assertTrue("legal segment '$name'", SafetyPaths.isSafeSegment(name))
        }
        // Unsafe names remain rejected: separators, traversal, control/NUL.
        for (bad in listOf("a\\b", "a\u0000b", "a\nb", "a\tb", "a\u007fb", ".", "..", "a/b")) {
            assertFalse("unsafe segment '$bad'", SafetyPaths.isSafeSegment(bad))
        }
        for (bad in listOf("a\\b", "a\u0000b", "a\nb", "a\tb", "a\u007fb", ".", "..", "a//b", "/a")) {
            assertTrue("unsafe path '$bad'", SafetyPaths.validateRelativePath(bad) != null)
        }
        assertNull("a/b is a legal multi-segment relative path", SafetyPaths.validateRelativePath("a/b"))
    }

    @Test
    fun remoteTargetMustStayStrictlyBelowRuleRoot() {
        assertNull(SafetyPaths.validateRemoteTarget("sync", "sync/a.txt"))
        assertNull(SafetyPaths.validateRemoteTarget("sync/sub", "sync/sub/deep/a.txt"))
        assertNull(SafetyPaths.validateRemoteTarget("", "a.txt"))
        assertEquals(
            SafetyReason.ROOT_PROTECTED,
            SafetyPaths.validateRemoteTarget("sync", ""),
        )
        assertEquals(
            SafetyReason.UNSAFE_PATH,
            SafetyPaths.validateRemoteTarget("sync", "sync"),
        )
        assertEquals(
            SafetyReason.UNSAFE_PATH,
            SafetyPaths.validateRemoteTarget("sync", "other/a.txt"),
        )
        assertEquals(
            SafetyReason.UNSAFE_PATH,
            SafetyPaths.validateRemoteTarget("sync", "sync/../other/a.txt"),
        )
        assertEquals(
            SafetyReason.UNSAFE_PATH,
            SafetyPaths.validateRemoteTarget("sync", "sync//a.txt"),
        )
    }

    @Test
    fun localDeleteGuardsRejectTreeRootUnsavedNamesAndOutsideDocuments() {
        val treeRoot = "content://com.android.externalstorage.documents/tree/primary%3ATest"
        val rootDoc = "$treeRoot/document/primary%3ATest"
        val child = "$treeRoot/document/primary%3ATest%2Fsub%2Fa.txt"
        assertTrue(SafetyPaths.isRootOrTreeUri(treeRoot))
        assertTrue(SafetyPaths.isRootOrTreeUri(rootDoc))
        assertFalse(SafetyPaths.isRootOrTreeUri(child))
        assertFalse(SafetyPaths.isSafeLocalDeleteUri(treeRoot, "root"))
        assertFalse(SafetyPaths.isSafeLocalDeleteUri(rootDoc, "Test"))
        assertFalse(SafetyPaths.isSafeLocalDeleteUri(child, ".."))
        assertFalse(SafetyPaths.isSafeLocalDeleteUri(child, ""))
        assertFalse(SafetyPaths.isSafeLocalDeleteUri(child, "a\u0000b"))
        assertTrue(SafetyPaths.isSafeLocalDeleteUri(child, "a.txt"))
        // Null display names resolve safely from the document id basename.
        assertTrue(SafetyPaths.isSafeLocalDeleteUri(child, null))
        assertEquals("a.txt", SafetyPaths.documentBaseName(child))
        assertFalse(
            "null name with traversal-derived basename must fail closed",
            SafetyPaths.isSafeLocalDeleteUri("$treeRoot/document/primary%3ATest%2F..", null),
        )
        assertFalse(
            "null name with blank/unknown document id must fail closed",
            SafetyPaths.isSafeLocalDeleteUri("content://provider/document/", null),
        )
        assertFalse(
            "tree root still rejected even with null name",
            SafetyPaths.isSafeLocalDeleteUri(treeRoot, null),
        )

        assertTrue(SafetyPaths.isDescendantDocument(treeRoot, child))
        assertTrue(SafetyPaths.isDescendantDocument(rootDoc, child))
        assertFalse(SafetyPaths.isDescendantDocument(treeRoot, treeRoot))
        assertFalse(SafetyPaths.isDescendantDocument(rootDoc, rootDoc))
        assertFalse(
            "outside tree is rejected",
            SafetyPaths.isDescendantDocument(
                treeRoot,
                "$treeRoot/document/primary%3AOther%2Fa.txt",
            ),
        )
        assertFalse(
            "traversal doc id is rejected",
            SafetyPaths.isDescendantDocument(
                treeRoot,
                "$treeRoot/document/primary%3ATest%2F..%2FOther%2Fa.txt",
            ),
        )
        val opaqueRoot = "content://com.example.cloud/tree/abc"
        assertTrue(
            SafetyPaths.isDescendantDocument(opaqueRoot, "content://com.example.cloud/tree/abc/document/opaque-1"),
        )
        assertFalse(
            SafetyPaths.isDescendantDocument(opaqueRoot, "content://other.cloud/tree/abc/document/opaque-1"),
        )
    }

    // ---- fingerprint --------------------------------------------------------

    @Test
    fun fingerprintIsStableSortedAndDirectionSensitive() {
        val a = SafetyTarget("a.txt", SafetyDirection.LOCAL_DELETE)
        val b = SafetyTarget("b.txt", SafetyDirection.REMOTE_DELETE)
        assertEquals(SafetyBrake.fingerprint(listOf(a, b)), SafetyBrake.fingerprint(listOf(b, a)))
        assertEquals(64, SafetyBrake.fingerprint(listOf(a)).length)
        assertNotEquals(
            SafetyBrake.fingerprint(listOf(a, b)),
            SafetyBrake.fingerprint(listOf(a, SafetyTarget("b.txt", SafetyDirection.LOCAL_DELETE))),
        )
        assertNotEquals(
            SafetyBrake.fingerprint(listOf(a, b)),
            SafetyBrake.fingerprint(listOf(a, b, SafetyTarget("c.txt", SafetyDirection.EXPIRY_LOCAL))),
        )
    }

    @Test
    fun fingerprintIsStableForUnicodeAndEdgeNamesAndNormalizesOrderOnly() {
        val unicode = listOf(
            SafetyTarget("日本語 😀.txt", SafetyDirection.LOCAL_DELETE),
            SafetyTarget(" leading.txt", SafetyDirection.REMOTE_DELETE),
            SafetyTarget("file:name%.txt", SafetyDirection.EXPIRY_LOCAL),
        )
        val reordered = listOf(unicode[2], unicode[0], unicode[1])
        val fp = SafetyBrake.fingerprint(unicode)
        assertEquals(fp, SafetyBrake.fingerprint(reordered))
        assertEquals(64, fp.length)
        assertTrue(fp.all { it in '0'..'9' || it in 'a'..'f' })
        // Different unicode normalization/spelling changes the fingerprint.
        assertNotEquals(fp, SafetyBrake.fingerprint(unicode + SafetyTarget("日本語 😀.tx", SafetyDirection.LOCAL_DELETE)))
        assertNotEquals(
            SafetyBrake.fingerprint(listOf(SafetyTarget("\u00e9.txt", SafetyDirection.LOCAL_DELETE))),
            SafetyBrake.fingerprint(listOf(SafetyTarget("e\u0301.txt", SafetyDirection.LOCAL_DELETE))),
        )
    }

    // ---- thresholds / floor / boundaries -----------------------------------

    @Test
    fun countThresholdIsStrictlyGreaterThanMaxAndBoundaryAllowed() {
        val settings = AppSettings(massDeleteMaxPercent = 100, massDeleteMaxCount = 50, massDeleteMinCountForPercent = 5)
        val fifty = (1..50).map { SafetyTarget("f$it.txt", SafetyDirection.LOCAL_DELETE) }
        val allowed = SafetyBrake.evaluate(
            rule = rule(),
            settings = settings,
            localVisibleCount = 1000,
            remoteVisibleCount = 1000,
            trackedCount = 1000,
            targets = fifty,
        )
        assertTrue(allowed.allowed)
        assertEquals(SafetyReason.ALLOWED, allowed.reason)
        assertEquals(50, allowed.deleteCount)
        assertEquals(50, allowed.maxCount)

        val blocked = SafetyBrake.evaluate(
            rule = rule(),
            settings = settings,
            localVisibleCount = 1000,
            remoteVisibleCount = 1000,
            trackedCount = 1000,
            targets = (1..51).map { SafetyTarget("f$it.txt", SafetyDirection.LOCAL_DELETE) },
        )
        assertFalse(blocked.allowed)
        assertEquals(SafetyReason.MASS_DELETE_COUNT, blocked.reason)
        assertEquals(51, blocked.deleteCount)
        assertEquals(1000, blocked.totalCount)
        assertTrue(blocked.message.contains("Sync blocked by safety brake"))
        assertTrue(blocked.anomaly!!.contains("MASS_DELETE_COUNT"))
    }

    @Test
    fun percentThresholdUsesFloorAndStrictGreaterThanAndDocumentedDenominator() {
        val settings = AppSettings(massDeleteMaxPercent = 25, massDeleteMaxCount = 100, massDeleteMinCountForPercent = 5)
        // 5 deletions / 20 tracked = 25% == limit -> allowed.
        val atLimit = SafetyBrake.evaluate(
            rule(), settings, localVisibleCount = 20, remoteVisibleCount = 20, trackedCount = 20,
            targets = (1..5).map { SafetyTarget("f$it.txt", SafetyDirection.LOCAL_DELETE) },
        )
        assertTrue(atLimit.allowed)
        assertEquals(25.0, atLimit.percent, 0.0001)
        // 6 / 20 = 30% > 25% and 6 >= floor -> blocked.
        val over = SafetyBrake.evaluate(
            rule(), settings, localVisibleCount = 20, remoteVisibleCount = 20, trackedCount = 20,
            targets = (1..6).map { SafetyTarget("f$it.txt", SafetyDirection.LOCAL_DELETE) },
        )
        assertFalse(over.allowed)
        assertEquals(SafetyReason.MASS_DELETE_PERCENT, over.reason)
        assertEquals(30.0, over.percent, 0.0001)
        // Tiny library: 4 / 4 = 100% but below floor 5 -> allowed by count/percent.
        val tiny = SafetyBrake.evaluate(
            rule(), settings, localVisibleCount = 4, remoteVisibleCount = 4, trackedCount = 4,
            targets = (1..4).map { SafetyTarget("f$it.txt", SafetyDirection.LOCAL_DELETE) },
        )
        assertTrue(tiny.allowed)
        assertEquals(100.0, tiny.percent, 0.0001)
        // Custom floor: 4 >= 4 now triggers percent brake.
        val lowerFloor = SafetyBrake.evaluate(
            rule(), settings.copy(massDeleteMinCountForPercent = 4),
            localVisibleCount = 4, remoteVisibleCount = 4, trackedCount = 4,
            targets = (1..4).map { SafetyTarget("f$it.txt", SafetyDirection.LOCAL_DELETE) },
        )
        assertFalse(lowerFloor.allowed)
        assertEquals(SafetyReason.MASS_DELETE_PERCENT, lowerFloor.reason)
        // Denominator is max(local, remote, tracked, 1).
        val denominator = SafetyBrake.evaluate(
            rule(), settings.copy(massDeleteMaxCount = 100, massDeleteMinCountForPercent = 2),
            localVisibleCount = 2, remoteVisibleCount = 10, trackedCount = 3,
            targets = (1..2).map { SafetyTarget("f$it.txt", SafetyDirection.LOCAL_DELETE) },
        )
        assertTrue("2/10 = 20% <= 25%", denominator.allowed)
        assertEquals(10, denominator.totalCount)
    }

    @Test
    fun perRuleOverridesApplyWhenValidAndIgnoreCorruptValues() {
        val settings = AppSettings(massDeleteMaxPercent = 25, massDeleteMaxCount = 50, massDeleteMinCountForPercent = 1)
        val targets = (1..5).map { SafetyTarget("f$it.txt", SafetyDirection.LOCAL_DELETE) }
        val blocked = SafetyBrake.evaluate(
            rule(maxPercent = 10), settings, 10, 10, 10, targets,
        )
        assertFalse(blocked.allowed)
        assertEquals(SafetyReason.MASS_DELETE_PERCENT, blocked.reason)
        assertEquals(10, blocked.maxPercent)
        // Corrupt override falls back to global instead of disabling the brake (50% > 25%).
        val corrupt = SafetyBrake.evaluate(
            rule(maxCount = -5, maxPercent = 0), settings.copy(massDeleteMaxPercent = 25), 10, 10, 10, targets,
        )
        assertFalse(corrupt.allowed)
        assertEquals(25, corrupt.maxPercent)
        assertEquals(50, corrupt.maxCount)
        assertTrue(SafetyLimits.validate(AppSettings(massDeleteMaxPercent = 0)).isNotEmpty())
        assertTrue(SafetyLimits.validateRule(rule(maxCount = 0)).isNotEmpty())
        assertTrue(SafetyLimits.validate(AppSettings()).isEmpty())
    }

    // ---- empty-side guard ---------------------------------------------------

    @Test
    fun emptySideGuardBlocksWhenEitherSideIsEmptyWithTrackedOrVisibleItems() {
        val settings = AppSettings()
        val target = listOf(SafetyTarget("a.txt", SafetyDirection.REMOTE_DELETE))
        val localEmpty = SafetyBrake.evaluate(rule(), settings, 0, 5, 5, target)
        assertFalse(localEmpty.allowed)
        assertEquals(SafetyReason.EMPTY_SIDE, localEmpty.reason)

        val remoteEmpty = SafetyBrake.evaluate(
            rule(), settings, 5, 0, 5, listOf(SafetyTarget("a.txt", SafetyDirection.LOCAL_DELETE)),
        )
        assertFalse(remoteEmpty.allowed)
        assertEquals(SafetyReason.EMPTY_SIDE, remoteEmpty.reason)

        val bothEmptyTracked = SafetyBrake.evaluate(
            rule(), settings, 0, 0, 5, listOf(SafetyTarget("a.txt", SafetyDirection.EXPIRY_LOCAL)),
        )
        assertFalse(bothEmptyTracked.allowed)
        assertEquals(SafetyReason.EMPTY_SIDE, bothEmptyTracked.reason)

        val noDestructive = SafetyBrake.evaluate(rule(), settings, 0, 0, 5, emptyList())
        assertTrue(noDestructive.allowed)
        assertEquals(0, noDestructive.deleteCount)
    }

    // ---- unsafe targets cannot be bypassed ---------------------------------

    @Test
    fun unsafeAndRootTargetsAreNeverBypassedByOptOutOrApproval() {
        val settings = AppSettings()
        val bad = listOf(
            SafetyTarget("../escape.txt", SafetyDirection.LOCAL_DELETE),
            SafetyTarget("", SafetyDirection.REMOTE_DELETE),
            SafetyTarget(".", SafetyDirection.LOCAL_DELETE),
            SafetyTarget("/", SafetyDirection.REMOTE_DELETE),
        )
        for (target in bad) {
            val decision = SafetyBrake.evaluate(
                rule = rule(allow = true),
                settings = settings,
                localVisibleCount = 10,
                remoteVisibleCount = 10,
                trackedCount = 10,
                targets = listOf(target),
                approval = SafetyApproval("r1", SafetyBrake.fingerprint(listOf(target)), 9_999_999_999_999L, "nonce-bad"),
                nowMs = 1_000L,
            )
            assertFalse("target ${target.relativePath} must remain blocked", decision.allowed)
            assertTrue(
                decision.reason == SafetyReason.UNSAFE_PATH || decision.reason == SafetyReason.ROOT_PROTECTED,
            )
            assertTrue(decision.unsafePaths.isNotEmpty())
        }
    }

    // ---- opt-out and one-shot approval -------------------------------------

    @Test
    fun optOutBypassesBrakesWithStructuredNoteButNotPathSafety() {
        val settings = AppSettings()
        val targets = (1..6).map { SafetyTarget("f$it.txt", SafetyDirection.LOCAL_DELETE) }
        val decision = SafetyBrake.evaluate(
            rule(allow = true), settings, 10, 10, 10, targets,
        )
        assertTrue(decision.allowed)
        assertEquals(SafetyReason.ALLOWED, decision.reason)
        assertTrue(decision.approvedByOptOut)
        assertFalse(decision.approvedByOneShot)
        assertTrue(decision.message.contains("Allow mass deletes"))
        assertNull(decision.anomaly)
    }

    @Test
    fun oneShotApprovalMatchesExactRuleFingerprintAndExpiryOnlyOnce() {
        val settings = AppSettings()
        val targets = (1..6).map { SafetyTarget("f$it.txt", SafetyDirection.LOCAL_DELETE) }
        val fp = SafetyBrake.fingerprint(targets)
        val blocked = SafetyBrake.evaluate(rule(), settings, 10, 10, 10, targets, nowMs = 5_000L)
        assertFalse(blocked.allowed)
        assertEquals(SafetyReason.MASS_DELETE_PERCENT, blocked.reason)
        assertEquals(fp, blocked.fingerprint)

        val matching = SafetyApproval("r1", fp, expiresAtEpochMs = 10_000L, nonce = "n1")
        val allowed = SafetyBrake.evaluate(rule(), settings, 10, 10, 10, targets, matching, nowMs = 5_000L)
        assertTrue(allowed.allowed)
        assertTrue(allowed.approvedByOneShot)
        assertEquals(fp, allowed.fingerprint)

        val expired = SafetyBrake.evaluate(rule(), settings, 10, 10, 10, targets, matching, nowMs = 10_001L)
        assertFalse(expired.allowed)
        assertEquals(SafetyReason.APPROVAL_MISMATCH, expired.reason)

        val wrongRule = SafetyBrake.evaluate(
            rule(), settings, 10, 10, 10, targets,
            SafetyApproval("other", fp, 10_000L, "n1"), nowMs = 5_000L,
        )
        assertFalse(wrongRule.allowed)
        assertEquals(SafetyReason.APPROVAL_MISMATCH, wrongRule.reason)

        val changedPlan = targets + SafetyTarget("extra.txt", SafetyDirection.LOCAL_DELETE)
        val mismatched = SafetyBrake.evaluate(
            rule(), settings, 10, 10, 10, changedPlan,
            SafetyApproval("r1", fp, 10_000L, "n1"), nowMs = 5_000L,
        )
        assertFalse(mismatched.allowed)
        assertEquals(SafetyReason.APPROVAL_MISMATCH, mismatched.reason)
        assertEquals(SafetyBrake.fingerprint(changedPlan), mismatched.fingerprint)
        assertTrue(mismatched.message.contains("fingerprint mismatch"))
    }

    @Test
    fun approvalNonceReplayAndTtlBoundsFailClosed() {
        val settings = AppSettings()
        val targets = (1..6).map { SafetyTarget("f$it.txt", SafetyDirection.LOCAL_DELETE) }
        val fp = SafetyBrake.fingerprint(targets)
        val now = 5_000L

        val noNonce = SafetyApproval("r1", fp, 10_000L, "")
        val rejectedNonce = SafetyBrake.evaluate(rule(), settings, 10, 10, 10, targets, noNonce, nowMs = now)
        assertFalse(rejectedNonce.allowed)
        assertEquals(SafetyReason.APPROVAL_MISMATCH, rejectedNonce.reason)
        assertTrue(rejectedNonce.message.contains("nonce"))

        val approval = SafetyApproval("r1", fp, 10_000L, "n-unique")
        val replay = SafetyBrake.evaluate(
            rule(), settings, 10, 10, 10, targets, approval, nowMs = now,
            approvalAlreadyConsumed = true,
        )
        assertFalse(replay.allowed)
        assertEquals(SafetyReason.APPROVAL_REPLAY, replay.reason)
        assertTrue(replay.message.contains("already used"))

        // Unbounded/forged long expiry is rejected even with otherwise valid fields.
        val tooLong = SafetyApproval("r1", fp, now + SafetyApproval.MAX_TTL_MS + 1L, "n-long")
        val rejectedLong = SafetyBrake.evaluate(rule(), settings, 10, 10, 10, targets, tooLong, nowMs = now)
        assertFalse(rejectedLong.allowed)
        assertEquals(SafetyReason.APPROVAL_MISMATCH, rejectedLong.reason)
        assertTrue(rejectedLong.message.contains("lifetime"))

        // Parser enforces bounds/nonce/expiry too.
        assertNotNull(SafetyApproval.parse("r1", fp, now + 60_000L, "n1", now))
        assertNull(SafetyApproval.parse("r1", fp, now + SafetyApproval.MAX_TTL_MS + 1L, "n1", now))
        assertNull(SafetyApproval.parse("r1", fp, now, "n1", now))
        assertNull(SafetyApproval.parse("r1", fp, now - 1L, "n1", now))
        assertNull(SafetyApproval.parse("r1", fp, now + 60_000L, "", now))
        assertNull(SafetyApproval.parse("", fp, now + 60_000L, "n1", now))
        assertNull(SafetyApproval.parse("r1", "", now + 60_000L, "n1", now))
        assertNull(SafetyApproval.parse("r".repeat(201), fp, now + 60_000L, "n1", now))
        assertNull(SafetyApproval.parse("r1", fp, now + 60_000L, "n".repeat(129), now))

        // Registry consume is single-use and bounded/synchronized.
        val fresh = SafetyApproval("r1", fp, now + 60_000L, "n-registry")
        assertFalse(SafetyApprovalRegistry.isConsumed(fresh, now))
        assertTrue(SafetyApprovalRegistry.consume(fresh, now))
        assertTrue(SafetyApprovalRegistry.isConsumed(fresh, now))
        assertFalse(SafetyApprovalRegistry.consume(fresh, now))
        // Expired entries purge cleanly.
        val old = SafetyApproval("r1", fp, now + 10L, "n-expire")
        assertTrue(SafetyApprovalRegistry.consume(old, now))
        assertFalse(SafetyApprovalRegistry.isConsumed(old, now + 11L))
    }

    @Test
    fun approvalCannotBypassEmptySideGuardWhenMismatched() {
        val settings = AppSettings()
        val targets = listOf(SafetyTarget("a.txt", SafetyDirection.LOCAL_DELETE))
        val fp = SafetyBrake.fingerprint(targets)
        val expired = SafetyBrake.evaluate(
            rule(allow = false), settings, 0, 5, 5, targets,
            SafetyApproval("r1", fp, 1L, "n1"), nowMs = 2L,
        )
        assertFalse(expired.allowed)
        assertEquals(SafetyReason.APPROVAL_MISMATCH, expired.reason)
        val ok = SafetyBrake.evaluate(
            rule(allow = false), settings, 0, 5, 5, targets,
            SafetyApproval("r1", fp, 100L, "n1"), nowMs = 2L,
        )
        assertTrue(ok.allowed)
        assertTrue(ok.approvedByOneShot)
    }

    // ---- RuleIdentity / settings validation --------------------------------

    @Test
    fun ruleSafetyFieldsAreNotPartOfRuleIdentity() {
        val base = rule()
        assertTrue(
            RuleIdentity.sameIdentity(
                base,
                base.copy(
                    allowMassDeletes = true,
                    massDeleteMaxPercent = 10,
                    massDeleteMaxCount = 5,
                ),
            ),
        )
    }

    @Test
    fun defaultSettingsHaveSafeBrakeDefaultsAndRoundTripValidation() {
        val settings = AppSettings()
        assertEquals(25, settings.massDeleteMaxPercent)
        assertEquals(50, settings.massDeleteMaxCount)
        assertEquals(5, settings.massDeleteMinCountForPercent)
        assertTrue(SafetyLimits.validate(settings).isEmpty())
        assertFalse(SafetyLimits.isValidPercent(0))
        assertFalse(SafetyLimits.isValidPercent(101))
        assertFalse(SafetyLimits.isValidCount(0))
        assertFalse(SafetyLimits.isValidCount(10_001))
        assertFalse(SafetyLimits.isValidMinCount(0))
    }

    // ---- Planner never-synced / untracked protection -----------------------

    @Test
    fun plannerNeverDeletesUntrackedLocalOrRemoteFilesInAnyMode() {
        val local = listOf(LocalEntry("untracked-local.txt", 3, 100L))
        val remote = listOf(RemoteEntry("untracked-remote.txt", 3, 100L))
        val synced = mapOf(
            "gone-local.txt" to SyncedFileRecord(
                localUri = "content://tree/doc/x",
                ruleId = "r1",
                relativePath = "gone-local.txt",
                syncedAtEpochMs = 1L,
                direction = "UPLOAD",
                localSize = 3,
                localModified = 100L,
                remoteSize = 3,
                remoteModified = 100L,
            ),
            "gone-remote.txt" to SyncedFileRecord(
                localUri = "content://tree/doc/y",
                ruleId = "r1",
                relativePath = "gone-remote.txt",
                syncedAtEpochMs = 1L,
                direction = "UPLOAD",
                localSize = 3,
                localModified = 100L,
                remoteSize = 3,
                remoteModified = 100L,
            ),
        )
        // Records exist only for now-deleted gone-* files; untracked local and
        // remote files have no baseline record and must never be deleted.
        for (mode in SyncMode.entries) {
            val plan = Planner.plan(
                mode = mode,
                locals = local,
                remotes = remote,
                includeExtensions = emptyList(),
                excludeExtensions = emptyList(),
                syncedRecords = synced,
                propagateEdits = false,
                propagateDeletions = true,
            )
            assertTrue("$mode must not delete untracked local", "untracked-local.txt" !in plan.deleteLocals)
            assertTrue("$mode must not delete untracked remote", "untracked-remote.txt" !in plan.deleteRemotes)
            assertTrue("$mode no deletes at all", plan.deleteLocals.isEmpty() && plan.deleteRemotes.isEmpty())
            if (mode != SyncMode.DOWNLOAD_ONLY) {
                assertTrue("untracked local is uploaded in $mode", "untracked-local.txt" in plan.uploads)
            }
            if (mode != SyncMode.UPLOAD_ONLY) {
                assertTrue("untracked remote is downloaded in $mode", "untracked-remote.txt" in plan.downloads)
            }
        }
    }

    @Test
    fun plannerDeletesOnlyTrackedUnchangedRecordsAndNeverTombstones() {
        val record = SyncedFileRecord(
            localUri = "content://tree/doc/x",
            ruleId = "r1",
            relativePath = "gone-local.txt",
            syncedAtEpochMs = 1L,
            direction = "UPLOAD",
            localSize = 3,
            localModified = 100L,
            remoteSize = 3,
            remoteModified = 100L,
        )
        // Local gone, remote unchanged -> remote deletion authorized by baseline record.
        val plan = Planner.plan(
            mode = SyncMode.TWO_WAY,
            locals = emptyList(),
            remotes = listOf(RemoteEntry("gone-local.txt", 3, 100L)),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            syncedRecords = mapOf("gone-local.txt" to record),
            propagateDeletions = true,
        )
        assertEquals(listOf("gone-local.txt"), plan.deleteRemotes)

        // A tombstone record must not authorize another deletion.
        val tomb = Planner.plan(
            mode = SyncMode.TWO_WAY,
            locals = emptyList(),
            remotes = listOf(RemoteEntry("gone-local.txt", 3, 100L)),
            includeExtensions = emptyList(),
            excludeExtensions = emptyList(),
            syncedRecords = mapOf("gone-local.txt" to record.copy(tombstone = true)),
            propagateDeletions = true,
        )
        assertTrue(tomb.deleteRemotes.isEmpty())
        assertTrue(tomb.deleteLocals.isEmpty())
    }
    // ---- AUTO-09 MediaStore URI/safety handling ----------------------------

    @Test
    fun mediaStoreRootsAndVirtualFoldersAreNeverDeletable() {
        assertTrue(SafetyPaths.isRootOrTreeUri("mediastore://images"))
        assertTrue(SafetyPaths.isRootOrTreeUri("mediastore://videos"))
        assertTrue(SafetyPaths.isRootOrTreeUri("mediastore://images-videos"))
        assertTrue(SafetyPaths.isRootOrTreeUri("mediastore://images/dir/DCIM%2FCamera"))
        assertTrue(SafetyPaths.isRootOrTreeUri("content://media/external/images/media"))
        assertTrue(SafetyPaths.isRootOrTreeUri("content://media/external/images/media/not-a-number"))
        assertFalse(SafetyPaths.isRootOrTreeUri("content://media/external/images/media/42"))

        assertFalse(SafetyPaths.isSafeLocalDeleteUri("mediastore://images", "Camera roll"))
        assertFalse(SafetyPaths.isSafeLocalDeleteUri("mediastore://images/dir/DCIM", "DCIM"))
        assertFalse(SafetyPaths.isSafeLocalDeleteUri("content://media/external/images/media", "media"))
        assertFalse(SafetyPaths.isSafeLocalDeleteUri("content://media/external/images/media/abc", "abc"))
        assertFalse(SafetyPaths.isSafeLocalDeleteUri("content://media/external/images/media/1", null))
        assertFalse(SafetyPaths.isSafeLocalDeleteUri("content://media/external/images/media/1", ".."))
        assertTrue(SafetyPaths.isSafeLocalDeleteUri("content://media/external/images/media/42", "photo.jpg"))
        assertTrue(SafetyPaths.isSafeLocalDeleteUri("content://media/external/videos/media/7", "clip.mp4"))
    }

    @Test
    fun mediaStoreDescendantChecksRespectCollectionAndRootBoundaries() {
        val image = "content://media/external/images/media/11"
        val video = "content://media/external/videos/media/22"
        assertTrue(SafetyPaths.isDescendantDocument("mediastore://images", image))
        assertTrue(SafetyPaths.isDescendantDocument("mediastore://images-videos", image))
        assertTrue(SafetyPaths.isDescendantDocument("mediastore://images-videos", video))
        assertTrue(SafetyPaths.isDescendantDocument("mediastore://videos", video))
        assertFalse(SafetyPaths.isDescendantDocument("mediastore://images", video))
        assertFalse(SafetyPaths.isDescendantDocument("mediastore://videos", image))
        // Virtual folders, media roots and cross-provider roots are not descendants.
        assertFalse(SafetyPaths.isDescendantDocument("mediastore://images/dir/DCIM", image))
        assertFalse(SafetyPaths.isDescendantDocument("content://media/external/images/media", image))
        assertFalse(SafetyPaths.isDescendantDocument(
            "content://com.android.externalstorage.documents/tree/primary%3ADCIM", image,
        ))
        assertFalse(SafetyPaths.isDescendantDocument(
            "mediastore://images",
            "content://com.android.externalstorage.documents/document/primary%3ADCIM%2Fa.jpg",
        ))
        // Existing SAF descendant behavior remains intact.
        assertTrue(SafetyPaths.isDescendantDocument(
            "content://com.android.externalstorage.documents/tree/primary%3ADCIM/document/primary%3ADCIM",
            "content://com.android.externalstorage.documents/tree/primary%3ADCIM/document/primary%3ADCIM%2Fa.jpg",
        ))
    }
}
