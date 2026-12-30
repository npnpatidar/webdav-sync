package com.webdavsync

import com.webdavsync.crypto.FileCrypto
import com.webdavsync.data.LogOutcome
import com.webdavsync.data.SyncMode
import com.webdavsync.sync.EncryptedNames
import com.webdavsync.sync.HeadResult
import com.webdavsync.sync.RangeGetResult
import com.webdavsync.sync.SyncEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * End-to-end tests for opt-in WDS4 size padding and encrypted folder names
 * (HANDOFF §10.4): upload/download/listing, legacy compatibility, collisions,
 * destructive-operation paths and range resume under encoded directories.
 */
class EncryptedFoldersAndPaddingTest {

    private val pass = "correct horse battery staple"
    private val day = 24L * 60 * 60 * 1000

    private fun sync(engine: SyncEngine) = runBlocking { engine.runAll() }

    private fun encryptBytes(plain: ByteArray, passphrase: String, format: String): ByteArray {
        val out = ByteArrayOutputStream()
        when (format) {
            "WDS2" -> FileCrypto.encryptLegacyV2(ByteArrayInputStream(plain), out, passphrase)
            "WDS4" -> FileCrypto.encryptPadded(
                ByteArrayInputStream(plain), out, passphrase, plain.size.toLong(),
            )
            else -> FileCrypto.encrypt(ByteArrayInputStream(plain), out, passphrase)
        }
        return out.toByteArray()
    }

    private fun decryptBytes(cipher: ByteArray, passphrase: String): ByteArray {
        val out = ByteArrayOutputStream()
        FileCrypto.decrypt(ByteArrayInputStream(cipher), out, passphrase)
        return out.toByteArray()
    }

