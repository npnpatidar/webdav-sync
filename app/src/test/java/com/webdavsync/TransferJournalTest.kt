package com.webdavsync

import com.webdavsync.data.FolderRule
import com.webdavsync.data.ServerProfile
import com.webdavsync.data.WebDavAuth
import com.webdavsync.sync.JournalAction
import com.webdavsync.sync.JournalCodecError
import com.webdavsync.sync.JournalConflictStage
import com.webdavsync.sync.JournalDecodeResult
import com.webdavsync.sync.JournalEncodeResult
import com.webdavsync.sync.JournalEntry
import com.webdavsync.sync.JournalErrorClass
import com.webdavsync.sync.JournalOutcome
import com.webdavsync.sync.JournalOutcomeDirection
import com.webdavsync.sync.JournalRun
import com.webdavsync.sync.JournalRunPhase
import com.webdavsync.sync.JournalRunSource
import com.webdavsync.sync.JournalRunStatus
import com.webdavsync.sync.JournalStage
import com.webdavsync.sync.JournalState
import com.webdavsync.sync.JournalTempNameKind
import com.webdavsync.sync.JournalTransitionError
import com.webdavsync.sync.TransferJournal
import com.webdavsync.sync.TransferJournalCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Random

/** Pure-JVM tests for XFER-07 S1 transfer journal model, codec and helpers. */
class TransferJournalTest {
    private val now = 1_000_000L

    private fun binding(seed: Char = 'a'): String = seed.toString().repeat(32)
    private fun scope(seed: Char = 'b'): String = seed.toString().repeat(64)

    private fun mkRun(
        runId: String = "run-1",
        ruleId: String = "rule-1",
        profileId: String = "profile-1",
        bindingHash: String = binding(),
        ruleIdentityScope: String = scope(),
        startedAtEpochMs: Long = now - 1_000L,
        updatedAtEpochMs: Long = now - 1_000L,
        status: JournalRunStatus = JournalRunStatus.ACTIVE,
        phase: JournalRunPhase = JournalRunPhase.TRANSFERRING,
        source: JournalRunSource = JournalRunSource.PERIODIC,
        completedCount: Int = 0,
        lastHeartbeatEpochMs: Long = updatedAtEpochMs,
        pendingCleanup: Boolean = false,
    ) = JournalRun(
        runId = runId,
        ruleId = ruleId,
        profileId = profileId,
        bindingHash = bindingHash,
        ruleIdentityScope = ruleIdentityScope,
        startedAtEpochMs = startedAtEpochMs,
        updatedAtEpochMs = updatedAtEpochMs,
        status = status,
        phase = phase,
        source = source,
        completedCount = completedCount,
        lastHeartbeatEpochMs = lastHeartbeatEpochMs,
        pendingCleanup = pendingCleanup,
    )

    private fun mkOutcome(
        direction: JournalOutcomeDirection = JournalOutcomeDirection.UPLOAD,
        localSize: Long = 10L,
        localModified: Long = 500L,
        remoteSize: Long = 20L,
        remoteModified: Long = 600L,
        remoteEtag: String? = "\"etag-1\"",
        localHash: String? = null,
        integrityMismatch: Boolean = false,
        tombstone: Boolean = false,
        removedRelativePath: String? = null,
        checksumVerified: Boolean = false,
        ambiguousRecovery: Boolean = false,
    ) = JournalOutcome(
        direction = direction,
        localSize = localSize,
        localModified = localModified,
        remoteSize = remoteSize,
        remoteModified = remoteModified,
        remoteEtag = remoteEtag,
        localHash = localHash,
        integrityMismatch = integrityMismatch,
        tombstone = tombstone,
        removedRelativePath = removedRelativePath,
        checksumVerified = checksumVerified,
        ambiguousRecovery = ambiguousRecovery,
    )

    private fun mkEntry(
        run: JournalRun = mkRun(),
        relativePath: String = "docs/file.txt",
        action: JournalAction = JournalAction.UPLOAD,
        stage: JournalStage = JournalStage.IN_FLIGHT,
        conflictStage: JournalConflictStage? =
            if (action == JournalAction.CONFLICT_COPY ||
                action == JournalAction.CONFLICT_RESTORE
            ) {
                if (stage == JournalStage.VERIFIED_DONE) JournalConflictStage.DONE
                else if (stage == JournalStage.PLANNED) JournalConflictStage.INTENT
                else JournalConflictStage.COPY_LOCAL
            } else {
                null
            },
        conflictCopyRel: String? =
            if (action == JournalAction.CONFLICT_COPY ||
                action == JournalAction.CONFLICT_RESTORE
            ) {
                "conflicts/copy.txt"
            } else {
                null
            },
        updatedAtEpochMs: Long = now,
        expiresAtEpochMs: Long = TransferJournal.expiresAt(updatedAtEpochMs),
        attemptCount: Int = if (stage == JournalStage.PLANNED) 0 else 1,
        firstAttemptAtEpochMs: Long =
            if (attemptCount > 0) updatedAtEpochMs else 0L,
        localSize: Long = 10L,
        localModified: Long = 500L,
        localHash: String? = null,
        remoteSize: Long? = 20L,
        remoteEtag: String? = "\"etag-1\"",
        remoteModified: Long? = 600L,
        resumeKey: String? = null,
        tempNameKind: JournalTempNameKind = JournalTempNameKind.NONE,
        sidecarPresent: Boolean = false,
        spoolRef: String? = null,
        backupRef: String? = null,
        chunkRef: String? = null,
        outcome: JournalOutcome? = when (stage) {
            JournalStage.INTEGRITY_MARKER -> mkOutcome(integrityMismatch = true)
            JournalStage.VERIFIED_DONE -> when (action) {
                JournalAction.EXPIRY_DELETE -> mkOutcome(tombstone = true)
                JournalAction.DELETE_REMOTE,
                JournalAction.DELETE_LOCAL,
                -> mkOutcome(removedRelativePath = relativePath)
                JournalAction.CONFLICT_COPY,
                JournalAction.CONFLICT_RESTORE,
                JournalAction.DOWNLOAD,
                JournalAction.REPLACE_DOWNLOAD,
                -> mkOutcome(direction = JournalOutcomeDirection.DOWNLOAD)
                else -> mkOutcome(direction = JournalOutcomeDirection.UPLOAD)
            }
            else -> null
        },
        conflictCopyOutcome: JournalOutcome? =
            if ((action == JournalAction.CONFLICT_COPY ||
                    action == JournalAction.CONFLICT_RESTORE) &&
                stage == JournalStage.VERIFIED_DONE
            ) {
                mkOutcome(direction = JournalOutcomeDirection.UPLOAD)
            } else {
                null
            },
        errorClass: JournalErrorClass? = when (stage) {
            JournalStage.FAILED,
            JournalStage.NEEDS_ATTENTION,
            -> JournalErrorClass.NETWORK
            JournalStage.INTEGRITY_MARKER -> JournalErrorClass.INTEGRITY_MISMATCH
            else -> null
        },
        integrity: Boolean = stage == JournalStage.INTEGRITY_MARKER,
    ): JournalEntry = JournalEntry(
        entryKey = TransferJournal.entryKeyFor(
            run.ruleId,
            relativePath,
            action,
            conflictCopyRel,
        ),
        runId = run.runId,
        ruleId = run.ruleId,
        profileId = run.profileId,
        bindingHash = run.bindingHash,
        relativePath = relativePath,
        action = action,
        stage = stage,
        conflictStage = conflictStage,
        localSize = localSize,
        localModified = localModified,
        localHash = localHash,
        remoteSize = remoteSize,
        remoteEtag = remoteEtag,
        remoteModified = remoteModified,
        resumeKey = resumeKey,
        tempNameKind = tempNameKind,
        sidecarPresent = sidecarPresent,
        spoolRef = spoolRef,
        conflictCopyRel = conflictCopyRel,
        backupRef = backupRef,
        chunkRef = chunkRef,
        attemptCount = attemptCount,
        firstAttemptAtEpochMs = firstAttemptAtEpochMs,
        updatedAtEpochMs = updatedAtEpochMs,
        expiresAtEpochMs = expiresAtEpochMs,
        outcome = outcome,
        conflictCopyOutcome = conflictCopyOutcome,
        errorClass = errorClass,
        integrity = integrity,
    )

    private fun mkState(
        runs: List<JournalRun>,
        entries: List<JournalEntry>,
        configGeneration: Long = 0L,
        updatedAtEpochMs: Long = now,
    ) = JournalState(
        schemaVersion = TransferJournal.SCHEMA_VERSION,
        configGeneration = configGeneration,
        updatedAtEpochMs = updatedAtEpochMs,
        entries = entries,
        runs = runs,
    )

    private fun encodeOrFail(state: JournalState): String {
        val result = TransferJournalCodec.encode(state)
        assertTrue("expected encodable state, got $result", result is JournalEncodeResult.Valid)
        return (result as JournalEncodeResult.Valid).json
    }

    private fun decodeValid(raw: String): JournalState {
        val result = TransferJournalCodec.decode(raw)
        assertTrue("expected valid decode, got $result", result is JournalDecodeResult.Valid)
        return (result as JournalDecodeResult.Valid).state
    }

    private fun assertInvalid(raw: String?, expected: JournalCodecError? = null) {
        val result = TransferJournalCodec.decode(raw)
        assertTrue("expected invalid, got $result", result is JournalDecodeResult.Invalid)
        if (expected != null) {
            assertEquals(expected, (result as JournalDecodeResult.Invalid).reason)
        }
    }

    private fun assertInvalidBytes(bytes: ByteArray?, expected: JournalCodecError? = null) {
        val result = TransferJournalCodec.decode(bytes)
        assertTrue("expected invalid, got $result", result is JournalDecodeResult.Invalid)
        if (expected != null) {
            assertEquals(expected, (result as JournalDecodeResult.Invalid).reason)
        }
    }

    private fun richState(): JournalState {
        val run = mkRun()
        val entries = listOf(
            mkEntry(
                run = run,
                relativePath = "docs/upload.txt",
                action = JournalAction.UPLOAD,
                stage = JournalStage.IN_FLIGHT,
                resumeKey = "1".repeat(32),
                tempNameKind = JournalTempNameKind.STABLE,
                sidecarPresent = true,
            ),
            mkEntry(
                run = run,
                relativePath = "docs/download.bin",
                action = JournalAction.DOWNLOAD,
                stage = JournalStage.LOCAL_BACKED_UP,
                resumeKey = "2".repeat(32),
                tempNameKind = JournalTempNameKind.RANDOM,
                sidecarPresent = true,
                localHash = "3".repeat(64),
            ),
            mkEntry(
                run = run,
                relativePath = "docs/delete-remote.txt",
                action = JournalAction.DELETE_REMOTE,
                stage = JournalStage.VERIFIED_DONE,
            ),
            mkEntry(
                run = run,
                relativePath = "docs/expired.txt",
                action = JournalAction.EXPIRY_DELETE,
                stage = JournalStage.VERIFIED_DONE,
            ),
            mkEntry(
                run = run,
                relativePath = "docs/conflict.txt",
                action = JournalAction.CONFLICT_COPY,
                stage = JournalStage.VERIFIED_DONE,
                conflictCopyRel = "docs/conflict.copy.txt",
            ),
            mkEntry(
                run = run,
                relativePath = "docs/integrity.txt",
                action = JournalAction.UPLOAD,
                stage = JournalStage.INTEGRITY_MARKER,
            ),
            mkEntry(
                run = run,
                relativePath = "docs/failed.txt",
                action = JournalAction.UPLOAD,
                stage = JournalStage.FAILED,
            ),
        )
        return mkState(listOf(run), entries, configGeneration = 3L)
    }

    // ---- codec roundtrip / canonicalization --------------------------------

