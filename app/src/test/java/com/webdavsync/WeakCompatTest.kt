package com.webdavsync

import com.webdavsync.data.SyncMode
import com.webdavsync.sync.ContentHash
import com.webdavsync.sync.HttpStatusException
import com.webdavsync.sync.RangeGetResult
import com.webdavsync.sync.RemoteStat
import com.webdavsync.sync.SyncEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

/** Opt-in weak/no-ETag server compatibility (fail-closed by default). */
class WeakCompatTest {

    private val day = 24L * 60L * 60L * 1000L

    private fun sync(engine: SyncEngine) = runBlocking { engine.runAll() }

    private fun sha(text: String): String =
        ContentHash.sha256(ByteArrayInputStream(text.toByteArray()))

    private val capability = "server has no usable ETag/Depth-0 stat"
    private val optionHint = "enable 'Allow weak/missing ETag servers'"

    private fun replaceUploadFixture(allowWeak: Boolean): EngineFixture {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
            allowWeakServerEtags = allowWeak,
        )
        val node = f.fs.addFile(root, "a.txt", "ABCDEF".toByteArray(), modified = 900L)
        f.remote.addFile("sync/a.txt", "abcdef".toByteArray(), modified = 500L)
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = 6, localSize = 6, localModified = 500L,
            remoteModified = 500L, remoteEtag = null, localHash = sha("ABCDEF"),
        )
        f.setState(listOf(rule), listOf(rec))
        f.remote.statOverrides["sync/a.txt"] = null
        return f
    }

    private fun deleteRemoteFixture(allowWeak: Boolean): EngineFixture {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true,
            allowWeakServerEtags = allowWeak,
        )
        val node = f.fs.addFile(root, "gone.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/gone.txt", "old".toByteArray(), modified = 500L)
        val rec = f.record(
            rule, node, relativePath = "gone.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
            remoteModified = 500L, remoteEtag = null, localHash = sha("old"),
        )
        f.setState(listOf(rule), listOf(rec))
        f.fs.delete(node)
        f.remote.statOverrides["sync/gone.txt"] = null
        return f
    }

    private fun keepLocalFixture(allowWeak: Boolean): EngineFixture {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync",
            allowWeakServerEtags = allowWeak,
        )
        f.setState(listOf(rule))
        val node = f.fs.addFile(root, "c.txt", "phone".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c.txt", "server".toByteArray(), modified = 500L)
        f.store.setSynced(
            listOf(
                f.record(
                    rule, node, relativePath = "c.txt", syncedAt = f.now - day,
                    remoteSize = 6, localSize = 5, localModified = 500L,
                    remoteModified = 500L, remoteEtag = null, localHash = sha("phone"),
                ),
            ),
        )
        f.remote.statOverrides["sync/c.txt"] = null
        return f
    }

    @Test
    fun unconfirmableReplaceUploadFallbackAbortsByDefaultAndProceedsInWeakMode() {
        val f = replaceUploadFixture(allowWeak = false)
        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(0, s.uploaded)
        assertTrue(s.messages.any {
            it.contains("cannot confirm remote file unchanged before replace upload on sync/a.txt")
        })
        assertTrue(s.messages.any { it.contains(capability) && it.contains(optionHint) && it.contains("remote untouched") })
        assertTrue(f.remote.moveCalls.isEmpty())
        assertTrue(f.remote.putReplaceCalls.isEmpty())
        assertTrue(f.remote.files.keys.none { it.startsWith("sync/.wds-trash/") })
        assertArrayEquals("abcdef".toByteArray(), f.remote.files["sync/a.txt"])
        val stored = f.store.state.syncedFiles.single()
        assertEquals("a.txt", stored.relativePath)
        assertNull(stored.remoteEtag)
        assertEquals(6L, stored.remoteSize)

        val g = replaceUploadFixture(allowWeak = true)
        val sg = sync(g.engine)
        assertEquals(0, sg.errors)
        assertEquals(1, sg.uploaded)
        val move = g.remote.moveCalls.single()
        assertNull(move.ifMatchEtag)
        assertArrayEquals("ABCDEF".toByteArray(), g.remote.files["sync/a.txt"])
        assertTrue(g.remote.files.keys.any { it.startsWith("sync/.wds-trash/") })
        assertTrue(sg.messages.any {
            it.contains("Rule: weak-server compatibility used for replace upload on sync/a.txt") &&
                it.contains("remote unchanged could not be confirmed")
        })
    }

    @Test
    fun unconfirmableDeleteRemoteAbortsByDefaultAndProceedsInWeakMode() {
        val f = deleteRemoteFixture(allowWeak = false)
        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertTrue(s.messages.any {
            it.contains("cannot confirm remote file unchanged before delete remote on sync/gone.txt")
        })
        assertTrue(s.messages.any { it.contains(capability) && it.contains(optionHint) })
        assertTrue(f.remote.moveCalls.isEmpty())
        assertTrue(f.remote.files.keys.none { it.startsWith("sync/.wds-trash/") })
        assertArrayEquals("old".toByteArray(), f.remote.files["sync/gone.txt"])
        assertEquals("gone.txt", f.store.state.syncedFiles.single().relativePath)

        val g = deleteRemoteFixture(allowWeak = true)
        val sg = sync(g.engine)
        assertEquals(0, sg.errors)
        val move = g.remote.moveCalls.single()
        assertNull(move.ifMatchEtag)
        assertNull(g.remote.files["sync/gone.txt"])
        assertTrue(g.remote.files.keys.any { it.startsWith("sync/.wds-trash/") })
        assertTrue(sg.messages.any {
            it.contains("Rule: weak-server compatibility used for delete remote on sync/gone.txt") &&
                it.contains("remote unchanged could not be confirmed")
        })
        assertTrue("successful delete removes the old record", g.store.state.syncedFiles.none { it.relativePath == "gone.txt" })
    }

    @Test
    fun unconfirmableKeepLocalConflictResolutionAbortsByDefaultAndProceedsInWeakMode() {
        val f = keepLocalFixture(allowWeak = false)
        val failed = runBlocking {
            f.engine.resolveConflicts("r1", setOf("c.txt"), SyncEngine.ConflictChoice.KEEP_LOCAL)
        }
        assertTrue(failed.isFailure)
        val failureMessage = failed.exceptionOrNull()!!.message!!
        assertTrue(failureMessage.contains("cannot confirm remote file unchanged before conflict resolution on sync/c.txt"))
        assertTrue(failureMessage.contains(capability))
        assertTrue(failureMessage.contains(optionHint))
        assertTrue(f.remote.moveCalls.isEmpty())
        assertTrue(f.remote.files.keys.none { it.startsWith("sync/.wds-trash/") })
        assertArrayEquals("server".toByteArray(), f.remote.files["sync/c.txt"])
        assertEquals("c.txt", f.store.state.syncedFiles.single().relativePath)

        val g = keepLocalFixture(allowWeak = true)
        val ok = runBlocking {
            g.engine.resolveConflicts("r1", setOf("c.txt"), SyncEngine.ConflictChoice.KEEP_LOCAL)
        }
        assertTrue(ok.isSuccess)
        assertEquals(1, ok.getOrThrow())
        val move = g.remote.moveCalls.single()
        assertNull(move.ifMatchEtag)
        assertNull(g.remote.files["sync/c.txt"])
        assertTrue(g.remote.files.keys.any { it.startsWith("sync/.wds-trash/") })
        val log = g.store.state.logs.single()
        assertEquals(com.webdavsync.data.LogOutcome.SUCCESS, log.outcome)
        assertTrue(log.message.contains("Rule: weak-server compatibility used for conflict resolution on sync/c.txt"))
        assertTrue(log.message.contains("remote unchanged could not be confirmed"))
    }

    @Test
    fun changedRemoteAlwaysAbortsEvenInWeakMode() {
        data class Case(val name: String, val listingEtag: String?, val stat: RemoteStat?)
        val cases = listOf(
            Case("size", null, RemoteStat(7, 500L, null)),
            Case("mtime", null, RemoteStat(6, 600L, null)),
            Case("etag", "W/\"e1\"", RemoteStat(6, 500L, "W/\"e2\"")),
        )
        for (case in cases) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
                allowWeakServerEtags = true,
            )
            val node = f.fs.addFile(root, "a.txt", "ABCDEF".toByteArray(), modified = 900L)
            f.remote.addFile("sync/a.txt", "abcdef".toByteArray(), modified = 500L)
            if (case.listingEtag != null) f.remote.etags["sync/a.txt"] = case.listingEtag
            val rec = f.record(
                rule, node, relativePath = "a.txt", syncedAt = f.now - day,
                remoteSize = 6, localSize = 6, localModified = 500L,
                remoteModified = 500L, remoteEtag = case.listingEtag, localHash = sha("ABCDEF"),
            )
            f.setState(listOf(rule), listOf(rec))
            f.remote.statOverrides["sync/a.txt"] = case.stat

            val s = sync(f.engine)
            assertEquals("case=${case.name} errors", 1, s.errors)
            assertEquals("case=${case.name} uploaded", 0, s.uploaded)
            assertTrue(
                "case=${case.name} message",
                s.messages.any { it.contains("remote file changed since listing (replace upload)") },
            )
            assertTrue(
                "case=${case.name} must not claim weak compat",
                s.messages.none { it.contains("weak-server compatibility used") },
            )
            assertTrue("case=${case.name}", f.remote.moveCalls.isEmpty())
            assertTrue("case=${case.name}", f.remote.putReplaceCalls.isEmpty())
            assertTrue("case=${case.name}", f.remote.files.keys.none { it.startsWith("sync/.wds-trash/") })
            assertArrayEquals("case=${case.name}", "abcdef".toByteArray(), f.remote.files["sync/a.txt"])
            assertArrayEquals("case=${case.name}", "ABCDEF".toByteArray(), node.content)
            assertEquals("case=${case.name}", case.listingEtag, f.store.state.syncedFiles.single().remoteEtag)
        }

        // Delete remote: a definite size mismatch still aborts with weak mode on.
        val d = EngineFixture()
        val rootD = d.tree()
        val ruleD = d.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true,
            allowWeakServerEtags = true,
        )
        val nodeD = d.fs.addFile(rootD, "gone.txt", "old".toByteArray(), modified = 500L)
        d.remote.addFile("sync/gone.txt", "old".toByteArray(), modified = 500L)
        d.setState(
            listOf(ruleD),
            listOf(
                d.record(
                    ruleD, nodeD, relativePath = "gone.txt", syncedAt = d.now - day,
                    remoteSize = 3, localSize = 3, localModified = 500L,
                    remoteModified = 500L, remoteEtag = null, localHash = sha("old"),
                ),
            ),
        )
        d.fs.delete(nodeD)
        d.remote.statOverrides["sync/gone.txt"] = RemoteStat(4, 500L, null)
        val sd = sync(d.engine)
        assertEquals(1, sd.errors)
        assertTrue(sd.messages.any { it.contains("remote file changed since listing (delete remote)") })
        assertTrue(d.remote.moveCalls.isEmpty())
        assertArrayEquals("old".toByteArray(), d.remote.files["sync/gone.txt"])
    }

    @Test
    fun confirmedChecksProceedInBothModesWithoutCompatNote() {
        for (allowWeak in listOf(false, true)) {
            // Weak expected ETag matching the stat ETag.
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
                allowWeakServerEtags = allowWeak,
            )
            val node = f.fs.addFile(root, "a.txt", "ABCDEF".toByteArray(), modified = 900L)
            f.remote.addFile("sync/a.txt", "abcdef".toByteArray(), modified = 500L)
            f.remote.etags["sync/a.txt"] = "W/\"e1\""
            f.setState(
                listOf(rule),
                listOf(
                    f.record(
                        rule, node, relativePath = "a.txt", syncedAt = f.now - day,
                        remoteSize = 6, localSize = 6, localModified = 500L,
                        remoteModified = 500L, remoteEtag = "W/\"e1\"", localHash = sha("ABCDEF"),
                    ),
                ),
            )
            f.remote.statOverrides["sync/a.txt"] = RemoteStat(6, 500L, "W/\"e1\"")
            val s = sync(f.engine)
            assertEquals("allowWeak=$allowWeak errors", 0, s.errors)
            assertEquals("allowWeak=$allowWeak uploaded", 1, s.uploaded)
            assertEquals("allowWeak=$allowWeak moves", 1, f.remote.moveCalls.size)
            assertNull("allowWeak=$allowWeak ifMatch", f.remote.moveCalls.single().ifMatchEtag)
            assertTrue(
                "allowWeak=$allowWeak no compat note",
                s.messages.none { it.contains("weak-server compatibility used") },
            )
            assertArrayEquals("ABCDEF".toByteArray(), f.remote.files["sync/a.txt"])

            // Blank expected ETag confirmed by matching size+mtime.
            val g = EngineFixture()
            val rootG = g.tree()
            val ruleG = g.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
                allowWeakServerEtags = allowWeak,
            )
            val nodeG = g.fs.addFile(rootG, "a.txt", "ABCDEF".toByteArray(), modified = 900L)
            g.remote.addFile("sync/a.txt", "abcdef".toByteArray(), modified = 500L)
            g.setState(
                listOf(ruleG),
                listOf(
                    g.record(
                        ruleG, nodeG, relativePath = "a.txt", syncedAt = g.now - day,
                        remoteSize = 6, localSize = 6, localModified = 500L,
                        remoteModified = 500L, remoteEtag = null, localHash = sha("ABCDEF"),
                    ),
                ),
            )
            g.remote.statOverrides["sync/a.txt"] = RemoteStat(6, 500L, null)
            val sg = sync(g.engine)
            assertEquals("allowWeak=$allowWeak blank errors", 0, sg.errors)
            assertEquals("allowWeak=$allowWeak blank uploaded", 1, sg.uploaded)
            assertTrue(
                "allowWeak=$allowWeak blank no compat note",
                sg.messages.none { it.contains("weak-server compatibility used") },
            )
            assertArrayEquals("ABCDEF".toByteArray(), g.remote.files["sync/a.txt"])
        }
    }

    @Test
    fun strongEtagPathsUseIfMatchRegardlessOfWeakMode() {
        for (allowWeak in listOf(false, true)) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
                allowWeakServerEtags = allowWeak,
            )
            val node = f.fs.addFile(root, "a.txt", "ABCDEF".toByteArray(), modified = 900L)
            f.remote.addFile("sync/a.txt", "abcdef".toByteArray(), modified = 500L)
            f.remote.etags["sync/a.txt"] = "\"e1\""
            f.setState(
                listOf(rule),
                listOf(
                    f.record(
                        rule, node, relativePath = "a.txt", syncedAt = f.now - day,
                        remoteSize = 6, localSize = 6, localModified = 500L,
                        remoteModified = 500L, remoteEtag = "\"e1\"", localHash = sha("ABCDEF"),
                    ),
                ),
            )
            f.remote.statOverrides["sync/a.txt"] = null
            val s = sync(f.engine)
            assertEquals("allowWeak=$allowWeak replace errors", 0, s.errors)
            assertEquals(listOf("sync/a.txt" to "\"e1\""), f.remote.putReplaceCalls)
            assertTrue("allowWeak=$allowWeak replace uses no trash move", f.remote.moveCalls.isEmpty())
            assertTrue(
                "allowWeak=$allowWeak replace no compat note",
                s.messages.none { it.contains("weak-server compatibility used") },
            )
            assertArrayEquals("ABCDEF".toByteArray(), f.remote.files["sync/a.txt"])

            val d = EngineFixture()
            val rootD = d.tree()
            val ruleD = d.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true,
                allowWeakServerEtags = allowWeak,
            )
            val nodeD = d.fs.addFile(rootD, "gone.txt", "old".toByteArray(), modified = 500L)
            d.remote.addFile("sync/gone.txt", "old".toByteArray(), modified = 500L)
            d.remote.etags["sync/gone.txt"] = "\"e2\""
            d.setState(
                listOf(ruleD),
                listOf(
                    d.record(
                        ruleD, nodeD, relativePath = "gone.txt", syncedAt = d.now - day,
                        remoteSize = 3, localSize = 3, localModified = 500L,
                        remoteModified = 500L, remoteEtag = "\"e2\"", localHash = sha("old"),
                    ),
                ),
            )
            d.fs.delete(nodeD)
            d.remote.statOverrides["sync/gone.txt"] = null
            val sd = sync(d.engine)
            assertEquals("allowWeak=$allowWeak delete errors", 0, sd.errors)
            assertEquals(1, d.remote.moveCalls.size)
            assertEquals("\"e2\"", d.remote.moveCalls.single().ifMatchEtag)
            assertTrue(
                "allowWeak=$allowWeak delete no compat note",
                sd.messages.none { it.contains("weak-server compatibility used") },
            )
        }
    }

    // ---- replace download expectedEtag wiring -------------------------------

    private fun replaceDownloadFixture(listingEtag: String?, allowWeak: Boolean): EngineFixture {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
            allowWeakServerEtags = allowWeak,
        )
        val node = f.fs.addFile(root, "a.txt", "old".toByteArray(), modified = 500L)
        f.remote.addFile("sync/a.txt", "NEW".toByteArray(), modified = 600L)
        if (listingEtag != null) f.remote.etags["sync/a.txt"] = listingEtag
        val rec = f.record(
            rule, node, relativePath = "a.txt", syncedAt = f.now - day,
            remoteSize = 3, localSize = 3, localModified = 500L,
            remoteModified = 500L, remoteEtag = "W/\"e1\"", localHash = sha("old"),
        )
        f.setState(listOf(rule), listOf(rec))
        return f
    }

    @Test
    fun replaceDownloadWeakOrMissingListingEtagDefaultValidatesAndWeakModeSkipsWithNote() {
        // Weak listing ETag: default validates the weak response tag.
        val f = replaceDownloadFixture("W/\"e2\"", allowWeak = false)
        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.downloaded)
        val call = f.remote.rangeGetCalls.single()
        assertEquals("W/\"e2\"", call.expectedEtag)
        assertNull(call.ifMatchEtag)
        assertNull(call.ifRangeEtag)
        assertTrue(s.messages.none { it.contains("weak-server compatibility used for replace download") })
        assertArrayEquals("NEW".toByteArray(), (f.fs.children(f.fs.roots.values.single()).single { it.name == "a.txt" } as FakeLocalFs.Node).content)

        // Weak listing ETag: weak mode passes null and notes the compatibility use.
        val g = replaceDownloadFixture("W/\"e2\"", allowWeak = true)
        val sg = sync(g.engine)
        assertEquals(0, sg.errors)
        assertEquals(1, sg.downloaded)
        val callG = g.remote.rangeGetCalls.single()
        assertNull(callG.expectedEtag)
        assertNull(callG.ifMatchEtag)
        assertNull(callG.ifRangeEtag)
        assertTrue(sg.messages.any {
            it.contains("Rule: weak-server compatibility used for replace download on a.txt")
        })
        assertArrayEquals("NEW".toByteArray(), (g.fs.children(g.fs.roots.values.single()).single { it.name == "a.txt" } as FakeLocalFs.Node).content)
        val trashed = g.fs.children(g.fs.roots.values.single()).single { (it.name ?: "").startsWith(".wds-trash-") }
        assertArrayEquals("old".toByteArray(), (trashed as FakeLocalFs.Node).content)

        // Missing listing ETag: default keeps its existing null expectedEtag, weak mode notes it.
        val m = replaceDownloadFixture(null, allowWeak = false)
        val sm = sync(m.engine)
        assertEquals(0, sm.errors)
        assertEquals(1, sm.downloaded)
        assertNull(m.remote.rangeGetCalls.single().expectedEtag)
        assertTrue(sm.messages.none { it.contains("weak-server compatibility used for replace download") })

        val mw = replaceDownloadFixture(null, allowWeak = true)
        val smw = sync(mw.engine)
        assertEquals(0, smw.errors)
        assertEquals(1, smw.downloaded)
        assertNull(mw.remote.rangeGetCalls.single().expectedEtag)
        assertTrue(smw.messages.any {
            it.contains("Rule: weak-server compatibility used for replace download on a.txt")
        })
    }

    @Test
    fun replaceDownloadStrongListingEtagAlwaysPassedInBothModes() {
        for (allowWeak in listOf(false, true)) {
            val f = replaceDownloadFixture("\"e9\"", allowWeak = allowWeak)
            val s = sync(f.engine)
            assertEquals("allowWeak=$allowWeak errors", 0, s.errors)
            assertEquals("allowWeak=$allowWeak downloaded", 1, s.downloaded)
            val call = f.remote.rangeGetCalls.single()
            assertEquals("allowWeak=$allowWeak expected", "\"e9\"", call.expectedEtag)
            assertEquals("allowWeak=$allowWeak ifMatch", "\"e9\"", call.ifMatchEtag)
            assertTrue(
                "allowWeak=$allowWeak no compat note",
                s.messages.none { it.contains("weak-server compatibility used for replace download") },
            )
        }
    }

    @Test
    fun replaceDownloadMalformedListingEtagFailsClosedByDefaultAndProceedsInWeakMode() {
        for (etag in listOf("*", "e1", "\"\"", "\"bad\"tag\"", "w/\"e1\"")) {
            val f = replaceDownloadFixture(etag, allowWeak = false)
            val s = sync(f.engine)
            assertEquals("etag=$etag errors", 1, s.errors)
            assertEquals("etag=$etag downloaded", 0, s.downloaded)
            assertTrue("etag=$etag no GET", f.remote.rangeGetCalls.isEmpty())
            val root = f.fs.roots.values.single()
            assertArrayEquals("etag=$etag local kept", "old".toByteArray(), (f.fs.children(root).single { it.name == "a.txt" } as FakeLocalFs.Node).content)
            assertTrue("etag=$etag no trash", f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
            val stored = f.store.state.syncedFiles.single()
            assertEquals("etag=$etag record etag", "W/\"e1\"", stored.remoteEtag)
            assertEquals("etag=$etag record mtime", 500L, stored.remoteModified)
            assertArrayEquals("etag=$etag remote untouched", "NEW".toByteArray(), f.remote.files["sync/a.txt"])

            val g = replaceDownloadFixture(etag, allowWeak = true)
            val sg = sync(g.engine)
            assertEquals("etag=$etag weak errors", 0, sg.errors)
            assertEquals("etag=$etag weak downloaded", 1, sg.downloaded)
            val call = g.remote.rangeGetCalls.single()
            assertNull("etag=$etag weak expected", call.expectedEtag)
            assertNull("etag=$etag weak ifMatch", call.ifMatchEtag)
            assertNull("etag=$etag weak ifRange", call.ifRangeEtag)
            assertTrue(sg.messages.any {
                it.contains("Rule: weak-server compatibility used for replace download on a.txt")
            })
            val rootG = g.fs.roots.values.single()
            assertArrayEquals("etag=$etag weak local", "NEW".toByteArray(), (g.fs.children(rootG).single { it.name == "a.txt" } as FakeLocalFs.Node).content)
            val trashed = g.fs.children(rootG).single { (it.name ?: "").startsWith(".wds-trash-") }
            assertArrayEquals("etag=$etag weak trash", "old".toByteArray(), (trashed as FakeLocalFs.Node).content)
        }
    }

    @Test
    fun keepBothCanonicalRestoreUsesSameExpectedEtagRules() {
        for (allowWeak in listOf(false, true)) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync",
                allowWeakServerEtags = allowWeak, keepBothConflictCopies = true,
            )
            f.setState(listOf(rule))
            f.fs.addFile(root, "c.txt", "phone".toByteArray(), modified = 500L)
            f.remote.addFile("sync/c.txt", "server version".toByteArray(), modified = 500L)
            f.remote.etags["sync/c.txt"] = "W/\"e1\""
            val s = sync(f.engine)
            assertEquals("allowWeak=$allowWeak errors", 0, s.errors)
            val call = f.remote.rangeGetCalls.single { it.path == "sync/c.txt" }
            if (allowWeak) {
                assertNull(call.expectedEtag)
                assertTrue(s.messages.any {
                    it.contains("Rule: weak-server compatibility used for replace download on c.txt")
                })
            } else {
                assertEquals("W/\"e1\"", call.expectedEtag)
                assertTrue(s.messages.none { it.contains("weak-server compatibility used for replace download") })
            }
            assertNull(call.ifMatchEtag)
            assertNull(call.ifRangeEtag)

            // Strong listing ETag keeps strong expected validation in both modes.
            val g = EngineFixture()
            val rootG = g.tree()
            val ruleG = g.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync",
                allowWeakServerEtags = allowWeak, keepBothConflictCopies = true,
            )
            g.setState(listOf(ruleG))
            g.fs.addFile(rootG, "c.txt", "phone".toByteArray(), modified = 500L)
            g.remote.addFile("sync/c.txt", "server version".toByteArray(), modified = 500L)
            g.remote.etags["sync/c.txt"] = "\"e9\""
            val sg = sync(g.engine)
            assertEquals("allowWeak=$allowWeak strong errors", 0, sg.errors)
            val strongCall = g.remote.rangeGetCalls.single { it.path == "sync/c.txt" }
            assertEquals("allowWeak=$allowWeak strong expected", "\"e9\"", strongCall.expectedEtag)
            assertEquals("allowWeak=$allowWeak strong ifMatch", "\"e9\"", strongCall.ifMatchEtag)
            assertTrue(
                "allowWeak=$allowWeak strong no compat note",
                sg.messages.none { it.contains("weak-server compatibility used for replace download") },
            )
        }
    }

    // ---- diagnostics --------------------------------------------------------

    private val diagnostic =
        "Rule: server returns weak/missing/unusable ETags; replace/delete propagation on this server " +
            "may stop safely until 'Allow weak/missing ETag servers' is enabled"

    @Test
    fun listingDiagnosticNoteAppearsOncePerRunWithPropagationAndCompatOff() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", propagateEdits = true,
        )
        f.setState(listOf(rule))
        f.remote.addFile("sync/a.txt", "a".toByteArray())
        f.remote.etags["sync/a.txt"] = "W/\"e1\""
        f.remote.addFile("sync/b.txt", "b".toByteArray())
        f.remote.addFile("sync/c.txt", "c".toByteArray())
        f.remote.etags["sync/c.txt"] = "bad"
        f.remote.addFile("sync/d.txt", "d".toByteArray())
        f.remote.etags["sync/d.txt"] = "\"e4\""

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(4, s.downloaded)
        assertEquals(1, s.messages.count { it == diagnostic })
        assertEquals(1, f.store.state.logs.single().message.split(diagnostic).size - 1)
        // A second run emits once for that run, never once per file.
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.messages.count { it == diagnostic })
        assertTrue(f.fs.children(root).none { (it.name ?: "").startsWith(".wds-trash-") })
    }

    @Test
    fun listingDiagnosticNoteRespectsCompatModeFlagsAndStrongEtags() {
        fun runCase(allowWeak: Boolean, propagateEdits: Boolean, propagateDeletions: Boolean, etag: String?): List<String> {
            val f = EngineFixture()
            f.tree()
            val rule = f.rule(
                mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync",
                propagateEdits = propagateEdits, propagateDeletions = propagateDeletions,
                allowWeakServerEtags = allowWeak,
            )
            f.setState(listOf(rule))
            f.remote.addFile("sync/a.txt", "a".toByteArray())
            if (etag != null) f.remote.etags["sync/a.txt"] = etag
            return sync(f.engine).messages
        }

        // Compat mode on: no diagnostic.
        assertTrue(runCase(allowWeak = true, propagateEdits = true, propagateDeletions = false, etag = "W/\"e1\"").none { it == diagnostic })
        // Propagation flags off: no diagnostic.
        assertTrue(runCase(allowWeak = false, propagateEdits = false, propagateDeletions = false, etag = "W/\"e1\"").none { it == diagnostic })
        assertTrue(runCase(allowWeak = false, propagateEdits = false, propagateDeletions = false, etag = null).none { it == diagnostic })
        // Deletion propagation alone triggers it.
        assertEquals(1, runCase(allowWeak = false, propagateEdits = false, propagateDeletions = true, etag = "W/\"e1\"").count { it == diagnostic })
        // All ETags strong: no diagnostic.
        assertTrue(runCase(allowWeak = false, propagateEdits = true, propagateDeletions = false, etag = "\"e1\"").none { it == diagnostic })
        // Missing ETag with propagation on: diagnostic.
        assertEquals(1, runCase(allowWeak = false, propagateEdits = true, propagateDeletions = false, etag = null).count { it == diagnostic })
    }

    // ---- cross-run resume remains strong-ETag only ---------------------------

    @Test
    fun weakModeDoesNotEnableCrossRunResumeForWeakEtags() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync",
            allowWeakServerEtags = true,
        )
        f.setState(listOf(rule))
        val content = "0123456789".toByteArray()
        f.remote.addFile("sync/a.bin", content)
        f.remote.etags["sync/a.bin"] = "W/\"e1\""
        var first = true
        f.remote.openGetRangeHandler = { _, _ ->
            if (first) {
                first = false
                RangeGetResult.Full(
                    scriptedResponseBody(content, deliverBytes = 5, error = IOException("reset")),
                )
            } else {
                throw HttpStatusException(503, "GET sync/a.bin: server unavailable or in maintenance mode (503)")
            }
        }

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(0, s.downloaded)
        assertTrue("no cross-run sidecar for weak ETag", f.fs.allNodes.none { (it.name ?: "").startsWith(".wds-resume-") })
        assertFalse("download temp cleaned", f.fs.allNodes.any { it.existsFlag && (it.name ?: "").startsWith(".wds-part-") })
        assertTrue(f.fs.children(root).isEmpty())
    }

    // ---- consolidated review fixes (B1/B2/B3) -------------------------------

    @Test
    fun definiteSizeOrMtimeMismatchBeatsWeakMalformedOrMatchingEtag() {
        data class Case(
            val name: String,
            val expectedEtag: String?,
            val stat: RemoteStat?,
            val allowWeak: Boolean,
        )
        val cases = listOf(
            Case("weak+missing-stat-etag+size", "W/\"e1\"", RemoteStat(7, 500L, null), true),
            Case("weak+missing-stat-etag+mtime", "W/\"e1\"", RemoteStat(6, 600L, null), true),
            Case("malformed+missing-stat-etag+size", "bad", RemoteStat(7, 500L, null), true),
            Case("malformed+missing-stat-etag+mtime", "bad", RemoteStat(6, 600L, null), true),
            Case("weak-match+size-default", "W/\"e1\"", RemoteStat(7, 500L, "W/\"e1\""), false),
            Case("weak-match+size-weak", "W/\"e1\"", RemoteStat(7, 500L, "W/\"e1\""), true),
            Case("weak-match+mtime-default", "W/\"e1\"", RemoteStat(6, 600L, "W/\"e1\""), false),
            Case("weak-match+mtime-weak", "W/\"e1\"", RemoteStat(6, 600L, "W/\"e1\""), true),
        )
        for (case in cases) {
            val f = EngineFixture()
            val root = f.tree()
            val rule = f.rule(
                mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
                allowWeakServerEtags = case.allowWeak,
            )
            val node = f.fs.addFile(root, "a.txt", "ABCDEF".toByteArray(), modified = 900L)
            f.remote.addFile("sync/a.txt", "abcdef".toByteArray(), modified = 500L)
            if (case.expectedEtag != null) f.remote.etags["sync/a.txt"] = case.expectedEtag
            f.setState(
                listOf(rule),
                listOf(
                    f.record(
                        rule, node, relativePath = "a.txt", syncedAt = f.now - day,
                        remoteSize = 6, localSize = 6, localModified = 500L,
                        remoteModified = 500L, remoteEtag = case.expectedEtag,
                        localHash = sha("ABCDEF"),
                    ),
                ),
            )
            f.remote.statOverrides["sync/a.txt"] = case.stat

            val s = sync(f.engine)
            assertEquals("case=${case.name} errors", 1, s.errors)
            assertEquals("case=${case.name} uploaded", 0, s.uploaded)
            assertTrue(
                "case=${case.name} changed message",
                s.messages.any {
                    it.contains("remote file changed since listing (replace upload)") &&
                        (it.contains("size mismatch") || it.contains("modification time mismatch"))
                },
            )
            assertTrue(
                "case=${case.name} must not use weak compat",
                s.messages.none { it.contains("weak-server compatibility used") },
            )
            assertTrue("case=${case.name}", f.remote.moveCalls.isEmpty())
            assertTrue("case=${case.name}", f.remote.putReplaceCalls.isEmpty())
            assertTrue("case=${case.name}", f.remote.files.keys.none { it.startsWith("sync/.wds-trash/") })
            assertArrayEquals("case=${case.name}", "abcdef".toByteArray(), f.remote.files["sync/a.txt"])
            assertArrayEquals("case=${case.name}", "ABCDEF".toByteArray(), node.content)
        }
    }

    @Test
    fun unconfirmableReasonsCoverStatExceptionUnknownSizeAndMissingMtime() {
        // Stat exception reason in default error and weak-mode note.
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
        )
        val node = f.fs.addFile(root, "a.txt", "ABCDEF".toByteArray(), modified = 900L)
        f.remote.addFile("sync/a.txt", "abcdef".toByteArray(), modified = 500L)
        f.remote.etags["sync/a.txt"] = "W/\"e1\""
        f.setState(
            listOf(rule),
            listOf(
                f.record(
                    rule, node, relativePath = "a.txt", syncedAt = f.now - day,
                    remoteSize = 6, localSize = 6, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "W/\"e1\"", localHash = sha("ABCDEF"),
                ),
            ),
        )
        f.remote.statErrors["sync/a.txt"] = IOException("stat boom")
        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertTrue(s.messages.any {
            it.contains("cannot confirm remote file unchanged before replace upload on sync/a.txt") &&
                it.contains("stat failed: stat boom") &&
                it.contains(capability) && it.contains(optionHint)
        })
        assertTrue(f.remote.moveCalls.isEmpty())

        val fw = EngineFixture()
        val rootW = fw.tree()
        val ruleW = fw.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
            allowWeakServerEtags = true,
        )
        val nodeW = fw.fs.addFile(rootW, "a.txt", "ABCDEF".toByteArray(), modified = 900L)
        fw.remote.addFile("sync/a.txt", "abcdef".toByteArray(), modified = 500L)
        fw.remote.etags["sync/a.txt"] = "W/\"e1\""
        fw.setState(
            listOf(ruleW),
            listOf(
                fw.record(
                    ruleW, nodeW, relativePath = "a.txt", syncedAt = fw.now - day,
                    remoteSize = 6, localSize = 6, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "W/\"e1\"", localHash = sha("ABCDEF"),
                ),
            ),
        )
        fw.remote.statErrors["sync/a.txt"] = IOException("stat boom")
        val sw = sync(fw.engine)
        assertEquals(0, sw.errors)
        assertEquals(1, sw.uploaded)
        assertTrue(sw.messages.any {
            it.contains("weak-server compatibility used for replace upload on sync/a.txt") &&
                it.contains("stat failed: stat boom")
        })

        // Unknown listing size (resolveConflicts passes the entry size).
        val u = keepLocalFixture(allowWeak = false)
        u.remote.listedSizes["sync/c.txt"] = -1L
        u.remote.statOverrides.remove("sync/c.txt")
        val uf = runBlocking {
            u.engine.resolveConflicts("r1", setOf("c.txt"), SyncEngine.ConflictChoice.KEEP_LOCAL)
        }
        assertTrue(uf.isFailure)
        assertTrue(uf.exceptionOrNull()!!.message!!.contains("listing has no usable size"))
        assertTrue(u.remote.moveCalls.isEmpty())

        // Stat size missing / missing mtime for blank expected ETag.
        for ((stat, reason) in listOf(
            RemoteStat(null, 500L, null) to "stat response has no usable size",
            RemoteStat(6L, null, null) to "stat response has no modification time",
            RemoteStat(6L, 0L, null) to "stat response has no modification time",
        )) {
            val g = replaceUploadFixture(allowWeak = false)
            g.remote.statOverrides["sync/a.txt"] = stat
            val sg = sync(g.engine)
            assertEquals("stat=$stat errors", 1, sg.errors)
            assertTrue("stat=$stat reason", sg.messages.any { it.contains(reason) })
            assertTrue("stat=$stat hint", sg.messages.any { it.contains(capability) && it.contains(optionHint) })
            assertTrue("stat=$stat no move", g.remote.moveCalls.isEmpty())
        }

        // Malformed expected ETag reason in default error and weak note.
        val m = EngineFixture()
        val rootM = m.tree()
        val ruleM = m.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
        )
        val nodeM = m.fs.addFile(rootM, "a.txt", "ABCDEF".toByteArray(), modified = 900L)
        m.remote.addFile("sync/a.txt", "abcdef".toByteArray(), modified = 500L)
        m.remote.etags["sync/a.txt"] = "bad"
        m.setState(
            listOf(ruleM),
            listOf(
                m.record(
                    ruleM, nodeM, relativePath = "a.txt", syncedAt = m.now - day,
                    remoteSize = 6, localSize = 6, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "bad", localHash = sha("ABCDEF"),
                ),
            ),
        )
        m.remote.statOverrides["sync/a.txt"] = RemoteStat(6, 500L, null)
        val sm = sync(m.engine)
        assertEquals(1, sm.errors)
        assertTrue(sm.messages.any { it.contains("(malformed expected ETag)") })
        assertTrue(sm.messages.any { it.contains(capability) && it.contains(optionHint) })
        assertTrue(m.remote.moveCalls.isEmpty())

        // Malformed stat ETag reason in weak-mode note.
        val st = EngineFixture()
        val rootSt = st.tree()
        val ruleSt = st.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateEdits = true,
            allowWeakServerEtags = true,
        )
        val nodeSt = st.fs.addFile(rootSt, "a.txt", "ABCDEF".toByteArray(), modified = 900L)
        st.remote.addFile("sync/a.txt", "abcdef".toByteArray(), modified = 500L)
        st.remote.etags["sync/a.txt"] = "W/\"e1\""
        st.setState(
            listOf(ruleSt),
            listOf(
                st.record(
                    ruleSt, nodeSt, relativePath = "a.txt", syncedAt = st.now - day,
                    remoteSize = 6, localSize = 6, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "W/\"e1\"", localHash = sha("ABCDEF"),
                ),
            ),
        )
        st.remote.statOverrides["sync/a.txt"] = RemoteStat(6, 500L, "bad")
        val sst = sync(st.engine)
        assertEquals(0, sst.errors)
        assertTrue(sst.messages.any {
            it.contains("weak-server compatibility used for replace upload on sync/a.txt") &&
                it.contains("stat response has malformed ETag")
        })

        // Null stat reason is explicit too.
        val n = replaceUploadFixture(allowWeak = true)
        n.remote.statOverrides["sync/a.txt"] = null
        val sn = sync(n.engine)
        assertEquals(0, sn.errors)
        assertTrue(sn.messages.any {
            it.contains("weak-server compatibility used for replace upload on sync/a.txt") &&
                it.contains("no Depth-0 stat response")
        })
    }

    @Test
    fun keepLocalChangedAbortsInWeakModeAndConflictResolutionSurfacesNotes() {
        // Changed (size mismatch) aborts even when the weak ETag matches.
        val c = EngineFixture()
        val rootC = c.tree()
        val ruleC = c.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", allowWeakServerEtags = true,
        )
        c.setState(listOf(ruleC))
        val nodeC = c.fs.addFile(rootC, "c.txt", "phone".toByteArray(), modified = 500L)
        c.remote.addFile("sync/c.txt", "server".toByteArray(), modified = 500L)
        c.remote.etags["sync/c.txt"] = "W/\"e1\""
        c.store.setSynced(
            listOf(
                c.record(
                    ruleC, nodeC, relativePath = "c.txt", syncedAt = c.now - day,
                    remoteSize = 6, localSize = 5, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "W/\"e1\"", localHash = sha("phone"),
                ),
            ),
        )
        c.remote.statOverrides["sync/c.txt"] = RemoteStat(7, 500L, "W/\"e1\"")
        val changed = runBlocking {
            c.engine.resolveConflicts("r1", setOf("c.txt"), SyncEngine.ConflictChoice.KEEP_LOCAL)
        }
        assertTrue(changed.isFailure)
        assertTrue(changed.exceptionOrNull()!!.message!!.contains("remote file changed since listing (conflict resolution)"))
        assertTrue(c.remote.moveCalls.isEmpty())
        assertArrayEquals("server".toByteArray(), c.remote.files["sync/c.txt"])
        assertEquals("c.txt", c.store.state.syncedFiles.single().relativePath)

        // Partial failure: successful weak-compat path note is returned in the
        // IOException and error log.
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", allowWeakServerEtags = true,
        )
        f.setState(listOf(rule))
        val local1 = f.fs.addFile(root, "c1.txt", "one".toByteArray(), modified = 500L)
        val local2 = f.fs.addFile(root, "c2.txt", "two".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c1.txt", "server one".toByteArray(), modified = 500L)
        f.remote.addFile("sync/c2.txt", "server two".toByteArray(), modified = 500L)
        f.store.setSynced(
            listOf(
                f.record(
                    rule, local1, relativePath = "c1.txt", syncedAt = f.now - day,
                    remoteSize = 10, localSize = 3, localModified = 500L,
                    remoteModified = 500L, remoteEtag = null, localHash = sha("one"),
                ),
                f.record(
                    rule, local2, relativePath = "c2.txt", syncedAt = f.now - day,
                    remoteSize = 10, localSize = 3, localModified = 500L,
                    remoteModified = 500L, remoteEtag = null, localHash = sha("two"),
                ),
            ),
        )
        f.remote.statOverrides["sync/c1.txt"] = null
        f.remote.failMove = { from, _ ->
            if (from == "sync/c2.txt") IOException("MOVE c2 failed") else null
        }
        val failed = runBlocking {
            f.engine.resolveConflicts("r1", setOf("c1.txt", "c2.txt"), SyncEngine.ConflictChoice.KEEP_LOCAL)
        }
        assertTrue(failed.isFailure)
        val msg = failed.exceptionOrNull()!!.message!!
        assertTrue(msg.contains("MOVE c2 failed"))
        assertTrue(msg.contains("weak-server compatibility used for conflict resolution on sync/c1.txt"))
        assertTrue(msg.contains("no Depth-0 stat response"))
        val log = f.store.state.logs.single()
        assertEquals(com.webdavsync.data.LogOutcome.ERROR, log.outcome)
        assertTrue(log.message.contains("MOVE c2 failed"))
        assertTrue(log.message.contains("weak-server compatibility used for conflict resolution on sync/c1.txt"))
        assertNull(f.remote.files["sync/c1.txt"])
        assertArrayEquals("server two".toByteArray(), f.remote.files["sync/c2.txt"])
        assertEquals("c2.txt", f.store.state.syncedFiles.single().relativePath)

        // Listing diagnostic note is surfaced by resolveConflicts (error log and
        // returned failure message) when propagation is on and compat is off.
        val d = EngineFixture()
        val rootD = d.tree()
        val ruleD = d.rule(
            mode = SyncMode.TWO_WAY, remotePath = "sync", propagateDeletions = true, allowMassDeletes = true,
        )
        d.setState(listOf(ruleD))
        val localD = d.fs.addFile(rootD, "cd.txt", "phone".toByteArray(), modified = 500L)
        d.remote.addFile("sync/cd.txt", "server".toByteArray(), modified = 500L)
        d.remote.etags["sync/cd.txt"] = "W/\"e1\""
        d.store.setSynced(
            listOf(
                d.record(
                    ruleD, localD, relativePath = "cd.txt", syncedAt = d.now - day,
                    remoteSize = 6, localSize = 5, localModified = 500L,
                    remoteModified = 500L, remoteEtag = "W/\"e1\"", localHash = sha("phone"),
                ),
            ),
        )
        d.remote.failMove = { _, _ -> IOException("MOVE cd failed") }
        val df = runBlocking {
            d.engine.resolveConflicts("r1", setOf("cd.txt"), SyncEngine.ConflictChoice.KEEP_LOCAL)
        }
        assertTrue(df.isFailure)
        val dMsg = df.exceptionOrNull()!!.message!!
        assertTrue(dMsg.contains(diagnostic))
        val dLog = d.store.state.logs.single()
        assertTrue(dLog.message.contains(diagnostic))
    }

    @Test
    fun listingDiagnosticSkipsHiddenEncryptedAndEmptyListings() {
        // Hidden file excluded: no files in listing -> no diagnostic.
        val h = EngineFixture()
        h.tree()
        val ruleH = h.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", propagateEdits = true,
        )
        h.setState(listOf(ruleH))
        h.remote.addFile("sync/.hidden", "h".toByteArray())
        h.remote.etags["sync/.hidden"] = "W/\"e1\""
        h.remote.addFile("sync/ok.txt", "ok".toByteArray())
        h.remote.etags["sync/ok.txt"] = "\"e1\""
        val sh = sync(h.engine)
        assertEquals(0, sh.errors)
        assertEquals(1, sh.downloaded)
        assertTrue("hidden weak ETag must not trigger diagnostic", sh.messages.none { it == diagnostic })

        // Hidden file included: diagnostic appears once.
        val hi = EngineFixture()
        hi.tree()
        val ruleHi = hi.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync",
            propagateEdits = true, includeHidden = true,
        )
        hi.setState(listOf(ruleHi))
        hi.remote.addFile("sync/.hidden", "h".toByteArray())
        hi.remote.etags["sync/.hidden"] = "W/\"e1\""
        val shi = sync(hi.engine)
        assertEquals(0, shi.errors)
        assertEquals(1, shi.downloaded)
        assertEquals(1, shi.messages.count { it == diagnostic })

        // Encrypted rule ignores plaintext remote file -> no diagnostic.
        val e = EngineFixture()
        e.tree()
        val ruleE = e.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", propagateEdits = true,
            encryption = true, passphrase = "correct horse battery staple",
        )
        e.setState(listOf(ruleE))
        e.remote.addFile("sync/a.txt", "plaintext".toByteArray())
        e.remote.etags["sync/a.txt"] = "W/\"e1\""
        val se = sync(e.engine)
        assertEquals(0, se.errors)
        assertEquals(0, se.downloaded)
        assertTrue(se.messages.none { it == diagnostic })

        // Empty remote listing -> no diagnostic.
        val empty = EngineFixture()
        empty.tree()
        val ruleEmpty = empty.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "sync", propagateEdits = true,
        )
        empty.setState(listOf(ruleEmpty))
        val sEmpty = sync(empty.engine)
        assertEquals(0, sEmpty.errors)
        assertTrue(sEmpty.messages.none { it == diagnostic })
    }
}