    private fun containsSubsequence(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty()) return true
        if (needle.size > haystack.size) return false
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }

    private fun stamp(ms: Long): String =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.US)
            .withZone(ZoneOffset.UTC)
            .format(Instant.ofEpochMilli(ms))

    private fun noTemps(f: EngineFixture): Boolean =
        f.fs.allNodes.none { it.existsFlag && (it.name ?: "").startsWith(".wds-part-") }

    // ---- padded encrypted sizes ---------------------------------------------

    @Test
    fun paddedUploadsUseWds4BucketsAndDownloadOnAnotherDevice() {
        val sizes = listOf(0, 1, 4095, 4096, 4097, 65536, 200000)
        val marker = "SECRET-MARKER".toByteArray()
        val a = EngineFixture()
        val rootA = a.tree()
        val ruleA = a.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault",
            encryption = true, padEncryptedSizes = true, passphrase = pass,
        )
        a.setState(listOf(ruleA))
        val contents = LinkedHashMap<String, ByteArray>()
        for (n in sizes) {
            val content = ByteArray(n) { 0x5A }
            if (content.size >= marker.size) marker.copyInto(content)
            val name = "f$n.bin"
            contents[name] = content
            a.fs.addFile(rootA, name, content, modified = 500L)
        }

        val sA = sync(a.engine)
        assertEquals(sizes.size, sA.uploaded)
        assertEquals(0, sA.errors)
        for ((name, content) in contents) {
            val key = "vault/$name.enc"
            val cipher = a.remote.files.getValue(key)
            assertEquals(
                "padded ciphertext size for ${content.size} bytes",
                FileCrypto.encryptedSizePadded(content.size.toLong()),
                cipher.size.toLong(),
            )
            assertEquals("WDS4", String(cipher.copyOfRange(0, 4), Charsets.US_ASCII))
            assertFalse("ciphertext must not equal plaintext", cipher.contentEquals(content))
            assertFalse("plaintext marker must not leak", containsSubsequence(cipher, marker))
            assertArrayEquals(content, decryptBytes(cipher, pass))
        }
        // Deterministic buckets: 1 and 4096 share the same on-wire size.
        assertEquals(
            FileCrypto.encryptedSizePadded(1),
            FileCrypto.encryptedSizePadded(4096),
        )

        // Device B downloads and decrypts every padded file exactly.
        val b = EngineFixture(remote = a.remote)
        b.tree("primary:DeviceB")
        val ruleB = b.rule(
            id = "rB", treeId = "primary:DeviceB", mode = SyncMode.DOWNLOAD_ONLY,
            remotePath = "vault", encryption = true, padEncryptedSizes = true, passphrase = pass,
        )
        b.setState(listOf(ruleB))
        val sB = sync(b.engine)
        assertEquals(sizes.size, sB.downloaded)
        assertEquals(0, sB.errors)
        for ((name, content) in contents) {
            val node = b.fs.allNodes.single { it.name == name && it.isFile && it.exists() }
            assertArrayEquals(content, node.content)
        }
    }

    @Test
    fun paddedRuleAcceptsLegacyWds3AndWds2RemotesWithoutConflict() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "vault",
            encryption = true, padEncryptedSizes = true, passphrase = pass,
        )
        f.setState(listOf(rule))
        val plain3 = "legacy three format".toByteArray()
        val plain2 = "legacy two format!!".toByteArray()
        f.fs.addFile(root, "three.txt", plain3, modified = 500L)
        f.fs.addFile(root, "two.txt", plain2, modified = 500L)
        val wds3 = encryptBytes(plain3, pass, "WDS3")
        val wds2 = encryptBytes(plain2, pass, "WDS2")
        f.remote.addFile("vault/three.txt.enc", wds3)
        f.remote.addFile("vault/two.txt.enc", wds2)

        val s = sync(f.engine)
        assertEquals(0, s.conflicts)
        assertEquals(0, s.uploaded)
        assertEquals(0, s.downloaded)
        assertEquals(0, s.errors)
        assertArrayEquals(wds3, f.remote.files["vault/three.txt.enc"])
        assertArrayEquals(wds2, f.remote.files["vault/two.txt.enc"])
        assertTrue(f.remote.putReplaceCalls.isEmpty())
    }

    @Test
    fun padOffRejectsWds4RemoteAsConflict() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "vault",
            encryption = true, padEncryptedSizes = false, passphrase = pass,
        )
        f.setState(listOf(rule))
        val plain = "same plaintext body".toByteArray()
        f.fs.addFile(root, "a.txt", plain, modified = 500L)
        val wds4 = encryptBytes(plain, pass, "WDS4")
        f.remote.addFile("vault/a.txt.enc", wds4)

        val s = sync(f.engine)
        assertEquals(1, s.conflicts)
        assertEquals(0, s.uploaded)
        assertEquals(0, s.downloaded)
        assertEquals(0, s.errors)
        assertArrayEquals(wds4, f.remote.files["vault/a.txt.enc"])
        assertArrayEquals(plain, f.fs.allNodes.single { it.name == "a.txt" && it.isFile }.content)
        val log = f.store.state.logs.single()
        assertEquals(LogOutcome.CONFLICTS, log.outcome)
        assertEquals("a.txt", log.conflicts.single().relativePath)
        assertEquals(plain.size.toLong(), log.conflicts.single().localSize)
        assertEquals(wds4.size.toLong(), log.conflicts.single().remoteSize)
    }

    @Test
    fun editReplaceConvertsLegacyWds3ToWds4() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "vault",
            encryption = true, padEncryptedSizes = true, propagateEdits = true,
            passphrase = pass,
        )
        val node = f.fs.addFile(root, "a.txt", "abcdef".toByteArray(), modified = 500L)
        val oldCipher = encryptBytes("abcdef".toByteArray(), pass, "WDS3")
        f.remote.addFile("vault/a.txt.enc", oldCipher)
        f.remote.etags["vault/a.txt.enc"] = "\"etag-1\""
        val rec = f.record(
            rule, node, syncedAt = f.now - day,
            remoteSize = oldCipher.size.toLong(), localSize = 6, localModified = 500L,
        )
        f.setState(listOf(rule), listOf(rec))

        // First run: legacy WDS3 matches the expected legacy sizes; no-op.
        val s1 = sync(f.engine)
        assertEquals(0, s1.conflicts)
        assertEquals(0, s1.uploaded)
        assertEquals(0, s1.errors)
        assertArrayEquals(oldCipher, f.remote.files["vault/a.txt.enc"])

        // Local edit propagates with If-Match and writes WDS4 to the same path.
        node.content = "ABCDEF".toByteArray()
        node.modified = 900L
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.uploaded)
        assertEquals("vault/a.txt.enc" to "\"etag-1\"", f.remote.putReplaceCalls.single())
        val newCipher = f.remote.files.getValue("vault/a.txt.enc")
        assertEquals("WDS4", String(newCipher.copyOfRange(0, 4), Charsets.US_ASCII))
        assertEquals(FileCrypto.encryptedSizePadded(6), newCipher.size.toLong())
        assertArrayEquals("ABCDEF".toByteArray(), decryptBytes(newCipher, pass))
        assertEquals(1, f.remote.files.size)
    }

    @Test
    fun unknownLocalSizeFallsBackToWds3AndLaterKnownSizeAcceptsLegacy() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault",
            encryption = true, padEncryptedSizes = true, passphrase = pass,
        )
        f.setState(listOf(rule))
        val content = "unknown size body".toByteArray()
        val node = f.fs.addFile(root, "a.txt", content, modified = 500L)
        node.sizeUnknown = true

        val s1 = sync(f.engine)
        assertEquals(1, s1.uploaded)
        assertEquals(0, s1.errors)
        val cipher = f.remote.files.getValue("vault/a.txt.enc")
        assertEquals("WDS3", String(cipher.copyOfRange(0, 4), Charsets.US_ASCII))
        assertEquals(FileCrypto.encryptedSize(content.size.toLong()), cipher.size.toLong())
        assertArrayEquals(content, decryptBytes(cipher, pass))
        assertEquals(-1L, f.store.state.syncedFiles.single().localSize)

        // Once the size is known the legacy WDS3 upload is accepted: no conflict/reupload.
        node.sizeUnknown = false
        val s2 = sync(f.engine)
        assertEquals(0, s2.conflicts)
        assertEquals(0, s2.uploaded)
        assertEquals(0, s2.errors)
        assertArrayEquals(cipher, f.remote.files["vault/a.txt.enc"])
    }

    @Test
    fun paddedUploadHeadSizeMismatchFailsWithoutRecord() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault",
            encryption = true, padEncryptedSizes = true, passphrase = pass,
        )
        f.setState(listOf(rule))
        f.fs.addFile(root, "a.txt", "sized".toByteArray(), modified = 500L)
        f.remote.headOverrides["vault/a.txt.enc"] = HeadResult.Size(123L)

        val s = sync(f.engine)
        assertEquals(0, s.uploaded)
        assertEquals(1, s.errors)
        assertTrue(f.store.state.syncedFiles.isEmpty())
        val log = f.store.state.logs.single()
        assertEquals(LogOutcome.ERROR, log.outcome)
        assertTrue(log.message.contains("upload verification failed"))
        assertNotNull("remote object is deliberately kept", f.remote.files["vault/a.txt.enc"])
    }

    // ---- encrypted folder names ---------------------------------------------

    @Test
    fun encryptedFolderCrossDeviceRoundTripWithPaddedEncryptedFiles() {
        val plain = "top secret nested".toByteArray()
        val a = EngineFixture()
        val rootA = a.tree()
        val docs = a.fs.addDir(rootA, "docs")
        val year = a.fs.addDir(docs, "2026")
        a.fs.addFile(year, "note.txt", plain, modified = 500L)
        val ruleA = a.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault",
            encryption = true, encryptFilenames = true, encryptFolderNames = true,
            padEncryptedSizes = true, passphrase = pass,
        )
        a.setState(listOf(ruleA))

        val sA = sync(a.engine)
        assertEquals(1, sA.uploaded)
        assertEquals(0, sA.errors)
        val key = a.remote.files.keys.single()
        val segs = key.split('/')
        assertEquals(4, segs.size)
        assertEquals("vault", segs[0])
        assertTrue(segs[1].startsWith("wdsd1-"))
        assertEquals("docs", decodeFolderSegment(segs[1], pass))
        assertTrue(segs[2].startsWith("wdsd1-"))
        assertEquals("2026", decodeFolderSegment(segs[2], pass))
        assertTrue(segs[3].startsWith("wds1-"))
        assertTrue(segs[3].endsWith(".enc"))
        for (plaintext in listOf("docs", "2026", "note")) {
            assertFalse("plaintext segment '$plaintext' leaked in $key", key.contains(plaintext))
        }
        val cipher = a.remote.files.getValue(key)
        assertEquals(FileCrypto.encryptedSizePadded(plain.size.toLong()), cipher.size.toLong())
        assertEquals("WDS4", String(cipher.copyOfRange(0, 4), Charsets.US_ASCII))
        assertArrayEquals(plain, decryptBytes(cipher, pass))
        // Root stays plaintext and is ensured before the encoded nested folder.
        assertEquals("vault", a.remote.ensuredCalls.first())
        assertTrue(
            "encoded folder must be ensured after the plaintext root",
            "vault/${segs[1]}/${segs[2]}" in a.remote.ensuredCalls,
        )

        // A later upload into the same logical folder reuses the same token dirs.
        a.fs.addFile(year, "second.txt", "second".toByteArray(), modified = 600L)
        val sA2 = sync(a.engine)
        assertEquals(1, sA2.uploaded)
        assertEquals(0, sA2.errors)
        assertEquals(2, a.remote.files.size)
        val dirPrefix = "vault/${segs[1]}/${segs[2]}/"
        assertTrue(
            "second upload must reuse the existing token folders: ${a.remote.files.keys}",
            a.remote.files.keys.all { it.startsWith(dirPrefix) },
        )

        // Device B sees and restores the exact logical tree and contents.
        val b = EngineFixture(remote = a.remote)
        b.tree("primary:DeviceB")
        val ruleB = b.rule(
            id = "rB", treeId = "primary:DeviceB", mode = SyncMode.DOWNLOAD_ONLY,
            remotePath = "vault", encryption = true, encryptFilenames = true,
            encryptFolderNames = true, padEncryptedSizes = true, passphrase = pass,
        )
        b.setState(listOf(ruleB))
        val sB = sync(b.engine)
        assertEquals(2, sB.downloaded)
        assertEquals(0, sB.errors)
        val localDocs = b.fs.allNodes.single { it.name == "docs" && it.isDirectory && it.exists() }
        val localYear = b.fs.allNodes.single { it.name == "2026" && it.isDirectory && it.exists() }
        assertTrue(localYear.parent === localDocs)
        assertArrayEquals(plain, b.fs.allNodes.single { it.name == "note.txt" && it.isFile }.content)
        assertArrayEquals(
            "second".toByteArray(),
            b.fs.allNodes.single { it.name == "second.txt" && it.isFile }.content,
        )
        assertTrue(b.fs.allNodes.none { (it.name ?: "").startsWith("wdsd1-") || (it.name ?: "").startsWith("wds1-") })
    }

    @Test
    fun legacyPlaintextFoldersAreReadableAndReusedWhileNewFoldersGetTokens() {
        val f = EngineFixture()
        val root = f.tree()
        val docs = f.fs.addDir(root, "docs")
        f.fs.addFile(docs, "old.txt", "old".toByteArray(), modified = 500L)
        f.fs.addFile(docs, "new.txt", "new".toByteArray(), modified = 500L)
        val projects = f.fs.addDir(root, "projects")
        f.fs.addFile(projects, "spec.txt", "spec".toByteArray(), modified = 500L)
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault",
            encryption = true, encryptFilenames = true, encryptFolderNames = true,
            passphrase = pass,
        )
        f.setState(listOf(rule))
        // Legacy plaintext folder with a legacy plaintext-named .enc file.
        f.remote.addFile("vault/docs/old.txt.enc", encryptBytes("old".toByteArray(), pass, "WDS3"))

        val s = sync(f.engine)
        assertEquals(2, s.uploaded)
        assertEquals(0, s.errors)
        assertArrayEquals("old".toByteArray(), decryptBytes(f.remote.files.getValue("vault/docs/old.txt.enc"), pass))
        val keys = f.remote.files.keys
        // The new file in docs goes into the existing plaintext docs folder.
        val newDocKey = keys.single { key ->
            key.startsWith("vault/docs/") &&
                EncryptedNames.decryptFileName(key.substringAfterLast('/').removeSuffix(".enc"), testFileKey(pass)) == "new.txt"
        }
        assertArrayEquals("new".toByteArray(), decryptBytes(f.remote.files.getValue(newDocKey), pass))
        // New logical folder projects is tokenized; no plaintext projects segment.
        val projectKey = keys.single { key -> key.contains("projects").not() && key != "vault/docs/old.txt.enc" && key != newDocKey }
        val pSegs = projectKey.split('/')
        assertEquals("vault", pSegs[0])
        assertTrue(pSegs[1].startsWith("wdsd1-"))
        assertEquals("projects", decodeFolderSegment(pSegs[1], pass))
        assertTrue(pSegs[2].startsWith("wds1-") && pSegs[2].endsWith(".enc"))
        assertEquals(
            "spec.txt",
            EncryptedNames.decryptFileName(pSegs[2].removeSuffix(".enc"), testFileKey(pass)),
        )
        assertArrayEquals("spec".toByteArray(), decryptBytes(f.remote.files.getValue(projectKey), pass))
        // No newly created token folder decodes to docs (legacy was reused).
        val tokenDirs = keys.map { it.split('/')[1] }.filter { it.startsWith("wdsd1-") }.toSet()
        assertTrue(tokenDirs.none { decodeFolderSegment(it, pass) == "docs" })

        // Device B reads the mixed tree (legacy docs + token projects).
        val b = EngineFixture(remote = f.remote)
        b.tree("primary:DeviceB")
        val ruleB = b.rule(
            id = "rB", treeId = "primary:DeviceB", mode = SyncMode.DOWNLOAD_ONLY,
            remotePath = "vault", encryption = true, encryptFilenames = true,
            encryptFolderNames = true, passphrase = pass,
        )
        b.setState(listOf(ruleB))
        val sB = sync(b.engine)
        assertEquals(3, sB.downloaded)
        assertEquals(0, sB.errors)
        assertArrayEquals("old".toByteArray(), b.fs.allNodes.single { it.name == "old.txt" && it.isFile }.content)
        assertArrayEquals("new".toByteArray(), b.fs.allNodes.single { it.name == "new.txt" && it.isFile }.content)
        assertArrayEquals("spec".toByteArray(), b.fs.allNodes.single { it.name == "spec.txt" && it.isFile }.content)
        assertTrue(b.fs.allNodes.none { (it.name ?: "").startsWith("wdsd1-") })
    }

    @Test
    fun folderEncryptionWithoutEncryptedFilenamesUsesPlainEncFilesUnderTokenDirs() {
        val f = EngineFixture()
        val root = f.tree()
        val docs = f.fs.addDir(root, "docs")
        f.fs.addFile(docs, "note.txt", "note body".toByteArray(), modified = 500L)
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault",
            encryption = true, encryptFilenames = false, encryptFolderNames = true,
            passphrase = pass,
        )
        f.setState(listOf(rule))

        val s = sync(f.engine)
        assertEquals(1, s.uploaded)
        assertEquals(0, s.errors)
        val key = f.remote.files.keys.single()
        val segs = key.split('/')
        assertEquals(3, segs.size)
        assertEquals("vault", segs[0])
        assertTrue(segs[1].startsWith("wdsd1-"))
        assertEquals("docs", decodeFolderSegment(segs[1], pass))
        assertEquals("note.txt.enc", segs[2])
        assertFalse(key.contains("docs"))
        assertArrayEquals("note body".toByteArray(), decryptBytes(f.remote.files.getValue(key), pass))
    }

    @Test
    fun folderFlagOffKeepsFoldersPlaintext() {
        val f = EngineFixture()
        val root = f.tree()
        val docs = f.fs.addDir(root, "docs")
        f.fs.addFile(docs, "note.txt", "note body".toByteArray(), modified = 500L)
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault",
            encryption = true, encryptFilenames = true, encryptFolderNames = false,
            passphrase = pass,
        )
        f.setState(listOf(rule))

        val s = sync(f.engine)
        assertEquals(1, s.uploaded)
        assertEquals(0, s.errors)
        val key = f.remote.files.keys.single()
        val segs = key.split('/')
        assertEquals("vault", segs[0])
        assertEquals("docs", segs[1])
        assertTrue(segs[2].startsWith("wds1-") && segs[2].endsWith(".enc"))
        assertEquals(
            "note.txt",
            EncryptedNames.decryptFileName(segs[2].removeSuffix(".enc"), testFileKey(pass)),
        )
        assertTrue(f.remote.files.keys.none { it.contains("wdsd1-") })
        assertArrayEquals("note body".toByteArray(), decryptBytes(f.remote.files.getValue(key), pass))
    }

    @Test
    fun disablingFolderFlagExposesTokenFoldersAsLiteralNames() {
        val key = testFolderKey(pass)
        val token = EncryptedNames.encryptFolderName("docs", key)
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault",
            encryption = true, encryptFilenames = true, encryptFolderNames = false,
            passphrase = pass,
        )
        f.setState(listOf(rule))
        f.remote.addFile("vault/$token/note.txt.enc", encryptBytes("literal".toByteArray(), pass, "WDS3"))

        val s = sync(f.engine)
        assertEquals(1, s.downloaded)
        assertEquals(0, s.errors)
        val literalDir = f.fs.allNodes.single { it.isDirectory && it.name == token }
        val file = f.fs.allNodes.single { it.isFile && it.name == "note.txt" }
        assertTrue(file.parent === literalDir)
        assertArrayEquals("literal".toByteArray(), file.content)
        assertTrue(f.fs.allNodes.none { it.name == "docs" })
    }

    @Test
    fun hiddenFilesAndFoldersInsideTokenTreeRespectIncludeHiddenAndReservedNames() {
        val dirTok = EncryptedNames.encryptFolderName("docs", testFolderKey(pass))
        val hiddenDirTok = EncryptedNames.encryptFolderName(".secretdir", testFolderKey(pass))
        fun enc(plain: String) = encryptBytes(plain.toByteArray(), pass, "WDS3")

        fun buildRemote(): FakeRemote = FakeRemote().apply {
            addFile("vault/$dirTok/.hidden.txt.enc", enc("hidden"))
            addFile("vault/$dirTok/visible.txt.enc", enc("visible"))
            addFile("vault/$hiddenDirTok/inside.txt.enc", enc("inside"))
            addFile("vault/$dirTok/.wds-old-x.enc", enc("old"))
            addFile("vault/$dirTok/.wds-part-x.enc", enc("part"))
            addFile("vault/$dirTok/.wds-trash-x.enc", enc("trash"))
            // Raw .wds-trash is skipped before decoding: the invalid token
            // folder inside it must never be decoded or traversed.
            addFile("vault/.wds-trash/wdsd1-not-a-token/old.bin.enc", enc("trashbody"))
        }

        val hiddenOff = EngineFixture(remote = buildRemote())
        hiddenOff.tree()
        val ruleOff = hiddenOff.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault",
            encryption = true, encryptFolderNames = true, passphrase = pass,
        )
        hiddenOff.setState(listOf(ruleOff))
        val sOff = sync(hiddenOff.engine)
        assertEquals(1, sOff.downloaded)
        assertEquals(0, sOff.errors)
        assertEquals(setOf("visible.txt"), hiddenOff.fs.allNodes.filter { it.isFile && it.exists() }.mapNotNull { it.name }.toSet())
        assertTrue(hiddenOff.remote.listCalls.none { it.contains(".wds-trash") })

        val hiddenOn = EngineFixture(remote = buildRemote())
        hiddenOn.tree()
        val ruleOn = hiddenOn.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault",
            encryption = true, encryptFolderNames = true, includeHidden = true,
            passphrase = pass,
        )
        hiddenOn.setState(listOf(ruleOn))
        val sOn = sync(hiddenOn.engine)
        assertEquals(3, sOn.downloaded)
        assertEquals(0, sOn.errors)
        val names = hiddenOn.fs.allNodes.filter { it.isFile && it.exists() }.mapNotNull { it.name }.toSet()
        assertEquals(setOf("visible.txt", ".hidden.txt", "inside.txt"), names)
        assertTrue("hidden token dir is decoded only when includeHidden is on", hiddenOn.fs.allNodes.any { it.name == ".secretdir" })
        assertTrue(hiddenOn.fs.allNodes.none { it.existsFlag && (it.name ?: "").startsWith(".wds-") })
        assertTrue("raw .wds-trash must never be listed/traversed", hiddenOn.remote.listCalls.none { it.contains(".wds-trash") })
        assertTrue(hiddenOn.fs.allNodes.none { it.existsFlag && (it.name ?: "").contains("wdsd1-") })
    }

    @Test
    fun folderTokenTooLongFailsBeforeAnyNetworkMutation() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault",
            encryption = true, encryptFolderNames = true, passphrase = pass,
        )
        f.setState(listOf(rule))
        val longName = "d".repeat(200)
        val dir = f.fs.addDir(root, longName)
        f.fs.addFile(dir, "note.txt", "secret".toByteArray(), modified = 500L)

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(0, s.uploaded)
        val log = f.store.state.logs.single()
        assertTrue("error must mention the too-long folder name: ${log.message}", log.message.contains("too long"))
        assertFalse("error/log must not leak the plaintext folder name", log.message.contains(longName))
        assertEquals("only read-only listing/root ensure before failing", listOf("vault"), f.remote.listCalls)
        assertEquals("root ensure only; the too-long folder is never MKCOL'd", listOf("vault"), f.remote.ensuredCalls)
        assertTrue(f.remote.files.isEmpty())
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue(f.remote.files.keys.none { it.contains(longName) })
        assertTrue(f.remote.ensuredCalls.none { it.contains(longName) || it.contains("wdsd1-") })
    }

    @Test
    fun downloadOnlyIgnoresUnrelatedLongLocalFolder() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault",
            encryption = true, encryptFolderNames = true, passphrase = pass,
        )
        f.setState(listOf(rule))
        val longName = "d".repeat(200)
        val longDir = f.fs.addDir(root, longName)
        f.fs.addFile(longDir, "visible.txt", "local-only".toByteArray(), modified = 500L)
        f.remote.addFile("vault/note.txt.enc", encryptBytes("remote".toByteArray(), pass, "WDS3"))

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.downloaded)
        assertArrayEquals(
            "remote".toByteArray(),
            f.fs.allNodes.single { it.name == "note.txt" && it.isFile && it.exists() }.content,
        )
    }

    @Test
    fun twoWayExtensionExcludedLongFolderDoesNotFailRun() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "vault",
            encryption = true, encryptFolderNames = true, include = listOf("jpg"),
            passphrase = pass,
        )
        f.setState(listOf(rule))
        val longName = "e".repeat(200)
        val longDir = f.fs.addDir(root, longName)
        f.fs.addFile(longDir, "excluded.txt", "skip".toByteArray(), modified = 500L)
        f.fs.addFile(root, "photo.jpg", "image".toByteArray(), modified = 500L)

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.uploaded)
        assertTrue(f.remote.files.keys.single().startsWith("vault/"))
        assertFalse(f.remote.files.keys.any { it.contains(longName) })
        assertEquals(LogOutcome.SUCCESS, f.store.state.logs.single().outcome)
    }

    @Test
    fun legacyLongPlaintextRemoteFolderIsReusedForNewUploads() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault",
            encryption = true, encryptFolderNames = true, passphrase = pass,
        )
        f.setState(listOf(rule))
        val longName = "f".repeat(200)
        val longDir = f.fs.addDir(root, longName)
        f.fs.addFile(longDir, "new.txt", "new content".toByteArray(), modified = 500L)
        f.remote.addFile("vault/$longName/other.txt.enc", encryptBytes("other".toByteArray(), pass, "WDS3"))

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(1, s.uploaded)
        val uploadedKey = f.remote.files.keys.single { it.endsWith("new.txt.enc") }
        assertEquals("vault/$longName/new.txt.enc", uploadedKey)
        assertTrue(f.remote.files.keys.none { it.split('/').drop(1).any { seg -> seg.startsWith("wdsd1-") } })
    }

    @Test
    fun wrongPassphraseCannotDecryptFolderTokenAndNeverUploadsPlaintextFallback() {
        val a = EngineFixture()
        val rootA = a.tree()
        val docsA = a.fs.addDir(rootA, "docs")
        a.fs.addFile(docsA, "note.txt", "secret".toByteArray(), modified = 500L)
        val ruleA = a.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault",
            encryption = true, encryptFolderNames = true, passphrase = pass,
        )
        a.setState(listOf(ruleA))
        assertEquals(1, sync(a.engine).uploaded)
        val key = a.remote.files.keys.single()
        val original = a.remote.files.getValue(key).copyOf()
        assertTrue(key.split('/')[1].startsWith("wdsd1-"))

        val wrongPass = "wrong passphrase here"
        val b = EngineFixture(remote = a.remote)
        val rootB = b.tree("primary:DeviceB")
        val docsB = b.fs.addDir(rootB, "docs")
        b.fs.addFile(docsB, "note.txt", "phone edit".toByteArray(), modified = 500L)
        val ruleB = b.rule(
            id = "rB", treeId = "primary:DeviceB", mode = SyncMode.TWO_WAY,
            remotePath = "vault", encryption = true, encryptFolderNames = true,
            passphrase = wrongPass,
        )
        b.setState(listOf(ruleB))

        val s = sync(b.engine)
        assertEquals(1, s.errors)
        assertEquals(0, s.uploaded)
        assertEquals(0, s.downloaded)
        val msg = b.store.state.logs.single().message
        assertTrue("must report folder decryption failure: $msg", msg.contains("cannot decrypt encrypted folder name"))
        assertTrue("must mention the passphrase: $msg", msg.contains("passphrase"))
        // Remote tree unchanged: no plaintext fallback upload/duplicate.
        assertEquals(setOf(key), a.remote.files.keys)
        assertArrayEquals(original, a.remote.files.getValue(key))
    }

    @Test
    fun invalidFolderTokenIsRejectedNotTreatedAsPlaintext() {
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault",
            encryption = true, encryptFolderNames = true, passphrase = pass,
        )
        f.setState(listOf(rule))
        f.remote.addFile(
            "vault/wdsd1-not-a-valid-token/note.txt.enc",
            encryptBytes("body".toByteArray(), pass, "WDS3"),
        )

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(0, s.downloaded)
        val msg = f.store.state.logs.single().message
        assertTrue(msg.contains("cannot decrypt encrypted folder name"))
        assertTrue(msg.contains("passphrase"))
        assertTrue(f.fs.allNodes.none { it.isFile && it.exists() })
    }

    @Test
    fun duplicateLogicalFolderFailsListingClearly() {
        val token = EncryptedNames.encryptFolderName("docs", testFolderKey(pass))
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault",
            encryption = true, encryptFolderNames = true, passphrase = pass,
        )
        f.setState(listOf(rule))
        f.remote.addFile("vault/docs/a.txt.enc", encryptBytes("one".toByteArray(), pass, "WDS3"))
        f.remote.addFile("vault/$token/b.txt.enc", encryptBytes("two".toByteArray(), pass, "WDS3"))

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(0, s.downloaded)
        val msg = f.store.state.logs.single().message
        assertTrue("must report duplicate logical folder: $msg", msg.contains("two folders"))
        assertTrue(msg.contains("docs"))
        assertTrue(f.fs.allNodes.none { it.isFile && it.exists() })
    }

    @Test
    fun fileAndFolderLogicalNameCollisionFailsListingClearly() {
        val token = EncryptedNames.encryptFolderName("notes.txt", testFolderKey(pass))
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault",
            encryption = true, encryptFolderNames = true, passphrase = pass,
        )
        f.setState(listOf(rule))
        f.remote.addFile("vault/notes.txt.enc", encryptBytes("file".toByteArray(), pass, "WDS3"))
        f.remote.addFile("vault/$token/inner.txt.enc", encryptBytes("inner".toByteArray(), pass, "WDS3"))

        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertEquals(0, s.downloaded)
        val msg = f.store.state.logs.single().message
        assertTrue("must report file/folder collision: $msg", msg.contains("file and a folder"))
        assertTrue(msg.contains("notes.txt"))
        assertTrue(f.fs.allNodes.none { it.isFile && it.exists() })
    }

    // ---- deletes / replace / conflicts under encoded folders ----------------

    @Test
    fun deletePropagationMovesEncodedRemoteToRawTrash() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "vault",
            encryption = true, encryptFilenames = true, encryptFolderNames = true,
            propagateDeletions = true, allowMassDeletes = true, passphrase = pass,
        )
        f.setState(listOf(rule))
        val docs = f.fs.addDir(root, "docs")
        val node = f.fs.addFile(docs, "secret.txt", "top secret".toByteArray(), modified = 500L)

        val s1 = sync(f.engine)
        assertEquals(1, s1.uploaded)
        val encodedKey = f.remote.files.keys.single()
        val cipher = f.remote.files.getValue(encodedKey).copyOf()
        assertTrue(encodedKey.split('/')[1].startsWith("wdsd1-"))

        f.fs.delete(node)
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        val call = f.remote.moveCalls.single()
        assertEquals("source must be the actual encoded path", encodedKey, call.from)
        val destSegs = call.to.split('/')
        assertEquals(3, destSegs.size)
        assertEquals("vault", destSegs[0])
        assertEquals(".wds-trash", destSegs[1])
        assertFalse("trash path must never contain an encoded folder token", call.to.contains("wdsd1-"))
        assertFalse("encrypted trash entry must not leak basename", call.to.contains("secret"))
        assertArrayEquals(cipher, f.remote.files[call.to])
        assertNull(f.remote.files[encodedKey])
        assertTrue(f.store.state.syncedFiles.isEmpty())
        assertTrue("vault/.wds-trash" in f.remote.ensuredCalls)
        assertTrue(f.remote.ensuredCalls.none { it.contains("wdsd1-") && it.endsWith(".wds-trash") })
    }

    @Test
    fun deletePropagationMoveFailureKeepsRemoteAndRecord() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "vault",
            encryption = true, encryptFolderNames = true,
            propagateDeletions = true, allowMassDeletes = true, passphrase = pass,
        )
        f.setState(listOf(rule))
        val docs = f.fs.addDir(root, "docs")
        val node = f.fs.addFile(docs, "gone.txt", "old".toByteArray(), modified = 500L)
        assertEquals(1, sync(f.engine).uploaded)
        val encodedKey = f.remote.files.keys.single()
        val cipher = f.remote.files.getValue(encodedKey).copyOf()
        f.remote.failMove = { _, _ -> IOException("MOVE unsupported") }

        f.fs.delete(node)
        val s = sync(f.engine)
        assertEquals(1, s.errors)
        assertArrayEquals(cipher, f.remote.files.getValue(encodedKey))
        assertTrue(f.remote.files.keys.none { it.contains(".wds-trash") })
        assertEquals(listOf("docs/gone.txt"), f.store.state.syncedFiles.map { it.relativePath })
    }

    @Test
    fun replaceUploadNoEtagMovesEncodedFileToRawTrashThenCreatesEncoded() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "vault",
            encryption = true, encryptFilenames = true, encryptFolderNames = true,
            propagateEdits = true, passphrase = pass,
        )
        f.setState(listOf(rule))
        val docs = f.fs.addDir(root, "docs")
        val node = f.fs.addFile(docs, "a.txt", "abc".toByteArray(), modified = 500L)
        assertEquals(1, sync(f.engine).uploaded)
        val encodedKey = f.remote.files.keys.single()
        val oldCipher = f.remote.files.getValue(encodedKey).copyOf()

        node.content = "XYZ".toByteArray()
        node.modified = 900L
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.uploaded)
        val call = f.remote.moveCalls.single()
        assertEquals(encodedKey, call.from)
        assertTrue(call.to.startsWith("vault/.wds-trash/"))
        assertEquals(3, call.to.split('/').size)
        assertFalse(call.to.contains("wdsd1-"))
        assertArrayEquals(oldCipher, f.remote.files[call.to])
        // Recreated at the same encoded path (no new token folders/names).
        assertEquals(setOf(encodedKey, call.to), f.remote.files.keys)
        val newCipher = f.remote.files.getValue(encodedKey)
        assertArrayEquals("XYZ".toByteArray(), decryptBytes(newCipher, pass))
        assertArrayEquals("abc".toByteArray(), decryptBytes(f.remote.files.getValue(call.to), pass))
    }

    @Test
    fun replaceUploadWithEtagUsesEncodedPathAnd412PreservesRemote() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "vault",
            encryption = true, encryptFilenames = true, encryptFolderNames = true,
            propagateEdits = true, passphrase = pass,
        )
        f.setState(listOf(rule))
        val docs = f.fs.addDir(root, "docs")
        val node = f.fs.addFile(docs, "a.txt", "abc".toByteArray(), modified = 500L)
        assertEquals(1, sync(f.engine).uploaded)
        val encodedKey = f.remote.files.keys.single()
        val oldCipher = f.remote.files.getValue(encodedKey).copyOf()
        f.remote.etags[encodedKey] = "\"e1\""

        node.content = "ABC".toByteArray()
        node.modified = 900L
        f.remote.putReplaceResult = false // simulate changed remote -> 412
        val s2 = sync(f.engine)
        assertEquals(1, s2.errors)
        assertEquals(0, s2.uploaded)
        assertTrue(f.store.state.logs.last().message.contains("412"))
        assertArrayEquals(oldCipher, f.remote.files.getValue(encodedKey))
        assertEquals(encodedKey to "\"e1\"", f.remote.putReplaceCalls.single())
        assertTrue(f.remote.moveCalls.isEmpty())

        // Next run succeeds with the encoded path and If-Match ETag.
        f.remote.putReplaceResult = null
        val s3 = sync(f.engine)
        assertEquals(0, s3.errors)
        assertEquals(1, s3.uploaded)
        assertEquals(listOf(encodedKey to "\"e1\"", encodedKey to "\"e1\""), f.remote.putReplaceCalls)
        assertArrayEquals("ABC".toByteArray(), decryptBytes(f.remote.files.getValue(encodedKey), pass))
        assertTrue(f.remote.moveCalls.isEmpty())
    }

    @Test
    fun replaceDownloadPropagatesOnEncodedPathEvenWhenEtagChanges() {
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "vault",
            encryption = true, encryptFilenames = true, encryptFolderNames = true,
            propagateEdits = true, passphrase = pass,
        )
        f.setState(listOf(rule))
        val docs = f.fs.addDir(root, "docs")
        val node = f.fs.addFile(docs, "a.txt", "abc".toByteArray(), modified = 500L)
        assertEquals(1, sync(f.engine).uploaded)
        val encodedKey = f.remote.files.keys.single()
        f.remote.etags[encodedKey] = "\"e1\""

        // Remote edit (size changes) while local is unchanged: conditional GET.
        val serverEdit = encryptBytes("server edit".toByteArray(), pass, "WDS3")
        f.remote.addFile(encodedKey, serverEdit)
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.downloaded)
        val getCall = f.remote.rangeGetCalls.single()
        assertEquals(encodedKey, getCall.path)
        assertEquals("\"e1\"", getCall.ifMatchEtag)
        assertEquals("\"e1\"", getCall.expectedEtag)
        assertEquals("server edit", String(f.fs.allNodes.single { it.name == "a.txt" && it.isFile && it.exists() }.content))
        // Old local copy is kept in local trash on replace.
        val localTrash = f.fs.children(docs).single { (it.name ?: "").startsWith(".wds-trash-") }
        assertArrayEquals("abc".toByteArray(), (localTrash as FakeLocalFs.Node).content)

        // A changed remote ETag with local unchanged is a remote-only edit:
        // it downloads automatically (no conflict) and keeps the old copy in trash.
        val newerEdit = encryptBytes("newer server edit".toByteArray(), pass, "WDS3")
        f.remote.addFile(encodedKey, newerEdit)
        f.remote.etags[encodedKey] = "\"e2\""
        val s3 = sync(f.engine)
        assertEquals(0, s3.errors)
        assertEquals(0, s3.conflicts)
        assertEquals(1, s3.downloaded)
        assertEquals(0, s3.uploaded)
        assertArrayEquals(
            "newer server edit".toByteArray(),
            f.fs.allNodes.single { it.name == "a.txt" && it.isFile && it.exists() }.content,
        )
        assertArrayEquals(newerEdit, f.remote.files.getValue(encodedKey))
        assertEquals("\"e2\"", f.remote.rangeGetCalls.last().ifMatchEtag)
        assertEquals("\"e2\"", f.remote.rangeGetCalls.last().expectedEtag)
        val trashEntries = f.fs.children(docs).filter { (it.name ?: "").startsWith(".wds-trash-") }
        assertTrue(trashEntries.any { (it as FakeLocalFs.Node).content.contentEquals("server edit".toByteArray()) })
        assertTrue(node.exists())
    }

    @Test
    fun resolveConflictsKeepLocalUsesEncodedRemotePaths() {
        val passDir = encodeFolderPath("docs", pass)
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "vault",
            encryption = true, encryptFilenames = true, encryptFolderNames = true,
            passphrase = pass,
        )
        f.setState(listOf(rule))
        val docs = f.fs.addDir(root, "docs")
        f.fs.addFile(docs, "c.txt", "phone".toByteArray(), modified = 500L)
        val encodedKey = "vault/$passDir/c.txt.enc"
        f.remote.addFile(encodedKey, encryptBytes("server version".toByteArray(), pass, "WDS3"))

        val s1 = sync(f.engine)
        assertEquals(1, s1.conflicts)

        val resolved = runBlocking {
            f.engine.resolveConflicts(rule.id, setOf("docs/c.txt"), SyncEngine.ConflictChoice.KEEP_LOCAL)
        }
        assertTrue(resolved.isSuccess)
        assertEquals(1, resolved.getOrThrow())
        val call = f.remote.moveCalls.single()
        assertEquals("must trash the actual encoded remote path", encodedKey, call.from)
        assertTrue(call.to.startsWith("vault/.wds-trash/"))
        assertEquals(3, call.to.split('/').size)
        assertFalse(call.to.contains("wdsd1-"))
        assertArrayEquals("server version".toByteArray(), decryptBytes(f.remote.files.getValue(call.to), pass))
        assertNull(f.remote.files[encodedKey])
        assertTrue(f.fs.allNodes.any { it.name == "c.txt" && it.isFile && it.exists() })

        // Next sync uploads the kept local copy into an encoded folder.
        val s2 = sync(f.engine)
        assertEquals(0, s2.errors)
        assertEquals(1, s2.uploaded)
        val newKey = f.remote.files.keys.single { it != call.to }
        val segs = newKey.split('/')
        assertEquals("vault", segs[0])
        assertTrue(segs[1].startsWith("wdsd1-"))
        assertEquals("docs", decodeFolderSegment(segs[1], pass))
        assertTrue(segs[2].startsWith("wds1-") && segs[2].endsWith(".enc"))
        assertArrayEquals("phone".toByteArray(), decryptBytes(f.remote.files.getValue(newKey), pass))
    }

    @Test
    fun keepBothConflictCopiesUploadsEncodedCopyAndRestoresEncodedCanonical() {
        val tokenDir = encodeFolderPath("docs", pass)
        val f = EngineFixture()
        val root = f.tree()
        val rule = f.rule(
            mode = SyncMode.TWO_WAY, remotePath = "vault",
            encryption = true, encryptFilenames = true, encryptFolderNames = true,
            keepBothConflictCopies = true, passphrase = pass,
        )
        f.setState(listOf(rule))
        val docs = f.fs.addDir(root, "docs")
        f.fs.addFile(docs, "c.txt", "phone".toByteArray(), modified = 500L)
        val canonicalKey = "vault/$tokenDir/c.txt.enc"
        val serverCipher = encryptBytes("server version".toByteArray(), pass, "WDS3")
        f.remote.addFile(canonicalKey, serverCipher)

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertEquals(0, s.conflicts)
        assertEquals(2, f.remote.files.size)
        assertArrayEquals(serverCipher, f.remote.files.getValue(canonicalKey))
        val copyKey = f.remote.files.keys.single { it != canonicalKey }
        assertTrue(copyKey.startsWith("vault/$tokenDir/"))
        val copySegs = copyKey.split('/')
        assertTrue(copySegs[2].startsWith("wds1-") && copySegs[2].endsWith(".enc"))
        val copyName = EncryptedNames.decryptFileName(copySegs[2].removeSuffix(".enc"), testFileKey(pass))
        assertNotNull(copyName)
        assertTrue(copyName!!.startsWith("c.conflict-phone-"))
        assertArrayEquals("phone".toByteArray(), decryptBytes(f.remote.files.getValue(copyKey), pass))
        assertTrue(f.remote.files.keys.none { it.contains("docs") })
        // Canonical local copy restored from server; phone copy kept aside.
        assertArrayEquals(
            "server version".toByteArray(),
            f.fs.allNodes.single { it.name == "c.txt" && it.isFile && it.exists() }.content,
        )
        assertTrue(f.fs.allNodes.any { it.name == copyName && it.isFile && it.exists() })
    }

    @Test
    fun remoteTrashRetentionSweepStaysRawForEncryptedFolderRule() {
        val f = EngineFixture()
        f.tree()
        f.now = Instant.parse("2026-12-26T12:34:56Z").toEpochMilli()
        val rule = f.rule(
            mode = SyncMode.UPLOAD_ONLY, remotePath = "vault",
            encryption = true, encryptFilenames = true, encryptFolderNames = true,
            trashRetentionDays = 30, passphrase = pass,
        )
        f.setState(listOf(rule))
        val oldPath = "vault/.wds-trash/${stamp(f.now - 40 * day)}-wds1-oldtoken"
        val newPath = "vault/.wds-trash/${stamp(f.now - 1 * day)}-wds1-newtoken"
        val invalidTokenChild = "vault/.wds-trash/wdsd1-not-a-token/old.bin"
        f.remote.addFile(oldPath, "old".toByteArray(), modified = f.now - 40 * day)
        f.remote.addFile(newPath, "new".toByteArray(), modified = f.now - 1 * day)
        f.remote.addFile(invalidTokenChild, "old".toByteArray(), modified = f.now - 40 * day)

        val s = sync(f.engine)
        assertEquals(0, s.errors)
        assertNull(f.remote.files[oldPath])
        assertArrayEquals("new".toByteArray(), f.remote.files[newPath])
        assertTrue(f.remote.listCalls.none { it.startsWith("vault/.wds-trash/") && it != "vault/.wds-trash" })
        // The raw .wds-trash collection is never decoded as a folder-name token.
        assertTrue(f.remote.listCalls.none { it.contains("wdsd1-") })
    }

    @Test
    fun encryptedWds4DownloadRangeResumeWorksWithDecodedTokenPaths() {
        val tokenDir = encodeFolderPath("docs", pass)
        val f = EngineFixture()
        f.tree()
        val rule = f.rule(
            mode = SyncMode.DOWNLOAD_ONLY, remotePath = "vault",
            encryption = true, encryptFolderNames = true, padEncryptedSizes = true,
            passphrase = pass,
        )
        f.setState(listOf(rule))
        val plain = "resumed padded secret content".toByteArray()
        val cipher = encryptBytes(plain, pass, "WDS4")
        val encodedKey = "vault/$tokenDir/note.txt.enc"
        f.remote.addFile(encodedKey, cipher)
        f.remote.etags[encodedKey] = "\"e4\""
        f.remote.openGetRangeHandler = { call, _ ->
            if (call.path == encodedKey && call.offset == 0L) {
                RangeGetResult.Full(
                    scriptedResponseBody(cipher, deliverBytes = 6, error = IOException("connection reset")),
                )
            } else {
                null
            }
        }

        val s = sync(f.engine)
        assertEquals(1, s.downloaded)
        assertEquals(0, s.errors)
        assertEquals(listOf(0L, 6L), f.remote.rangeGetCalls.map { it.offset })
        assertTrue(f.remote.rangeGetCalls.all { it.path == encodedKey })
        assertEquals("\"e4\"", f.remote.rangeGetCalls[1].ifRangeEtag)
        val localDir = f.fs.allNodes.single { it.isDirectory && it.name == "docs" }
        val file = f.fs.allNodes.single { it.isFile && it.name == "note.txt" }
        assertTrue(file.parent === localDir)
        assertArrayEquals(plain, file.content)
        assertTrue(noTemps(f))
        val rec = f.store.state.syncedFiles.single()
        assertEquals(cipher.size.toLong(), rec.remoteSize)
        assertEquals(plain.size.toLong(), rec.localSize)
        assertEquals("vault/$tokenDir/note.txt.enc", encodedKey)
    }
}