    @Test
    fun codecRoundTripIsDeterministicCanonicalAndSortsState() {
        val runA = mkRun(runId = "run-b", ruleId = "rule-b")
        val runB = mkRun(runId = "run-a", ruleId = "rule-a")
        val entries = listOf(
            mkEntry(run = runB, relativePath = "z.txt", action = JournalAction.UPLOAD),
            mkEntry(run = runA, relativePath = "a.txt", action = JournalAction.REPLACE_UPLOAD),
        )
        val unsorted = mkState(listOf(runA, runB), entries, configGeneration = 7L)
        val normalized = TransferJournal.normalizeState(unsorted)
        assertEquals(listOf("run-a", "run-b"), normalized.runs.map { it.runId })
        assertTrue(normalized.entries.zipWithNext().all { it.first.entryKey <= it.second.entryKey })

        val first = encodeOrFail(unsorted)
        val second = encodeOrFail(unsorted)
        assertEquals("same state must encode identically", first, second)
        val reversed = encodeOrFail(unsorted.copy(
            runs = unsorted.runs.reversed(),
            entries = unsorted.entries.reversed(),
        ))
        assertEquals("canonical encoding must ignore input list order", first, reversed)
        assertFalse("compact JSON must not contain newlines", first.contains('\n'))
        assertTrue(first.startsWith("{\"schemaVersion\":1,\"configGeneration\":7,"))
        assertTrue(first.length <= TransferJournal.MAX_SERIALIZED_BYTES)

        val decoded = decodeValid(first)
        assertEquals(normalized, decoded)
        assertEquals(first, encodeOrFail(decoded))

        val rich = richState()
        val richJson = encodeOrFail(rich)
        assertEquals("rich state roundtrip", TransferJournal.normalizeState(rich), decodeValid(richJson))
        assertEquals(richJson, encodeOrFail(decodeValid(richJson)))
    }

    @Test
    fun unknownVersionLegacyAndUnknownFieldsAreRejectedFailClosed() {
        val json = encodeOrFail(mkState(listOf(mkRun()), listOf(mkEntry())))
        assertInvalid(json.replace("\"schemaVersion\":1", "\"schemaVersion\":2"), JournalCodecError.UNSUPPORTED_VERSION)
        assertInvalid(json.replace("\"schemaVersion\":1", "\"schemaVersion\":0"), JournalCodecError.UNSUPPORTED_VERSION)
        assertInvalid(json.replace("\"schemaVersion\":1,", ""), JournalCodecError.INVALID_SCHEMA)
        assertInvalid(json.replace("\"schemaVersion\":1", "\"schemaVersion\":\"1\""), JournalCodecError.INVALID_FIELD)
        assertInvalid(json.replace("\"schemaVersion\":1", "\"schemaVersion\":1.5"), JournalCodecError.INVALID_FIELD)
        assertInvalid(json.dropLast(1) + ",\"unknownRootField\":true}", JournalCodecError.INVALID_SCHEMA)
        assertInvalid(json.replace("\"entryKey\":", "\"unknownEntryField\":1,\"entryKey\":"), JournalCodecError.INVALID_SCHEMA)
        assertInvalid(json.replace("\"entries\":[", "\"entriesTypos\":["), JournalCodecError.INVALID_SCHEMA)
        assertInvalid(json.replace("\"pendingCleanup\":false", "\"pendingCleanupTypo\":false"), JournalCodecError.INVALID_SCHEMA)
        val richJson = encodeOrFail(richState())
        assertInvalid(
            richJson.replace("\"ambiguousRecovery\":false", "\"ambiguousRecoveryTypo\":false"),
            JournalCodecError.INVALID_SCHEMA,
        )
        assertInvalid("[]")
        assertInvalid("{}")
        assertInvalid("null")
        assertInvalid("\"journal\"")
        assertInvalidBytes("{}".toByteArray(StandardCharsets.UTF_8))
    }

    @Test
    fun malformedTruncatedOversizedDuplicateDeepControlAndInvalidUtf8FailClosed() {
        val json = encodeOrFail(mkState(listOf(mkRun()), listOf(mkEntry())))
        assertInvalid(null as String?, JournalCodecError.EMPTY)
        assertInvalid("", JournalCodecError.EMPTY)
        assertInvalidBytes(ByteArray(0), JournalCodecError.EMPTY)
        assertInvalid("{", JournalCodecError.MALFORMED_JSON)
        assertInvalid(json.dropLast(1), JournalCodecError.MALFORMED_JSON)
        assertInvalid(json + " trailing", JournalCodecError.MALFORMED_JSON)
        assertInvalid(" ".repeat(TransferJournal.MAX_SERIALIZED_BYTES + 1), JournalCodecError.OVERSIZED)
        assertInvalidBytes(ByteArray(TransferJournal.MAX_SERIALIZED_BYTES + 1), JournalCodecError.OVERSIZED)
        assertInvalid(
            json.dropLast(1) + ",\"schemaVersion\":1}",
            JournalCodecError.DUPLICATE_KEY,
        )
        assertInvalid(
            json.replace(
                "\"ruleId\":\"rule-1\"",
                "\"ruleId\":\"rule-1\",\"\\u0072uleId\":\"rule-2\"",
            ),
            JournalCodecError.DUPLICATE_KEY,
        )
        val deep = "[".repeat(TransferJournal.MAX_JSON_DEPTH + 5) +
            "0" + "]".repeat(TransferJournal.MAX_JSON_DEPTH + 5)
        assertInvalid(deep, JournalCodecError.DEPTH_EXCEEDED)
        assertInvalid(
            json.replace("\"rule-1\"", "\"rule-\u0001\""),
            JournalCodecError.MALFORMED_JSON,
        )
        assertInvalid(
            json.replace("\"rule-1\"", "\"rule-\\u0001\""),
            JournalCodecError.INVALID_FIELD,
        )
        assertInvalid("\uD800", JournalCodecError.INVALID_UTF8)
        assertInvalidBytes(byteArrayOf('{'.code.toByte(), 0xFF.toByte(), '}'.code.toByte()), JournalCodecError.INVALID_UTF8)
        assertInvalid(json.replace("\"rule-1\"", "\"rule-\uD800\""), JournalCodecError.INVALID_UTF8)
    }

    @Test
    fun invalidSchemaEnumsFieldsAndCapsAreRejectedWithoutThrowing() {
        val base = mkState(listOf(mkRun()), listOf(mkEntry()))
        val json = encodeOrFail(base)
        assertInvalid(
            json.replace("\"stage\":\"IN_FLIGHT\"", "\"stage\":\"NOT_A_STAGE\""),
            JournalCodecError.INVALID_SCHEMA,
        )
        assertInvalid(
            json.replace("\"action\":\"UPLOAD\"", "\"action\":\"BOGUS\""),
            JournalCodecError.INVALID_SCHEMA,
        )
        assertInvalid(
            json.replace("\"errorClass\":null", "\"errorClass\":\"raw exception prose\""),
            JournalCodecError.INVALID_SCHEMA,
        )
        assertInvalid(
            json.replace("\"localSize\":10", "\"localSize\":-1"),
            JournalCodecError.INVALID_FIELD,
        )
        assertInvalid(
            json.replace("\"relativePath\":\"docs/file.txt\"", "\"relativePath\":\"../escape.txt\""),
            JournalCodecError.INVALID_FIELD,
        )
        assertInvalid(
            json.replace("\"relativePath\":\"docs/file.txt\"", "\"relativePath\":\"/absolute.txt\""),
            JournalCodecError.INVALID_FIELD,
        )
        assertInvalid(
            json.replace(binding(), "zz" + "a".repeat(30)),
            JournalCodecError.INVALID_FIELD,
        )
        assertInvalid(
            json.replace("\"relativePath\":\"docs/file.txt\"", "\"relativePath\":\"${"a".repeat(513)}\""),
            JournalCodecError.CAP_EXCEEDED,
        )
        assertInvalid(
            json.replace("\"attemptCount\":1", "\"attemptCount\":0"),
            JournalCodecError.INVALID_FIELD,
        )
        assertInvalid(
            json.replace("\"expiresAtEpochMs\":${TransferJournal.expiresAt(now)}", "\"expiresAtEpochMs\":${now - 1}"),
            JournalCodecError.INVALID_FIELD,
        )

        val run = mkRun()
        val tooMany = (0 until TransferJournal.MAX_ENTRIES + 1).map { i ->
            mkEntry(run = run, relativePath = "f/$i.txt", action = JournalAction.UPLOAD)
        }
        val overEntries = mkState(listOf(run), tooMany)
        assertEquals(JournalCodecError.CAP_EXCEEDED, (TransferJournalCodec.encode(overEntries) as JournalEncodeResult.Invalid).reason)

        val overPerRule = (0 until TransferJournal.MAX_ENTRIES_PER_RULE + 1).map { i ->
            mkEntry(run = run, relativePath = "g/$i.txt", action = JournalAction.UPLOAD)
        }
        assertEquals(
            JournalCodecError.CAP_EXCEEDED,
            (TransferJournalCodec.encode(mkState(listOf(run), overPerRule)) as JournalEncodeResult.Invalid).reason,
        )

        val nineRuns = (0 until TransferJournal.MAX_RUNS + 1).map { i ->
            mkRun(runId = "run-$i", ruleId = "rule-$i")
        }
        assertEquals(
            JournalCodecError.CAP_EXCEEDED,
            (TransferJournalCodec.encode(mkState(nineRuns, emptyList())) as JournalEncodeResult.Invalid).reason,
        )
    }

    @Test
    fun byteCapRejectsOversizedEncodeAndPruneEvictsEvictableEntriesDeterministically() {
        val run1 = mkRun(runId = "run-1", ruleId = "rule-1")
        val run2 = mkRun(runId = "run-2", ruleId = "rule-2")
        val longPathPrefix = "a".repeat(470)
        val entries = buildList {
            for (i in 0 until 100) {
                add(
                    mkEntry(
                        run = run1,
                        relativePath = "$longPathPrefix/f$i.txt",
                        action = JournalAction.UPLOAD,
                        stage = JournalStage.PLANNED,
                        updatedAtEpochMs = now + i,
                        remoteEtag = "e".repeat(512),
                        spoolRef = "s".repeat(500),
                        backupRef = "b".repeat(500),
                    ),
                )
            }
            for (i in 0 until 100) {
                add(
                    mkEntry(
                        run = run2,
                        relativePath = "q/$longPathPrefix/f$i.txt",
                        action = JournalAction.UPLOAD,
                        stage = JournalStage.PLANNED,
                        updatedAtEpochMs = now + 100 + i,
                        remoteEtag = "e".repeat(512),
                        spoolRef = "s".repeat(500),
                        backupRef = "b".repeat(500),
                    ),
                )
            }
        }
        val state = mkState(listOf(run1, run2), entries)
        assertNull("test fixture must be structurally valid", TransferJournal.validateState(state))
        val encoded = TransferJournalCodec.encode(state)
        assertTrue("expected byte-cap rejection, got $encoded", encoded is JournalEncodeResult.Invalid)
        assertEquals(JournalCodecError.OVERSIZED, (encoded as JournalEncodeResult.Invalid).reason)

        val pruned = TransferJournal.prune(state, nowMs = 0L)
        assertTrue(pruned.entries.size < entries.size)
        val prunedJson = encodeOrFail(pruned)
        assertTrue(prunedJson.toByteArray(StandardCharsets.UTF_8).size <= TransferJournal.MAX_SERIALIZED_BYTES)
        assertNull(TransferJournal.validateState(pruned))
        assertEquals(pruned, TransferJournal.prune(state, nowMs = 0L))
    }

    // ---- privacy / binding / hashing ---------------------------------------

    @Test
    fun prohibitedSecretsUrlsCredentialsAndBodiesCannotValidateOrSerialize() {
        val entry = mkEntry()
        assertTrue(TransferJournal.isValidState(mkState(listOf(mkRun()), listOf(entry))))
        assertTrue(TransferJournal.isValidEntry(entry))

        val prohibitedValues = listOf(
            "https://dav.example.com/secret",
            "content://tree/primary%3ASecret",
            "Authorization: Bearer sk-secret-token",
            "password=hunter2",
            "-----BEGIN PRIVATE KEY-----",
            "<d:error xmlns:d=\"DAV:\">secret</d:error>",
            "<?xml version=\"1.0\"?>",
            "http://host/dav",
            "token=abc123",
        )
        for (value in prohibitedValues) {
            assertTrue("marker must be rejected: $value", TransferJournal.containsProhibitedContent(value))
            val badPath = entry.copy(relativePath = value)
            assertEquals(
                JournalCodecError.PROHIBITED_CONTENT,
                TransferJournal.validateEntry(badPath),
            )
            val badRule = entry.copy(ruleId = value)
            assertEquals(
                JournalCodecError.PROHIBITED_CONTENT,
                TransferJournal.validateEntry(badRule),
            )
            val badEtag = entry.copy(remoteEtag = value)
            assertEquals(
                JournalCodecError.PROHIBITED_CONTENT,
                TransferJournal.validateEntry(badEtag),
            )
            val badBackup = entry.copy(backupRef = value)
            assertEquals(
                JournalCodecError.PROHIBITED_CONTENT,
                TransferJournal.validateEntry(badBackup),
            )
            val badState = mkState(listOf(mkRun()), listOf(badEtag))
            val encoded = TransferJournalCodec.encode(badState)
            assertTrue(encoded is JournalEncodeResult.Invalid)
            assertEquals(
                JournalCodecError.PROHIBITED_CONTENT,
                (encoded as JournalEncodeResult.Invalid).reason,
            )
            assertNull(TransferJournalCodec.encodeOrNull(badState))
        }

        // A valid entry's encoded output contains only the allowlisted
        // logical relative path/ETag; toString redacts paths and refs too.
        val sensitivePath = "docs/private-tax-return.pdf"
        val sensitiveEtag = "\"opaque-etag-123\""
        val valid = entry.copy(
            relativePath = sensitivePath,
            entryKey = TransferJournal.entryKeyFor(
                entry.ruleId,
                sensitivePath,
                entry.action,
                entry.conflictCopyRel,
            ),
            remoteEtag = sensitiveEtag,
            backupRef = "private-backup-ref",
            spoolRef = "private-spool-ref",
        )
        assertTrue(TransferJournal.isValidEntry(valid))
        val json = encodeOrFail(mkState(listOf(mkRun()), listOf(valid)))
        assertTrue("logical relative path is persisted for reconciliation", json.contains(sensitivePath))
        assertFalse(json.contains("https://"))
        assertFalse(json.contains("://"))
        assertFalse(json.contains("Bearer "))
        assertFalse(json.contains("password="))
        assertFalse(json.contains("PRIVATE KEY"))
        assertFalse(json.contains("<d:error"))
        val text = valid.toString()
        assertFalse(text.contains(sensitivePath))
        assertFalse(text.contains(sensitiveEtag))
        assertFalse(text.contains("private-backup-ref"))
        assertFalse(text.contains("private-spool-ref"))
        val stateText = mkState(listOf(mkRun()), listOf(valid)).toString()
        assertFalse(stateText.contains(sensitivePath))
        assertFalse(stateText.contains(sensitiveEtag))
        val outcome = mkOutcome(
            remoteEtag = sensitiveEtag,
            localHash = "9".repeat(64),
            removedRelativePath = sensitivePath,
        )
        val outcomeText = outcome.toString()
        assertFalse(outcomeText.contains(sensitivePath))
        assertFalse(outcomeText.contains(sensitiveEtag))
        assertFalse(outcomeText.contains("9".repeat(64)))
        val run = mkRun()
        val runText = run.toString()
        assertFalse(runText.contains(run.bindingHash))
        assertFalse(runText.contains(run.ruleIdentityScope))
    }

    @Test
    fun bindingAndKeyHelpersAreDeterministicDomainSeparatedAndHashOnly() {
        val rule = FolderRule(
            id = "rule-1",
            profileId = "profile-1",
            name = "Secret Folder",
            localTreeUri = "content://tree/primary%3ATaxReturns",
            localLabel = "TaxReturns",
            remotePath = "photos/2026",
            encryptionEnabled = true,
            encryptedPassphrase = "ENC_PASSPHRASE_CIPHER",
        )
        val profile = ServerProfile(
            id = "profile-1",
            name = "Home",
            baseUrl = "https://alice:topsecret@dav.example.com/remote.php/dav/files/alice",
            username = "alice@example.com",
            encryptedPassword = "ENC_PASSWORD_CIPHER",
            auth = WebDavAuth.DIGEST,
        )
        val h1 = TransferJournal.bindingHashFor(rule, profile)
        val h2 = TransferJournal.bindingHashFor(rule, profile)
        assertEquals(h1, h2)
        assertTrue(TransferJournal.isLowerHex(h1, 32))
        assertFalse(h1.contains("alice"))
        assertFalse(h1.contains("topsecret"))
        assertFalse(h1.contains("dav.example.com"))
        assertFalse(h1.contains("TaxReturns"))
        assertFalse(h1.contains("ENC_PASSPHRASE_CIPHER"))

        val changedUrl = TransferJournal.bindingHashFor(
            rule,
            profile.copy(baseUrl = "https://dav.example.com/other"),
        )
        val changedUser = TransferJournal.bindingHashFor(rule, profile.copy(username = "bob"))
        val changedAuth = TransferJournal.bindingHashFor(rule, profile.copy(auth = WebDavAuth.BASIC))
        val changedTree = TransferJournal.bindingHashFor(
            rule.copy(localTreeUri = "content://tree/primary%3AOther"),
            profile,
        )
        val changedPassphrase = TransferJournal.bindingHashFor(
            rule.copy(encryptedPassphrase = "ENC_OTHER"),
            profile,
        )
        assertNotEquals(h1, changedUrl)
        assertNotEquals(h1, changedUser)
        assertNotEquals(h1, changedAuth)
        assertNotEquals(h1, changedTree)
        assertNotEquals(h1, changedPassphrase)
        assertEquals(
            TransferJournal.ruleIdentityScopeFor(rule, profile),
            TransferJournal.ruleIdentityScopeFor(rule.copy(name = "Renamed"), profile),
        )

        val key1 = TransferJournal.entryKeyFor("rule-1", "a.txt", JournalAction.UPLOAD)
        val key2 = TransferJournal.entryKeyFor("rule-1", "a.txt", JournalAction.UPLOAD)
        assertEquals(key1, key2)
        assertTrue(TransferJournal.isLowerHex(key1, 64))
        assertNotEquals(key1, TransferJournal.entryKeyFor("rule-1", "a.txt", JournalAction.DOWNLOAD))
        assertNotEquals(key1, TransferJournal.entryKeyFor("rule-2", "a.txt", JournalAction.UPLOAD))
        assertNotEquals(key1, TransferJournal.entryKeyFor("rule-1", "b.txt", JournalAction.UPLOAD))
        assertNotEquals(
            TransferJournal.entryKeyFor("rule-1", "a.txt", JournalAction.CONFLICT_COPY, null),
            TransferJournal.entryKeyFor("rule-1", "a.txt", JournalAction.CONFLICT_COPY, "copy.txt"),
        )
        assertEquals(
            TransferJournal.domainHashHex("domain-a", "x", "y"),
            TransferJournal.domainHashHex("domain-a", "x", "y"),
        )
        assertNotEquals(
            TransferJournal.domainHashHex("domain-a", "x", "y"),
            TransferJournal.domainHashHex("domain-b", "x", "y"),
        )
        assertNotEquals(
            TransferJournal.domainHashHex("domain-a", "xy", ""),
            TransferJournal.domainHashHex("domain-a", "x", "y"),
        )
        assertTrue(TransferJournal.isLowerHex(TransferJournal.sha256Hex("abc".toByteArray()), 64))
        assertNotEquals(
            TransferJournal.configKeyFor(1L, "rule-1"),
            TransferJournal.configKeyFor(2L, "rule-1"),
        )
        assertNotEquals(
            TransferJournal.configKeyFor(1L, "rule-1"),
            TransferJournal.configKeyFor(1L, "rule-2"),
        )
    }

    // ---- lifecycle / validation --------------------------------------------

    @Test
    fun entryStageTransitionsOutcomeConsistencyAndAttemptOrdering() {
        val planned = mkEntry(stage = JournalStage.PLANNED)
        val inFlight = mkEntry(stage = JournalStage.IN_FLIGHT)
        val done = mkEntry(stage = JournalStage.VERIFIED_DONE)
        assertTrue(TransferJournal.isValidEntry(planned))
        assertTrue(TransferJournal.isValidEntry(inFlight))
        assertTrue(TransferJournal.isValidEntry(done))
        assertNull(TransferJournal.validateTransition(planned, inFlight))
        assertNull(TransferJournal.validateTransition(inFlight, done))
        assertEquals(
            JournalTransitionError.INVALID_TRANSITION,
            TransferJournal.validateTransition(planned, done),
        )
        assertEquals(
            JournalTransitionError.INVALID_TRANSITION,
            TransferJournal.validateTransition(done, inFlight.copy(attemptCount = 2)),
        )
        assertNull(TransferJournal.validateTransition(inFlight, inFlight))
        val otherPath = inFlight.copy(
            relativePath = "docs/other.txt",
            entryKey = TransferJournal.entryKeyFor("rule-1", "docs/other.txt", JournalAction.UPLOAD),
        )
        assertEquals(
            JournalTransitionError.INVALID_TRANSITION,
            TransferJournal.validateTransition(inFlight, otherPath),
        )
        val attemptTwo = inFlight.copy(attemptCount = 2)
        assertEquals(
            JournalTransitionError.INVALID_TRANSITION,
            TransferJournal.validateTransition(attemptTwo, inFlight),
        )
        val invalidTarget = inFlight.copy(entryKey = "f".repeat(64))
        assertEquals(
            JournalTransitionError.INVALID_TARGET,
            TransferJournal.validateTransition(inFlight, invalidTarget),
        )

        // Forward trash/download stages are valid.
        val trashIntent = mkEntry(
            relativePath = "docs/replace.bin",
            action = JournalAction.REPLACE_UPLOAD,
            stage = JournalStage.REMOTE_TRASH_INTENT,
        )
        val trashed = trashIntent.copy(stage = JournalStage.REMOTE_TRASHED)
        val promoted = trashed.copy(
            stage = JournalStage.PROMOTED,
            action = JournalAction.REPLACE_UPLOAD,
        )
        assertNull(TransferJournal.validateTransition(trashIntent, trashed))
        assertNull(TransferJournal.validateTransition(trashed, promoted))

        // Conflict stages must advance monotonically and complete together.
        val conflictLocal = mkEntry(
            relativePath = "docs/conflict.txt",
            action = JournalAction.CONFLICT_COPY,
            stage = JournalStage.IN_FLIGHT,
            conflictStage = JournalConflictStage.COPY_LOCAL,
            conflictCopyRel = "docs/conflict.copy.txt",
        )
        val conflictUploaded = mkEntry(
            relativePath = "docs/conflict.txt",
            action = JournalAction.CONFLICT_COPY,
            stage = JournalStage.IN_FLIGHT,
            conflictStage = JournalConflictStage.COPY_UPLOADED,
            conflictCopyRel = "docs/conflict.copy.txt",
            conflictCopyOutcome = mkOutcome(direction = JournalOutcomeDirection.UPLOAD),
        )
        val conflictBack = conflictLocal.copy(conflictStage = JournalConflictStage.INTENT)
        assertTrue(TransferJournal.isValidEntry(conflictLocal))
        assertTrue(TransferJournal.isValidEntry(conflictUploaded))
        assertNull(TransferJournal.validateTransition(conflictLocal, conflictUploaded))
        assertEquals(
            JournalTransitionError.INVALID_CONFLICT_TRANSITION,
            TransferJournal.validateTransition(conflictUploaded, conflictBack),
        )
        val conflictDone = mkEntry(
            relativePath = "docs/conflict.txt",
            action = JournalAction.CONFLICT_COPY,
            stage = JournalStage.VERIFIED_DONE,
            conflictStage = JournalConflictStage.DONE,
            conflictCopyRel = "docs/conflict.copy.txt",
        )
        assertTrue(TransferJournal.isValidEntry(conflictDone))
        assertNull(TransferJournal.validateTransition(conflictUploaded, conflictDone))

        // Outcome/stage consistency failures.
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(done.copy(outcome = null)),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(inFlight.copy(outcome = mkOutcome())),
        )
        val marker = mkEntry(stage = JournalStage.INTEGRITY_MARKER)
        assertTrue(TransferJournal.isValidEntry(marker))
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(marker.copy(integrity = false)),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(
                marker.copy(outcome = mkOutcome(integrityMismatch = false)),
            ),
        )
        val failed = mkEntry(stage = JournalStage.FAILED)
        assertTrue(TransferJournal.isValidEntry(failed))
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(failed.copy(errorClass = null)),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(done.copy(errorClass = JournalErrorClass.NETWORK)),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(conflictLocal.copy(conflictCopyRel = null)),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(conflictLocal.copy(conflictCopyRel = "docs/conflict.txt")),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(conflictLocal.copy(conflictStage = null)),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(inFlight.copy(conflictStage = JournalConflictStage.INTENT)),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(conflictDone.copy(conflictCopyOutcome = null)),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(
                conflictDone.copy(
                    conflictStage = JournalConflictStage.COPY_UPLOADED,
                ),
            ),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(
                conflictUploaded.copy(conflictCopyOutcome = null),
            ),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(done.copy(conflictStage = JournalConflictStage.INTENT)),
        )
        val deleteRemote = mkEntry(
            relativePath = "docs/delete.txt",
            action = JournalAction.DELETE_REMOTE,
            stage = JournalStage.VERIFIED_DONE,
        )
        assertTrue(TransferJournal.isValidEntry(deleteRemote))
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(
                deleteRemote.copy(outcome = mkOutcome()),
            ),
        )
        val expiry = mkEntry(
            relativePath = "docs/expire.txt",
            action = JournalAction.EXPIRY_DELETE,
            stage = JournalStage.VERIFIED_DONE,
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(expiry.copy(outcome = mkOutcome())),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(
                done.copy(outcome = mkOutcome(tombstone = true)),
            ),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(planned.copy(attemptCount = 1)),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(inFlight.copy(attemptCount = 0)),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(inFlight.copy(expiresAtEpochMs = now - 1)),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(inFlight.copy(firstAttemptAtEpochMs = now + 1)),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(inFlight.copy(entryKey = "c".repeat(64))),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(inFlight.copy(resumeKey = "not-hex")),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(inFlight.copy(sidecarPresent = true, resumeKey = null)),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(
                inFlight.copy(tempNameKind = JournalTempNameKind.STABLE, resumeKey = null),
            ),
        )
        // Valid download temp/sidecar refs.
        val download = mkEntry(
            relativePath = "docs/download.bin",
            action = JournalAction.DOWNLOAD,
            stage = JournalStage.LOCAL_BACKED_UP,
            resumeKey = "1".repeat(32),
            tempNameKind = JournalTempNameKind.STABLE,
            sidecarPresent = true,
            localHash = "2".repeat(64),
            spoolRef = "wds-upload-abc",
            backupRef = ".wds-trash-123",
            chunkRef = "chunk-ref-1",
        )
        assertTrue(TransferJournal.isValidEntry(download))
    }

    @Test
    fun stateReferentialAndDuplicateValidationIsStrict() {
        val run = mkRun()
        val otherRun = mkRun(runId = "run-2", ruleId = "rule-2")
        val entry = mkEntry(run = run)
        val state = mkState(listOf(run), listOf(entry))
        assertNull(TransferJournal.validateState(state))
        assertEquals(
            JournalCodecError.ORPHAN_ENTRY,
            TransferJournal.validateState(
                state.copy(entries = listOf(entry.copy(runId = "run-2"))),
            ),
        )
        assertEquals(
            JournalCodecError.ORPHAN_ENTRY,
            TransferJournal.validateState(state.copy(runs = emptyList())),
        )
        assertEquals(
            JournalCodecError.DUPLICATE_ENTRY,
            TransferJournal.validateState(state.copy(entries = listOf(entry, entry))),
        )
        assertEquals(
            JournalCodecError.DUPLICATE_RUN,
            TransferJournal.validateState(state.copy(runs = listOf(run, run.copy())).copy(entries = emptyList())),
        )
        assertEquals(
            JournalCodecError.INVALID_STATE,
            TransferJournal.validateState(
                mkState(
                    listOf(run),
                    listOf(entry.copy(profileId = "other-profile")),
                ),
            ),
        )
        val mismatchedRun = otherRun.copy(bindingHash = binding('c'))
        assertEquals(
            JournalCodecError.INVALID_STATE,
            TransferJournal.validateState(
                mkState(
                    listOf(mismatchedRun),
                    listOf(mkEntry(run = otherRun, relativePath = "x.txt")),
                ),
            ),
        )
        assertEquals(
            JournalCodecError.UNSUPPORTED_VERSION,
            TransferJournal.validateState(state.copy(schemaVersion = 2)),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateState(state.copy(configGeneration = -1)),
        )
    }

    // ---- TTL / pruning / eviction / queries --------------------------------

    @Test
    fun ttlPruningBoundariesAndRunLifecycleAreDeterministic() {
        val run = mkRun(
            status = JournalRunStatus.FINISHED,
            updatedAtEpochMs = 1_000L,
            lastHeartbeatEpochMs = 1_000L,
            startedAtEpochMs = 500L,
        )
        val entry = mkEntry(
            run = run,
            relativePath = "docs/expire.txt",
            action = JournalAction.UPLOAD,
            stage = JournalStage.VERIFIED_DONE,
            updatedAtEpochMs = 1_000L,
            expiresAtEpochMs = 2_000L,
            firstAttemptAtEpochMs = 1_000L,
        )
        val state = mkState(listOf(run), listOf(entry), updatedAtEpochMs = 2_000L)
        assertEquals(1, TransferJournal.prune(state, nowMs = 1_999L).entries.size)
        assertEquals(0, TransferJournal.prune(state, nowMs = 2_000L).entries.size)
        assertEquals(0, TransferJournal.prune(state, nowMs = Long.MAX_VALUE - 1).entries.size)
        // Clock rollback (now before updatedAt) does not extend/expire; count cap still applies.
        assertEquals(1, TransferJournal.prune(state, nowMs = 0L).entries.size)

        val activeRun = mkRun(status = JournalRunStatus.ACTIVE, updatedAtEpochMs = 1_000L)
        val activeState = mkState(listOf(activeRun), emptyList())
        val interrupted = TransferJournal.markInterruptedRuns(activeState, nowMs = 3_000L)
        assertEquals(JournalRunStatus.INTERRUPTED, interrupted.runs.single().status)
        assertEquals(3_000L, interrupted.runs.single().updatedAtEpochMs)
        assertEquals(interrupted, TransferJournal.markInterruptedRuns(interrupted, nowMs = 4_000L))
        val paused = mkRun(status = JournalRunStatus.PAUSED, updatedAtEpochMs = 1_000L)
        val finished = mkRun(status = JournalRunStatus.FINISHED, updatedAtEpochMs = 1_000L)
        assertEquals(
            listOf(JournalRunStatus.PAUSED, JournalRunStatus.FINISHED),
            TransferJournal.markInterruptedRuns(
                mkState(listOf(paused, finished), emptyList()),
                nowMs = 3_000L,
            ).runs.map { it.status },
        )

        val staleRun = mkRun(
            status = JournalRunStatus.ACTIVE,
            lastHeartbeatEpochMs = 1_000L,
            updatedAtEpochMs = 1_000L,
        )
        val staleState = mkState(listOf(staleRun), emptyList())
        assertTrue(TransferJournal.staleActiveRuns(staleState, nowMs = 1_099L, staleAfterMs = 100L).isEmpty())
        assertEquals(
            listOf(staleRun.runId),
            TransferJournal.staleActiveRuns(staleState, nowMs = 1_100L, staleAfterMs = 100L).map { it.runId },
        )
        assertTrue(
            "clock rollback must not look stale",
            TransferJournal.staleActiveRuns(staleState, nowMs = 500L, staleAfterMs = 100L).isEmpty(),
        )

        // Stale unreferenced runs pruned after TTL; referenced runs retained.
        val oldFinishedA = mkRun(
            runId = "run-a",
            ruleId = "rule-1",
            status = JournalRunStatus.FINISHED,
            updatedAtEpochMs = 100L,
            startedAtEpochMs = 100L,
            lastHeartbeatEpochMs = 100L,
        )
        val oldFinishedB = mkRun(
            runId = "run-b",
            ruleId = "rule-2",
            status = JournalRunStatus.FINISHED,
            updatedAtEpochMs = 100L,
            startedAtEpochMs = 100L,
            lastHeartbeatEpochMs = 100L,
        )
        val recentFinished = mkRun(
            runId = "run-c",
            ruleId = "rule-3",
            status = JournalRunStatus.FINISHED,
            updatedAtEpochMs = 1_000L,
            startedAtEpochMs = 1_000L,
            lastHeartbeatEpochMs = 1_000L,
        )
        val pruneState = mkState(
            listOf(oldFinishedA, oldFinishedB, recentFinished),
            listOf(
                mkEntry(
                    run = oldFinishedA,
                    relativePath = "x.txt",
                    stage = JournalStage.VERIFIED_DONE,
                    updatedAtEpochMs = 100L,
                    expiresAtEpochMs = 100L + TransferJournal.DEFAULT_ENTRY_TTL_MS,
                    firstAttemptAtEpochMs = 100L,
                ),
            ),
            updatedAtEpochMs = 1_000L,
        )
        // Entry remains (not expired); run-a stays referenced, run-b/recent
        // unreferenced finished runs are pruned.
        val pruned = TransferJournal.prune(pruneState, nowMs = 1_000L)
        assertEquals(listOf("run-a"), pruned.runs.map { it.runId })
        assertEquals(1, pruned.entries.size)
    }

    @Test
    fun capEvictionIsDeterministicProtectedNeverEvictedAndTenThousandEntriesStayBounded() {
        val run = mkRun()
        val older = mkEntry(
            run = run,
            relativePath = "f/1.txt",
            stage = JournalStage.PLANNED,
            updatedAtEpochMs = 100L,
        )
        val middle = mkEntry(
            run = run,
            relativePath = "f/2.txt",
            stage = JournalStage.FAILED,
            updatedAtEpochMs = 200L,
        )
        val newest = mkEntry(
            run = run,
            relativePath = "f/3.txt",
            stage = JournalStage.VERIFIED_DONE,
            updatedAtEpochMs = 300L,
        )
        val state = mkState(listOf(run), listOf(older, middle, newest))
        val pruned = TransferJournal.prune(
            state,
            nowMs = 0L,
            maxEntries = 1,
            maxEntriesPerRule = 1,
        )
        // Tier eviction drops PLANNED then FAILED before VERIFIED_DONE.
        assertEquals(listOf(newest.entryKey), pruned.entries.map { it.entryKey })

        val protectedRun = mkRun()
        val protectedEntries = (0 until 3).map { i ->
            mkEntry(
                run = protectedRun,
                relativePath = "p/$i.txt",
                stage = JournalStage.IN_FLIGHT,
                updatedAtEpochMs = 100L + i,
            )
        }
        val protectedPruned = TransferJournal.prune(
            mkState(listOf(protectedRun), protectedEntries),
            nowMs = 0L,
            maxEntries = 2,
            maxEntriesPerRule = 2,
        )
        assertEquals(3, protectedPruned.entries.size)
        assertTrue(protectedPruned.entries.all(TransferJournal::isProtectedFromEviction))
        val tooManyProtected = (0 until TransferJournal.MAX_ENTRIES + 1).map { i ->
            mkEntry(
                run = protectedRun,
                relativePath = "protect/$i.txt",
                stage = JournalStage.IN_FLIGHT,
            )
        }
        val overProtectedState = mkState(listOf(protectedRun), tooManyProtected)
        assertEquals(
            JournalCodecError.CAP_EXCEEDED,
            (TransferJournalCodec.encode(overProtectedState) as JournalEncodeResult.Invalid).reason,
        )

        // Deterministic newest-first eviction independent of input order.
        val many = (0 until 10).map { i ->
            mkEntry(
                run = mkRun(),
                relativePath = "m/$i.txt",
                stage = JournalStage.PLANNED,
                updatedAtEpochMs = 500L + i,
            )
        }
        val manyState = mkState(listOf(mkRun()), many)
        val first = TransferJournal.prune(manyState, nowMs = 0L, maxEntries = 4, maxEntriesPerRule = 4)
        val second = TransferJournal.prune(
            manyState.copy(entries = many.reversed()),
            nowMs = 0L,
            maxEntries = 4,
            maxEntriesPerRule = 4,
        )
        assertEquals(first, second)
        assertEquals(4, first.entries.size)
        assertEquals(
            setOf("m/9.txt", "m/8.txt", "m/7.txt", "m/6.txt"),
            first.entries.map { it.relativePath }.toSet(),
        )

        // 10k entries are bounded deterministically to per-rule/global/byte caps.
        val tenKRun = mkRun()
        val tenK = (0 until 10_000).map { i ->
            JournalEntry(
                entryKey = TransferJournal.entryKeyFor(
                    tenKRun.ruleId,
                    "bulk/$i.txt",
                    JournalAction.UPLOAD,
                ),
                runId = tenKRun.runId,
                ruleId = tenKRun.ruleId,
                profileId = tenKRun.profileId,
                bindingHash = tenKRun.bindingHash,
                relativePath = "bulk/$i.txt",
                action = JournalAction.UPLOAD,
                stage = JournalStage.PLANNED,
                attemptCount = 0,
                firstAttemptAtEpochMs = 0L,
                updatedAtEpochMs = 1_000L + i,
                expiresAtEpochMs = TransferJournal.expiresAt(1_000L + i),
            )
        }
        val tenKState = JournalState(
            configGeneration = 2L,
            updatedAtEpochMs = 20_000L,
            entries = tenK,
            runs = listOf(tenKRun),
        )
        val bounded = TransferJournal.prune(tenKState, nowMs = 1_000L)
        assertEquals(TransferJournal.MAX_ENTRIES_PER_RULE, bounded.entries.size)
        assertTrue(bounded.entries.size <= TransferJournal.MAX_ENTRIES)
        assertTrue(
            "entries must stay canonically sorted",
            bounded.entries.zipWithNext().all { it.first.entryKey <= it.second.entryKey },
        )
        assertTrue(
            "newest entries must be retained deterministically",
            bounded.entries.minOf { it.updatedAtEpochMs } >=
                1_000L + (10_000 - TransferJournal.MAX_ENTRIES_PER_RULE),
        )
        assertNull(TransferJournal.validateState(bounded))
        val boundedJson = encodeOrFail(bounded)
        assertTrue(boundedJson.toByteArray(StandardCharsets.UTF_8).size <= TransferJournal.MAX_SERIALIZED_BYTES)
        assertEquals(bounded, TransferJournal.prune(tenKState.copy(entries = tenK.reversed()), nowMs = 1_000L))
        assertEquals("prune must be idempotent", bounded, TransferJournal.prune(bounded, nowMs = 1_000L))
    }

    @Test
    fun pureStateHelpersGroupingGenerationAndRecoveryQueries() {
        val run = mkRun(pendingCleanup = true)
        val entries = listOf(
            mkEntry(run = run, relativePath = "a-planned.txt", stage = JournalStage.PLANNED),
            mkEntry(run = run, relativePath = "b-inflight.txt", stage = JournalStage.IN_FLIGHT),
            mkEntry(run = run, relativePath = "c-trash-intent.txt", stage = JournalStage.REMOTE_TRASH_INTENT),
            mkEntry(run = run, relativePath = "d-trashed.txt", stage = JournalStage.REMOTE_TRASHED),
            mkEntry(run = run, relativePath = "e-backed.txt", stage = JournalStage.LOCAL_BACKED_UP),
            mkEntry(run = run, relativePath = "f-promoted.txt", stage = JournalStage.PROMOTED),
            mkEntry(run = run, relativePath = "g-done.txt", stage = JournalStage.VERIFIED_DONE),
            mkEntry(run = run, relativePath = "h-marker.txt", stage = JournalStage.INTEGRITY_MARKER),
            mkEntry(run = run, relativePath = "i-ambiguous.txt", stage = JournalStage.AMBIGUOUS),
            mkEntry(run = run, relativePath = "j-failed.txt", stage = JournalStage.FAILED),
            mkEntry(run = run, relativePath = "k-attention.txt", stage = JournalStage.NEEDS_ATTENTION),
        )
        val state = mkState(listOf(run), entries, configGeneration = 9L)
        assertNull(TransferJournal.validateState(state))
        assertEquals(5, TransferJournal.entriesInFlight(state).size)
        assertEquals(2, TransferJournal.entriesAwaitingMerge(state).size)
        assertEquals(8, TransferJournal.entriesNeedingReconciliation(state).size)
        assertEquals(1, TransferJournal.entriesAmbiguous(state).size)
        assertEquals(1, TransferJournal.entriesFailed(state).size)
        assertEquals(3, TransferJournal.entriesNeedingAttention(state).size)
        assertEquals(listOf("c-trash-intent.txt"), TransferJournal.entriesWithTrashIntent(state).map { it.relativePath })
        assertEquals(11, TransferJournal.entriesForRule(state, "rule-1").size)
        assertEquals(1, TransferJournal.runsForRule(state, "rule-1").size)
        assertEquals(listOf(run.runId), TransferJournal.runsWithPendingCleanup(state).map { it.runId })
        assertEquals(listOf(run.runId), TransferJournal.activeRuns(state).map { it.runId })
        assertTrue(TransferJournal.terminalRuns(state).isEmpty())
        assertEquals(mapOf("rule-1" to 11), TransferJournal.entriesGroupedByRule(state).mapValues { it.value.size })
        assertTrue(TransferJournal.orphanEntries(state).isEmpty())
        assertTrue(TransferJournal.orphanRuns(state).isEmpty())

        val byPath = TransferJournal.findEntry(state, "rule-1", "g-done.txt", JournalAction.UPLOAD)
        assertTrue(byPath != null)
        assertEquals(byPath!!.entryKey, TransferJournal.findEntry(state, byPath.entryKey)!!.entryKey)
        assertNull(TransferJournal.findEntry(state, "rule-1", "missing.txt", JournalAction.UPLOAD))

        val inserted = TransferJournal.upsertEntry(mkState(emptyList(), emptyList()), entries.first())
        // Entry references a missing run: upsert validates the entry only.
        assertEquals(1, inserted.entries.size)
        val withRun = TransferJournal.addOrReplaceRun(inserted, run)
        assertEquals(run.runId, withRun.runs.single().runId)
        assertEquals(1, TransferJournal.upsertEntry(withRun, entries.first()).entries.size)
        val replaced = TransferJournal.upsertEntry(withRun, entries.first().copy(updatedAtEpochMs = now + 5))
        assertEquals(1, replaced.entries.size)
        assertEquals(now + 5, replaced.entries.single().updatedAtEpochMs)
        // Invalid entries are ignored fail-closed.
        assertEquals(withRun.entries, TransferJournal.upsertEntry(withRun, entries.first().copy(remoteEtag = "https://x")).entries)
        assertEquals(0, TransferJournal.removeEntries(withRun, setOf(entries.first().entryKey)).entries.size)
        assertEquals(0, TransferJournal.removeRule(state, "rule-1").entries.size)
        assertEquals(0, TransferJournal.removeRule(state, "rule-1").runs.size)
        assertEquals(state, TransferJournal.removeRule(state, " "))

        val orphanEntryState = mkState(emptyList(), listOf(entries.first()))
        assertEquals(1, TransferJournal.orphanEntries(orphanEntryState).size)
        val orphanRunState = mkState(listOf(run), emptyList())
        assertEquals(listOf(run.runId), TransferJournal.orphanRuns(orphanRunState).map { it.runId })

        val mismatched = TransferJournal.reconcileConfigGeneration(state, expectedGeneration = 10L)
        assertEquals(10L, mismatched.configGeneration)
        assertTrue(mismatched.entries.isEmpty())
        assertTrue(mismatched.runs.isEmpty())
        assertEquals(state, TransferJournal.reconcileConfigGeneration(state, expectedGeneration = 9L))

        for (stage in JournalStage.values()) {
            assertTrue(
                "stage partition ${stage.name}",
                TransferJournal.isTerminalStage(stage) xor TransferJournal.isActiveStage(stage),
            )
        }
        assertTrue(TransferJournal.isTerminalRun(mkRun(status = JournalRunStatus.FINISHED)))
        assertTrue(TransferJournal.isActiveRun(mkRun(status = JournalRunStatus.PAUSED)))
        assertFalse(TransferJournal.isEvictable(mkEntry(stage = JournalStage.IN_FLIGHT)))
        assertTrue(TransferJournal.isEvictable(mkEntry(stage = JournalStage.FAILED)))
        assertTrue(TransferJournal.isLowerHex(TransferJournal.domainHashHex("test-domain", "a", "b"), 64))
    }

    // ---- consolidated review regressions -----------------------------------

    @Test
    fun protectedStagesSurviveTtlWhileEvictableEntriesExpireAndZeroExpiryIsKept() {
        val run = mkRun(status = JournalRunStatus.ACTIVE, updatedAtEpochMs = now)
        val protectedStages = listOf(
            JournalStage.IN_FLIGHT,
            JournalStage.REMOTE_TRASH_INTENT,
            JournalStage.REMOTE_TRASHED,
            JournalStage.LOCAL_BACKED_UP,
            JournalStage.PROMOTED,
            JournalStage.INTEGRITY_MARKER,
            JournalStage.AMBIGUOUS,
            JournalStage.NEEDS_ATTENTION,
        )
        val protectedEntries = protectedStages.map { stage ->
            mkEntry(
                run = run,
                relativePath = "protected/${stage.name}.txt",
                action = JournalAction.UPLOAD,
                stage = stage,
                updatedAtEpochMs = 1_000L,
                expiresAtEpochMs = 2_000L,
                firstAttemptAtEpochMs = 1_000L,
            )
        }
        val expiredEvictable = listOf(
            JournalStage.PLANNED,
            JournalStage.FAILED,
            JournalStage.VERIFIED_DONE,
        ).map { stage ->
            mkEntry(
                run = run,
                relativePath = "expired/${stage.name}.txt",
                action = JournalAction.UPLOAD,
                stage = stage,
                updatedAtEpochMs = 1_000L,
                expiresAtEpochMs = 2_000L,
                firstAttemptAtEpochMs = if (stage == JournalStage.PLANNED) 0L else 1_000L,
            )
        }
        val unexpiredEvictable = mkEntry(
            run = run,
            relativePath = "kept/planned.txt",
            action = JournalAction.UPLOAD,
            stage = JournalStage.PLANNED,
            updatedAtEpochMs = 1_000L,
            expiresAtEpochMs = 3_000L,
            firstAttemptAtEpochMs = 0L,
        )
        val state = mkState(
            listOf(run),
            protectedEntries + expiredEvictable + unexpiredEvictable,
        )
        assertNull(TransferJournal.validateState(state))
        val pruned = TransferJournal.prune(state, nowMs = 2_000L)
        assertNull(TransferJournal.validateState(pruned))
        val keptPaths = pruned.entries.map { it.relativePath }.toSet()
        for (stage in protectedStages) {
            assertTrue(
                "protected stage $stage must survive TTL expiry",
                "protected/${stage.name}.txt" in keptPaths,
            )
        }
        assertEquals(
            (protectedStages.map { "protected/${it.name}.txt" } + "kept/planned.txt").toSet(),
            keptPaths,
        )

        // The model default expiresAt=0 is invalid, but prune must never drop a
        // retained entry just because now=0 (clock-rollback/default trap).
        val zeroExpiryEntry = mkEntry(
            run = run,
            relativePath = "zero-expiry.txt",
            action = JournalAction.UPLOAD,
            stage = JournalStage.PLANNED,
            updatedAtEpochMs = 0L,
            expiresAtEpochMs = 0L,
            firstAttemptAtEpochMs = 0L,
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(zeroExpiryEntry),
        )
        val zeroPruned = TransferJournal.prune(
            mkState(listOf(run), listOf(zeroExpiryEntry)),
            nowMs = 0L,
        )
        assertEquals(listOf("zero-expiry.txt"), zeroPruned.entries.map { it.relativePath })
        assertEquals(
            "clock rollback to now=0 must not expire valid entries",
            state.entries.size,
            TransferJournal.prune(state.copy(updatedAtEpochMs = 1_000L), nowMs = 0L).entries.size,
        )
    }

    @Test
    fun runRetentionDropsUnreferencedFinishedImmediatelyAndInterruptedOnlyAfterTtl() {
        val ttl = TransferJournal.DEFAULT_RUN_TTL_MS
        val nowMs = 10_000_000_000L
        fun runAt(
            runId: String,
            ruleId: String,
            status: JournalRunStatus,
            updatedAt: Long,
        ) = mkRun(
            runId = runId,
            ruleId = ruleId,
            status = status,
            startedAtEpochMs = updatedAt,
            updatedAtEpochMs = updatedAt,
            lastHeartbeatEpochMs = updatedAt,
        )
        val oldAt = nowMs - ttl - 1L
        val recentAt = nowMs - 100L
        val state = mkState(
            listOf(
                runAt("finished-old", "rule-1", JournalRunStatus.FINISHED, oldAt),
                runAt("finished-recent", "rule-2", JournalRunStatus.FINISHED, recentAt),
                runAt("interrupted-old", "rule-3", JournalRunStatus.INTERRUPTED, oldAt),
                runAt("interrupted-recent", "rule-4", JournalRunStatus.INTERRUPTED, recentAt),
                runAt("active-old", "rule-5", JournalRunStatus.ACTIVE, oldAt),
                runAt("paused-old", "rule-6", JournalRunStatus.PAUSED, oldAt),
            ),
            emptyList(),
            updatedAtEpochMs = nowMs,
        )
        val pruned = TransferJournal.prune(state, nowMs = nowMs, maxRuns = 8)
        assertEquals(
            setOf("interrupted-recent", "active-old", "paused-old"),
            pruned.runs.map { it.runId }.toSet(),
        )
    }

    @Test
    fun privacyStructuralValidationAllowsLegitimateNamesEtagsAndRejectsRealProhibitedContent() {
        val legitimateNames = listOf(
            "docs/Basic English.pdf",
            "password:notes.txt",
            "secret=Q4.txt",
            "docs/data-notes.txt",
            "docs/notes:2026.txt",
            "a:notes.txt",
            "docs/primary:notes.txt",
            "docs/storage/primary:notes.txt",
        )
        for (name in legitimateNames) {
            assertFalse("legitimate name rejected: $name", TransferJournal.containsProhibitedContent(name))
            assertTrue("legitimate relative path invalid: $name", TransferJournal.isValidRelativePath(name))
            assertTrue(TransferJournal.isValidEntry(mkEntry(relativePath = name)))
        }
        val legitimateEtags = listOf(
            "\"etag-basic\"",
            "\"etag-password:notes.txt\"",
            "\"etag-secret=Q4.txt\"",
            "\"etag basic password:notes.txt secret=Q4.txt\"",
            "\"etag-notes:2026\"",
            "\"Basic password\"",
            "\"etag-primary:notes\"",
            "\"docs/primary:notes.txt\"",
        )
        for (etag in legitimateEtags) {
            assertFalse("legitimate etag rejected: $etag", TransferJournal.containsProhibitedContent(etag))
            assertTrue(TransferJournal.isValidEntry(mkEntry().copy(remoteEtag = etag)))
            assertTrue(TransferJournal.isValidOutcome(mkOutcome(remoteEtag = etag)))
        }

        val prohibitedValues = listOf(
            "https://dav.example.com/secret",
            "content://tree/primary%3ASecret",
            "file:/tmp/private.txt",
            "content:/tree/primary%3ASecret",
            "data:text/plain;base64,U2VjcmV0",
            "http:/dav.example.com",
            "https:/dav.example.com",
            "Authorization: Bearer sk-secret-token",
            "Basic dXNlcjpwYXNz",
            "Basic dXNlcjpwYXNzMQ",
            "Basic dXNlcjpwYXNzMQ==",
            "Basic YTpi",
            "\"Basic dXNlcjpwYXNzMQ\"",
            "x=Basic dXNlcjpwYXNzMQ",
            "(Basic dXNlcjpwYXNzMQ)",
            ";Basic dXNlcjpwYXNzMQ",
            "[Basic dXNlcjpwYXNzMQ]",
            "password=hunter2",
            "token=abc123",
            "cookie: session=abc123",
            "approval=abc123",
            "nonce=abc123",
            "-----BEGIN PRIVATE KEY-----",
            "<d:error xmlns:d=\"DAV:\">secret</d:error>",
            "<?xml version=\"1.0\"?>",
            "http/1.1 401 Unauthorized",
        )
        val entry = mkEntry()
        for (value in prohibitedValues) {
            assertTrue("prohibited content accepted: $value", TransferJournal.containsProhibitedContent(value))
            assertEquals(
                JournalCodecError.PROHIBITED_CONTENT,
                TransferJournal.validateEntry(entry.copy(relativePath = value)),
            )
            assertEquals(
                JournalCodecError.PROHIBITED_CONTENT,
                TransferJournal.validateEntry(entry.copy(ruleId = value)),
            )
            assertEquals(
                JournalCodecError.PROHIBITED_CONTENT,
                TransferJournal.validateEntry(entry.copy(remoteEtag = value)),
            )
            assertEquals(
                JournalCodecError.PROHIBITED_CONTENT,
                TransferJournal.validateEntry(entry.copy(backupRef = value)),
            )
            assertEquals(
                JournalCodecError.PROHIBITED_CONTENT,
                TransferJournal.validateOutcome(mkOutcome(remoteEtag = value)),
            )
        }

        // Field-specific allowlists reject absolute/SAF forms in non-path fields.
        assertEquals(
            JournalCodecError.PROHIBITED_CONTENT,
            TransferJournal.validateEntry(entry.copy(remoteEtag = "/data/user/0/secret")),
        )
        assertEquals(
            JournalCodecError.PROHIBITED_CONTENT,
            TransferJournal.validateEntry(entry.copy(remoteEtag = "storage/primary:secret")),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(entry.copy(ruleId = "bad id")),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(entry.copy(spoolRef = "not/a/segment")),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(mkEntry(relativePath = "/absolute.txt")),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(mkEntry(relativePath = "../escape.txt")),
        )

        // Absolute/SAF/Windows-like forms are rejected across all field kinds,
        // while legitimate colon-containing names/ETags remain allowed.
        val safAndAbsoluteValues = listOf(
            "data/user/0/com.example/files/secret",
            "C:\\Users\\secret.txt",
            "C:/Users/secret.txt",
            "primary:secret",
            "storage/primary:secret",
        )
        for (value in safAndAbsoluteValues) {
            val pathResult = TransferJournal.validateEntry(
                mkEntry(relativePath = value),
            )
            assertEquals(
                "path rejection for $value",
                if (value.contains('\\')) JournalCodecError.INVALID_FIELD else JournalCodecError.PROHIBITED_CONTENT,
                pathResult,
            )
            assertEquals(
                "backupRef rejection for $value",
                if (value.contains('\\')) JournalCodecError.INVALID_FIELD else JournalCodecError.PROHIBITED_CONTENT,
                TransferJournal.validateEntry(entry.copy(backupRef = value)),
            )
            assertEquals(
                JournalCodecError.PROHIBITED_CONTENT,
                TransferJournal.validateEntry(entry.copy(ruleId = value)),
            )
            assertEquals(
                JournalCodecError.PROHIBITED_CONTENT,
                TransferJournal.validateEntry(entry.copy(remoteEtag = value)),
            )
            assertEquals(
                JournalCodecError.PROHIBITED_CONTENT,
                TransferJournal.validateEntry(entry.copy(spoolRef = value)),
            )
            assertEquals(
                "outcome path rejection for $value",
                if (value.contains('\\')) JournalCodecError.INVALID_FIELD else JournalCodecError.PROHIBITED_CONTENT,
                TransferJournal.validateOutcome(mkOutcome(removedRelativePath = value)),
            )
            assertFalse(TransferJournal.isValidRelativePath(value))
        }
        for (quoted in listOf(
            "\"data/user/0/secret\"",
            "\"C:/Users/secret\"",
            "\"C:\\Users\\secret\"",
            "\"primary:secret\"",
            "\"storage/primary:secret\"",
        )) {
            assertEquals(
                "ETag rejection for $quoted",
                JournalCodecError.PROHIBITED_CONTENT,
                TransferJournal.validateEntry(entry.copy(remoteEtag = quoted)),
            )
        }
        for (legitColon in listOf(
            "docs/notes:2026.txt",
            "a:notes.txt",
            "docs/password:notes.txt",
        )) {
            assertTrue(TransferJournal.isValidRelativePath(legitColon))
            val legitEntry = mkEntry(relativePath = legitColon)
            assertTrue("legitimate colon path rejected: $legitColon", TransferJournal.isValidEntry(legitEntry))
            assertTrue(
                TransferJournal.isValidEntry(entry.copy(backupRef = legitColon)),
            )
        }
        for (legitEtag in listOf(
            "\"etag-notes:2026\"",
            "\"etag-a:notes\"",
            "\"Basic notes.pdf\"",
            "\"Basic password\"",
        )) {
            assertTrue(
                "legitimate ETag rejected: $legitEtag",
                TransferJournal.isValidEntry(entry.copy(remoteEtag = legitEtag)),
            )
        }
        assertFalse(TransferJournal.containsProhibitedContent("Basic password"))
        assertFalse(TransferJournal.containsProhibitedContent("Basic English.pdf"))
        val hugeBasic = "Basic " + "dXNlcjpwYXNzMQ".repeat(10_000)
        assertFalse(
            "oversized Basic token must be bounded before decode",
            TransferJournal.containsProhibitedContent(hugeBasic),
        )

        for (safRoot in listOf(
            "primary:secret",
            "/primary:secret",
            "storage/primary:secret",
            "\"/primary:secret\"",
            "\"storage/primary:secret\"",
        )) {
            assertEquals(
                "SAF root rejection for $safRoot",
                JournalCodecError.PROHIBITED_CONTENT,
                TransferJournal.validateEntry(entry.copy(remoteEtag = safRoot)),
            )
        }
        val primaryRelative = mkEntry(relativePath = "docs/primary:notes.txt")
        assertTrue("relative primary: filename must remain allowed", TransferJournal.isValidEntry(primaryRelative))
        assertTrue(
            TransferJournal.isValidEntry(entry.copy(backupRef = "docs/primary:notes.txt")),
        )
        assertTrue(
            TransferJournal.isValidEntry(entry.copy(remoteEtag = "\"docs/primary:notes.txt\"")),
        )
    }

    @Test
    fun validationRejectsMismatchedDirectionsAndInconsistentErrorConflictHeartbeatFields() {
        val downloadDone = mkEntry(
            relativePath = "docs/download.bin",
            action = JournalAction.DOWNLOAD,
            stage = JournalStage.VERIFIED_DONE,
        )
        assertTrue(TransferJournal.isValidEntry(downloadDone))
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(
                downloadDone.copy(outcome = downloadDone.outcome!!.copy(direction = JournalOutcomeDirection.UPLOAD)),
            ),
        )
        val uploadDone = mkEntry(
            relativePath = "docs/upload.txt",
            action = JournalAction.UPLOAD,
            stage = JournalStage.VERIFIED_DONE,
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(
                uploadDone.copy(outcome = uploadDone.outcome!!.copy(direction = JournalOutcomeDirection.DOWNLOAD)),
            ),
        )
        val restoreDone = mkEntry(
            relativePath = "docs/conflict.txt",
            action = JournalAction.CONFLICT_RESTORE,
            stage = JournalStage.VERIFIED_DONE,
            conflictCopyRel = "docs/conflict.copy.txt",
            conflictStage = JournalConflictStage.DONE,
        )
        assertTrue(TransferJournal.isValidEntry(restoreDone))
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(
                restoreDone.copy(outcome = restoreDone.outcome!!.copy(direction = JournalOutcomeDirection.UPLOAD)),
            ),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(
                restoreDone.copy(
                    conflictCopyOutcome = restoreDone.conflictCopyOutcome!!.copy(
                        direction = JournalOutcomeDirection.DOWNLOAD,
                    ),
                ),
            ),
        )

        val planned = mkEntry(stage = JournalStage.PLANNED)
        assertTrue(TransferJournal.isValidEntry(planned))
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(planned.copy(errorClass = JournalErrorClass.NETWORK)),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(planned.copy(firstAttemptAtEpochMs = now)),
        )
        val inFlight = mkEntry(stage = JournalStage.IN_FLIGHT)
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(inFlight.copy(errorClass = JournalErrorClass.NETWORK)),
        )
        val ambiguous = mkEntry(stage = JournalStage.AMBIGUOUS)
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(ambiguous.copy(errorClass = JournalErrorClass.NETWORK)),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(
                inFlight.copy(expiresAtEpochMs = 0L),
            ),
        )

        val plannedConflict = mkEntry(
            relativePath = "docs/conflict.txt",
            action = JournalAction.CONFLICT_COPY,
            stage = JournalStage.PLANNED,
        )
        assertTrue(TransferJournal.isValidEntry(plannedConflict))
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(
                plannedConflict.copy(conflictStage = JournalConflictStage.COPY_LOCAL),
            ),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(
                plannedConflict.copy(
                    conflictStage = JournalConflictStage.COPY_UPLOADED,
                    conflictCopyOutcome = mkOutcome(direction = JournalOutcomeDirection.UPLOAD),
                ),
            ),
        )

        val conflictUploaded = mkEntry(
            relativePath = "docs/conflict.txt",
            action = JournalAction.CONFLICT_COPY,
            stage = JournalStage.IN_FLIGHT,
            conflictCopyRel = "docs/conflict.copy.txt",
            conflictStage = JournalConflictStage.COPY_UPLOADED,
            conflictCopyOutcome = mkOutcome(direction = JournalOutcomeDirection.UPLOAD),
        )
        assertTrue(TransferJournal.isValidEntry(conflictUploaded))
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(
                conflictUploaded.copy(
                    conflictCopyOutcome = conflictUploaded.conflictCopyOutcome!!.copy(tombstone = true),
                ),
            ),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(
                conflictUploaded.copy(
                    conflictCopyOutcome = conflictUploaded.conflictCopyOutcome!!.copy(
                        removedRelativePath = "docs/conflict.copy.txt",
                    ),
                ),
            ),
        )
        val conflictRestoreDone = mkEntry(
            relativePath = "docs/conflict.txt",
            action = JournalAction.CONFLICT_RESTORE,
            stage = JournalStage.VERIFIED_DONE,
            conflictCopyRel = "docs/conflict.copy.txt",
            conflictStage = JournalConflictStage.DONE,
        )
        assertTrue(TransferJournal.isValidEntry(conflictRestoreDone))
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(
                conflictRestoreDone.copy(
                    conflictCopyOutcome = conflictRestoreDone.conflictCopyOutcome!!.copy(tombstone = true),
                ),
            ),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateEntry(
                conflictRestoreDone.copy(
                    conflictCopyOutcome = conflictRestoreDone.conflictCopyOutcome!!.copy(
                        removedRelativePath = "docs/conflict.txt",
                    ),
                ),
            ),
        )

        val validRun = mkRun(
            startedAtEpochMs = 900_000L,
            updatedAtEpochMs = 950_000L,
            lastHeartbeatEpochMs = 925_000L,
        )
        assertTrue(TransferJournal.isValidRun(validRun))
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateRun(validRun.copy(lastHeartbeatEpochMs = 950_001L)),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateRun(validRun.copy(lastHeartbeatEpochMs = 899_999L)),
        )
        assertEquals(
            JournalCodecError.INVALID_FIELD,
            TransferJournal.validateRun(validRun.copy(completedCount = -1)),
        )
    }

    @Test
    fun customCapCodecBoundsAndExactCapAcceptanceBoundaries() {
        val longPath = "a".repeat(508) + ".txt"
        assertEquals(TransferJournal.MAX_RELATIVE_PATH_CHARS, longPath.length)
        val pathEntry = mkEntry(relativePath = longPath)
        assertTrue(TransferJournal.isValidEntry(pathEntry))
        assertEquals(
            JournalCodecError.CAP_EXCEEDED,
            TransferJournal.validateEntry(pathEntry.copy(relativePath = longPath + "x")),
        )

        val maxRuleId = "r".repeat(TransferJournal.MAX_ID_CHARS)
        val maxRuleRun = mkRun(ruleId = maxRuleId)
        val maxRuleEntry = mkEntry(run = maxRuleRun, relativePath = "docs/a.txt")
        assertTrue(TransferJournal.isValidState(mkState(listOf(maxRuleRun), listOf(maxRuleEntry))))
        val tooLongRuleEntry = mkEntry(
            run = maxRuleRun.copy(ruleId = maxRuleId + "x"),
            relativePath = "docs/a.txt",
        )
        assertEquals(
            JournalCodecError.CAP_EXCEEDED,
            TransferJournal.validateEntry(tooLongRuleEntry),
        )

        val maxEtag = "e".repeat(TransferJournal.MAX_ETAG_CHARS)
        val base = mkEntry()
        assertTrue(TransferJournal.isValidEntry(base.copy(remoteEtag = maxEtag)))
        assertEquals(
            JournalCodecError.CAP_EXCEEDED,
            TransferJournal.validateEntry(base.copy(remoteEtag = maxEtag + "x")),
        )
        val maxRef = "s".repeat(TransferJournal.MAX_REF_CHARS)
        assertTrue(TransferJournal.isValidEntry(base.copy(spoolRef = maxRef)))
        assertEquals(
            JournalCodecError.CAP_EXCEEDED,
            TransferJournal.validateEntry(base.copy(spoolRef = maxRef + "x")),
        )

        // Exact entry/run caps are accepted; over-cap states are rejected.
        val runA = mkRun(runId = "run-a", ruleId = "rule-a")
        val runB = mkRun(runId = "run-b", ruleId = "rule-b")
        val exactEntries = runA.let { ruleA ->
            (0 until TransferJournal.MAX_ENTRIES_PER_RULE).map { i ->
                mkEntry(
                    run = ruleA,
                    relativePath = "a/$i.txt",
                    stage = JournalStage.PLANNED,
                    updatedAtEpochMs = 1_000L + i,
                    expiresAtEpochMs = TransferJournal.expiresAt(1_000L + i),
                    firstAttemptAtEpochMs = 0L,
                )
            }
        } + runB.let { ruleB ->
            (0 until TransferJournal.MAX_ENTRIES_PER_RULE).map { i ->
                mkEntry(
                    run = ruleB,
                    relativePath = "b/$i.txt",
                    stage = JournalStage.PLANNED,
                    updatedAtEpochMs = 1_000L + i,
                    expiresAtEpochMs = TransferJournal.expiresAt(1_000L + i),
                    firstAttemptAtEpochMs = 0L,
                )
            }
        }
        assertEquals(TransferJournal.MAX_ENTRIES, exactEntries.size)
        val exactState = mkState(listOf(runA, runB), exactEntries)
        assertNull(TransferJournal.validateState(exactState))
        val exactResult = TransferJournalCodec.encode(exactState)
        assertTrue("exact global entry cap must encode, got $exactResult", exactResult is JournalEncodeResult.Valid)
        val overState = exactState.copy(
            entries = exactEntries + mkEntry(
                run = runB,
                relativePath = "b/over.txt",
                stage = JournalStage.PLANNED,
                updatedAtEpochMs = 1_000L,
                expiresAtEpochMs = TransferJournal.expiresAt(1_000L),
                firstAttemptAtEpochMs = 0L,
            ),
        )
        assertEquals(
            JournalCodecError.CAP_EXCEEDED,
            (TransferJournalCodec.encode(overState) as JournalEncodeResult.Invalid).reason,
        )
        val eightRuns = (0 until TransferJournal.MAX_RUNS).map { i ->
            mkRun(runId = "run-$i", ruleId = "rule-$i")
        }
        assertTrue(
            TransferJournalCodec.encode(mkState(eightRuns, emptyList())) is JournalEncodeResult.Valid,
        )
        assertEquals(
            JournalCodecError.CAP_EXCEEDED,
            (TransferJournalCodec.encode(
                mkState(eightRuns + mkRun(runId = "run-extra", ruleId = "rule-extra"), emptyList()),
            ) as JournalEncodeResult.Invalid).reason,
        )

        // Exact byte boundary with parameterized caps.
        val smallState = mkState(listOf(mkRun()), listOf(base))
        val smallJson = encodeOrFail(smallState)
        val exactBytes = smallJson.toByteArray(StandardCharsets.UTF_8).size
        assertTrue(TransferJournalCodec.encode(smallState, maxBytes = exactBytes) is JournalEncodeResult.Valid)
        assertEquals(
            JournalCodecError.OVERSIZED,
            (TransferJournalCodec.encode(smallState, maxBytes = exactBytes - 1) as JournalEncodeResult.Invalid).reason,
        )

        // Protected over-cap states from prune are rejected by codec when the
        // same custom caps are supplied (global defaults still accept).
        val protectedRun = mkRun()
        val protectedEntries = (0 until 3).map { i ->
            mkEntry(
                run = protectedRun,
                relativePath = "protect/$i.txt",
                stage = JournalStage.IN_FLIGHT,
                updatedAtEpochMs = 1_000L + i,
                expiresAtEpochMs = TransferJournal.expiresAt(1_000L + i),
            )
        }
        val protectedState = mkState(listOf(protectedRun), protectedEntries)
        val prunedProtected = TransferJournal.prune(
            protectedState,
            nowMs = 0L,
            maxEntries = 2,
            maxEntriesPerRule = 2,
        )
        assertEquals(3, prunedProtected.entries.size)
        assertTrue(TransferJournalCodec.encode(prunedProtected) is JournalEncodeResult.Valid)
        assertEquals(
            JournalCodecError.CAP_EXCEEDED,
            (TransferJournalCodec.encode(
                prunedProtected,
                maxEntries = 2,
                maxEntriesPerRule = 2,
            ) as JournalEncodeResult.Invalid).reason,
        )
        assertEquals(
            JournalCodecError.CAP_EXCEEDED,
            (TransferJournalCodec.encode(
                prunedProtected,
                maxEntries = 8,
                maxEntriesPerRule = 2,
            ) as JournalEncodeResult.Invalid).reason,
        )
        assertEquals(
            JournalCodecError.CAP_EXCEEDED,
            (TransferJournalCodec.encode(
                prunedProtected,
                maxEntries = 8,
                maxEntriesPerRule = 8,
                maxRuns = 0,
            ) as JournalEncodeResult.Invalid).reason,
        )
        assertEquals(
            JournalCodecError.OVERSIZED,
            (TransferJournalCodec.encode(
                prunedProtected,
                maxEntries = 8,
                maxEntriesPerRule = 8,
                maxRuns = 8,
                maxBytes = 16,
            ) as JournalEncodeResult.Invalid).reason,
        )
    }

    private fun <T> permutations(values: List<T>): List<List<T>> {
        if (values.size <= 1) return listOf(values)
        val result = ArrayList<List<T>>()
        for (i in values.indices) {
            val rest = values.toMutableList().also { it.removeAt(i) }
            for (tail in permutations(rest)) {
                result.add(listOf(values[i]) + tail)
            }
        }
        return result
    }

    @Test
    fun duplicateTieBreakingIsDeterministicIndependentOfInputOrder() {
        val run = mkRun()
        val entryKey = TransferJournal.entryKeyFor(run.ruleId, "dup.txt", JournalAction.UPLOAD)
        val planned = mkEntry(
            run = run,
            relativePath = "dup.txt",
            stage = JournalStage.PLANNED,
            updatedAtEpochMs = now,
        )
        val failed = planned.copy(
            stage = JournalStage.FAILED,
            attemptCount = 1,
            firstAttemptAtEpochMs = now,
            errorClass = JournalErrorClass.NETWORK,
            remoteEtag = "\"failed-etag\"",
        )
        val inFlight = planned.copy(
            stage = JournalStage.IN_FLIGHT,
            attemptCount = 2,
            firstAttemptAtEpochMs = now,
            localSize = 99L,
            remoteEtag = "\"inflight-etag\"",
            spoolRef = "spool-ref",
        )
        assertEquals(entryKey, failed.entryKey)
        assertEquals(entryKey, inFlight.entryKey)
        val entryDups = listOf(planned, failed, inFlight)
        var expected: JournalState? = null
        for (perm in permutations(entryDups)) {
            val pruned = TransferJournal.prune(
                mkState(listOf(run), perm),
                nowMs = now,
                maxEntries = 8,
                maxEntriesPerRule = 8,
            )
            assertEquals(1, pruned.entries.size)
            assertEquals(JournalStage.IN_FLIGHT, pruned.entries.single().stage)
            assertTrue(TransferJournal.isProtectedFromEviction(pruned.entries.single()))
            if (expected == null) expected = pruned else assertEquals(expected, pruned)
        }

        val plannedNewer = planned.copy(
            updatedAtEpochMs = now + 10L,
            expiresAtEpochMs = TransferJournal.expiresAt(now + 10L),
        )
        for (pair in listOf(listOf(inFlight, plannedNewer), listOf(plannedNewer, inFlight))) {
            val protectedWins = TransferJournal.prune(
                mkState(listOf(run), pair),
                nowMs = now,
                maxEntries = 8,
                maxEntriesPerRule = 8,
            )
            assertEquals(1, protectedWins.entries.size)
            assertEquals(JournalStage.IN_FLIGHT, protectedWins.entries.single().stage)
        }

        // Same stage/key: full outcome/fields tie-break (smallest localSize wins).
        val doneBase = mkEntry(
            run = run,
            relativePath = "tie.txt",
            stage = JournalStage.VERIFIED_DONE,
            updatedAtEpochMs = now,
        )
        val doneA = doneBase.copy(
            localSize = 30L,
            outcome = doneBase.outcome!!.copy(localSize = 30L, remoteEtag = "\"z\""),
        )
        val doneB = doneBase.copy(
            localSize = 10L,
            outcome = doneBase.outcome!!.copy(localSize = 10L, remoteEtag = "\"a\""),
        )
        val doneC = doneBase.copy(
            localSize = 20L,
            outcome = doneBase.outcome!!.copy(localSize = 20L, remoteEtag = "\"m\""),
        )
        expected = null
        for (perm in permutations(listOf(doneA, doneB, doneC))) {
            val pruned = TransferJournal.prune(
                mkState(listOf(run), perm),
                nowMs = now,
                maxEntries = 8,
                maxEntriesPerRule = 8,
            )
            assertEquals(1, pruned.entries.size)
            assertEquals(10L, pruned.entries.single().localSize)
            if (expected == null) expected = pruned else assertEquals(expected, pruned)
        }

        // Duplicate runs: omitted source/lastHeartbeat/rule/profile/binding tie fields.
        val runBase = JournalRun(
            runId = "dup-run",
            ruleId = "rule-1",
            profileId = "profile-a",
            bindingHash = binding(),
            ruleIdentityScope = scope(),
            startedAtEpochMs = 900_000L,
            updatedAtEpochMs = now,
            status = JournalRunStatus.ACTIVE,
            phase = JournalRunPhase.SCANNING,
            source = JournalRunSource.PERIODIC,
            completedCount = 0,
            lastHeartbeatEpochMs = 900_000L,
            pendingCleanup = false,
        )
        val runA = runBase.copy(
            source = JournalRunSource.AUTOMATION,
            lastHeartbeatEpochMs = 950_000L,
            pendingCleanup = true,
        )
        val runB = runBase.copy(
            source = JournalRunSource.MANUAL,
            lastHeartbeatEpochMs = 920_000L,
            pendingCleanup = true,
        )
        val runC = runBase.copy(
            source = JournalRunSource.PERIODIC,
            lastHeartbeatEpochMs = 940_000L,
            pendingCleanup = false,
        )
        var expectedRuns: JournalState? = null
        for (perm in permutations(listOf(runBase, runA, runB, runC))) {
            val pruned = TransferJournal.prune(
                mkState(perm, emptyList()),
                nowMs = now,
                maxEntries = 8,
                maxEntriesPerRule = 8,
                maxRuns = 8,
            )
            assertEquals(1, pruned.runs.size)
            assertEquals(runBase, pruned.runs.single())
            if (expectedRuns == null) expectedRuns = pruned else assertEquals(expectedRuns, pruned)
        }
        val differentSource = runBase.copy(source = JournalRunSource.RETRY)
        val differentProfile = runBase.copy(profileId = "profile-z")
        val differentBinding = runBase.copy(bindingHash = binding('c'))
        val differentScope = runBase.copy(ruleIdentityScope = scope('d'))
        val differentHeartbeat = runBase.copy(lastHeartbeatEpochMs = 930_000L)
        val runPair = listOf(runBase, differentHeartbeat)
        val forward = TransferJournal.prune(mkState(runPair, emptyList()), nowMs = now, maxRuns = 8)
        val backward = TransferJournal.prune(mkState(runPair.reversed(), emptyList()), nowMs = now, maxRuns = 8)
        assertEquals(forward, backward)
        assertEquals(900_000L, forward.runs.single().lastHeartbeatEpochMs)
        for (variant in listOf(differentSource, differentProfile, differentBinding, differentScope)) {
            val p1 = TransferJournal.prune(mkState(listOf(runBase, variant), emptyList()), nowMs = now, maxRuns = 8)
            val p2 = TransferJournal.prune(mkState(listOf(variant, runBase), emptyList()), nowMs = now, maxRuns = 8)
            assertEquals(p1, p2)
            assertEquals(1, p1.runs.size)
        }
        for (variant in listOf(
            runBase.copy(pendingCleanup = true),
            runBase.copy(completedCount = 7),
        )) {
            val forwardTie = TransferJournal.prune(
                mkState(listOf(runBase, variant), emptyList()),
                nowMs = now,
                maxRuns = 8,
            )
            val backwardTie = TransferJournal.prune(
                mkState(listOf(variant, runBase), emptyList()),
                nowMs = now,
                maxRuns = 8,
            )
            assertEquals(forwardTie, backwardTie)
            assertEquals(1, forwardTie.runs.size)
            assertEquals(runBase, forwardTie.runs.single())
        }
    }

    @Test
    fun redactionToStringNeverLeaksPathsEtagsHashesIdsOrSecrets() {
        val sensitivePath = "docs/private-tax-return.pdf"
        val sensitiveEtag = "\"secret-etag-123\""
        val sensitiveHash = "9".repeat(64)
        val sensitiveResume = "1".repeat(32)
        val run = mkRun(runId = "run-secret-id", ruleId = "rule-secret-id")
        val entry = mkEntry(
            run = run,
            relativePath = sensitivePath,
            stage = JournalStage.IN_FLIGHT,
            resumeKey = sensitiveResume,
            tempNameKind = JournalTempNameKind.STABLE,
            sidecarPresent = true,
            localHash = sensitiveHash,
            remoteEtag = sensitiveEtag,
            spoolRef = "private-spool-ref",
            backupRef = "private-backup-ref",
            chunkRef = "private-chunk-ref",
        )
        assertTrue(TransferJournal.isValidEntry(entry))
        val entryText = entry.toString()
        for (secret in listOf(
            sensitivePath,
            sensitiveEtag,
            sensitiveHash,
            sensitiveResume,
            entry.entryKey,
            entry.entryKey.take(8),
            entry.runId,
            entry.runId.take(8),
            entry.ruleId,
            entry.ruleId.take(8),
            entry.profileId,
            entry.bindingHash,
            "private-spool-ref",
            "private-backup-ref",
            "private-chunk-ref",
        )) {
            assertFalse("entry toString leaked $secret: $entryText", entryText.contains(secret))
        }
        val outcome = mkOutcome(
            remoteEtag = sensitiveEtag,
            localHash = sensitiveHash,
            removedRelativePath = sensitivePath,
        )
        val outcomeText = outcome.toString()
        for (secret in listOf(sensitivePath, sensitiveEtag, sensitiveHash, sensitiveHash.take(8))) {
            assertFalse("outcome toString leaked $secret: $outcomeText", outcomeText.contains(secret))
        }
        val runText = run.toString()
        for (secret in listOf(
            run.runId,
            run.ruleId,
            run.profileId,
            run.bindingHash,
            run.ruleIdentityScope,
        )) {
            assertFalse("run toString leaked $secret: $runText", runText.contains(secret))
        }
        val state = mkState(listOf(run), listOf(entry))
        val stateText = state.toString()
        for (secret in listOf(sensitivePath, sensitiveEtag, sensitiveHash, entry.entryKey)) {
            assertFalse("state toString leaked $secret: $stateText", stateText.contains(secret))
        }
        val encoded = TransferJournalCodec.encode(state)
        assertTrue(encoded is JournalEncodeResult.Valid)
        val encodedText = encoded.toString()
        for (secret in listOf(sensitivePath, sensitiveEtag, sensitiveHash, "relativePath", "remoteEtag")) {
            assertFalse("encode result toString leaked $secret: $encodedText", encodedText.contains(secret))
        }
        val decoded = TransferJournalCodec.decode((encoded as JournalEncodeResult.Valid).json)
        assertTrue(decoded is JournalDecodeResult.Valid)
        val decodedText = decoded.toString()
        for (secret in listOf(sensitivePath, sensitiveEtag, sensitiveHash, entry.entryKey)) {
            assertFalse("decode result toString leaked $secret: $decodedText", decodedText.contains(secret))
        }
    }

    @Test
    fun journalStateDefensivelyCopiesEntriesAndRunsIntoLists() {
        val run = mkRun()
        val entry = mkEntry(run = run)
        val mutableEntries = mutableListOf(entry)
        val mutableRuns = mutableListOf(run)
        val state = JournalState(
            updatedAtEpochMs = now,
            entries = mutableEntries,
            runs = mutableRuns,
        )
        mutableEntries.clear()
        mutableRuns.clear()
        assertEquals(listOf(entry), state.entries)
        assertEquals(listOf(run), state.runs)

        @Suppress("UNCHECKED_CAST")
        val entriesAsMutable = state.entries as MutableList<JournalEntry>
        @Suppress("UNCHECKED_CAST")
        val runsAsMutable = state.runs as MutableList<JournalRun>
        assertTrue(runCatching { entriesAsMutable.add(entry) }.isFailure)
        assertTrue(runCatching { entriesAsMutable.clear() }.isFailure)
        assertTrue(runCatching { runsAsMutable.add(run) }.isFailure)
        assertTrue(runCatching { runsAsMutable.clear() }.isFailure)
        assertEquals(listOf(entry), state.entries)
        assertEquals(listOf(run), state.runs)

        val copyEntries = mutableListOf(entry, mkEntry(run = run, relativePath = "docs/two.txt"))
        val copyRuns = mutableListOf(run, mkRun(runId = "run-2", ruleId = "rule-2"))
        val copied = state.copy(entries = copyEntries, runs = copyRuns)
        copyEntries.clear()
        copyRuns.clear()
        assertEquals(2, copied.entries.size)
        assertEquals(2, copied.runs.size)
        assertEquals(1, state.entries.size)
        assertEquals(1, state.runs.size)
    }

    @Test
    fun decoderRejectsNestedDuplicateKeysAndEscapedLoneSurrogates() {
        val richJson = encodeOrFail(richState())
        val directionField = "\"direction\":\"UPLOAD\""
        assertTrue(richJson.contains(directionField))
        assertInvalid(
            richJson.replace(directionField, "$directionField,\"direction\":\"UPLOAD\""),
            JournalCodecError.DUPLICATE_KEY,
        )
        assertInvalid(
            richJson.replace(directionField, "$directionField,\"\\u0064irection\":\"UPLOAD\""),
            JournalCodecError.DUPLICATE_KEY,
        )

        val json = encodeOrFail(mkState(listOf(mkRun()), listOf(mkEntry())))
        assertInvalid(
            json.replace("\"rule-1\"", "\"rule-\\uD800\""),
            JournalCodecError.INVALID_UTF8,
        )
        assertInvalid(
            json.replace("\"rule-1\"", "\"rule-\\uDC00\""),
            JournalCodecError.INVALID_UTF8,
        )
        val entryJson = encodeOrFail(mkState(listOf(mkRun()), listOf(mkEntry())))
        assertInvalid(
            entryJson.replace("\"attemptCount\":1", "\"attemptCount\":1,\"attemptCount\":1"),
            JournalCodecError.DUPLICATE_KEY,
        )
        assertInvalid(
            entryJson.replace(
                "\"attemptCount\":1",
                "\"attemptCount\":1,\"\\u0061ttemptCount\":1",
            ),
            JournalCodecError.DUPLICATE_KEY,
        )
    }

    // ---- deterministic fuzz ------------------------------------------------

    @Test
    fun fixedSeedCorruptedInputsNeverThrowUnexpectedly() {
        val validJson = encodeOrFail(richState())
        val validBytes = validJson.toByteArray(StandardCharsets.UTF_8)
        val random = Random(20270101L)
        val chars = "{}[]\":,\\u0123456789abcdefABCDEF \t\n\r\u0000\u0001\u007f\uD800\uDC00é中"
        repeat(400) { iteration ->
            val mutatedString: String? = when (iteration % 5) {
                0 -> {
                    // Truncate at a random UTF-8 character boundary.
                    val cut = if (validJson.isEmpty()) 0 else random.nextInt(validJson.length + 1)
                    validJson.substring(0, cut)
                }
                1 -> {
                    // Random character substitution/insertion.
                    val sb = StringBuilder(validJson)
                    repeat(1 + random.nextInt(4)) {
                        if (sb.isNotEmpty()) {
                            val idx = random.nextInt(sb.length)
                            sb.setCharAt(idx, chars[random.nextInt(chars.length)])
                        }
                    }
                    sb.toString()
                }
                2 -> buildString {
                    val len = random.nextInt(200)
                    repeat(len) { append(chars[random.nextInt(chars.length)]) }
                }
                3 -> {
                    // Delete a random slice.
                    val start = random.nextInt(validJson.length)
                    val end = minOf(validJson.length, start + 1 + random.nextInt(20))
                    validJson.removeRange(start, end)
                }
                else -> {
                    // Duplicate an existing JSON fragment/field.
                    val idx = validJson.indexOf(',')
                    if (idx > 0) validJson.substring(0, idx) + "," + validJson.substring(idx + 1)
                    else validJson
                }
            }
            val stringResult = TransferJournalCodec.decode(mutatedString)
            assertTrue(stringResult is JournalDecodeResult.Valid || stringResult is JournalDecodeResult.Invalid)
            if (stringResult is JournalDecodeResult.Valid) {
                assertTrue(TransferJournal.isValidState(stringResult.state))
                assertTrue(TransferJournalCodec.encode(stringResult.state) is JournalEncodeResult.Valid)
            }

            val mutatedBytes = when (iteration % 4) {
                0 -> validBytes.copyOf(random.nextInt(validBytes.size + 1))
                1 -> validBytes.copyOf().also { bytes ->
                    if (bytes.isNotEmpty()) bytes[random.nextInt(bytes.size)] = random.nextInt(256).toByte()
                }
                2 -> ByteArray(random.nextInt(256)) { random.nextInt(256).toByte() }
                else -> byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00.toByte(), 0x7B.toByte())
            }
            val byteResult = TransferJournalCodec.decode(mutatedBytes)
            assertTrue(byteResult is JournalDecodeResult.Valid || byteResult is JournalDecodeResult.Invalid)
            if (byteResult is JournalDecodeResult.Valid) {
                assertTrue(TransferJournal.isValidState(byteResult.state))
            }
        }
        // Null inputs are handled explicitly.
        assertInvalid(null as String?, JournalCodecError.EMPTY)
        assertInvalidBytes(null, JournalCodecError.EMPTY)
    }
}
