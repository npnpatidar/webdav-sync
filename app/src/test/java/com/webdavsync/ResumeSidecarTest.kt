package com.webdavsync

import com.webdavsync.sync.ContentHash
import com.webdavsync.sync.ResumeAuth
import com.webdavsync.sync.ResumeSidecar
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.Base64
import java.util.Random

/** Pure-JVM codec, digest and HMAC verification tests for SYNC-03 resume sidecars. */
class ResumeSidecarTest {

    private val key = testResumeKey
    private val wrongKey = ByteArray(32) { 0x5A }

    private fun meta(
        expected: Long = 16L,
        received: Long = 6L,
        etag: String = "\"e1\"",
        encrypted: Boolean = false,
        sha: String = ResumeSidecar.sha256Hex("012345".toByteArray()),
        binding: String = "0123456789abcdef0123456789abcdef",
    ) = ResumeSidecar.Metadata(expected, received, etag, encrypted, sha, binding)

    private fun encodeOrFail(m: ResumeSidecar.Metadata = meta(), k: ByteArray = key): ByteArray {
        val encoded = ResumeSidecar.encode(m, k)
        assertNotNull("encode must succeed", encoded)
        return encoded!!
    }

    private fun decodeValid(bytes: ByteArray, k: ByteArray = key): ResumeSidecar.Metadata {
        val result = ResumeSidecar.decode(bytes, k)
        assertTrue("expected valid decode, got $result", result is ResumeSidecar.DecodeResult.Valid)
        return (result as ResumeSidecar.DecodeResult.Valid).metadata
    }

    private fun assertInvalid(bytes: ByteArray, k: ByteArray? = key, label: String = "") {
        val result = ResumeSidecar.decode(bytes, k)
        assertTrue("$label expected invalid, got $result", result is ResumeSidecar.DecodeResult.Invalid)
    }

    @Test
    fun encodeDecodeRoundTripIsDeterministicAndHidesPlaintextFields() {
        val data = meta(
            etag = "\"strong-tag-123\"",
            encrypted = true,
            sha = ResumeSidecar.sha256Hex("secret-content-xyz".toByteArray()),
        )
        val first = encodeOrFail(data)
        val second = encodeOrFail(data)
        assertArrayEquals("deterministic encoding", first, second)
        assertTrue(first.size <= ResumeSidecar.MAX_BYTES)
        val decoded = decodeValid(first)
        assertEquals(data, decoded)

        val text = String(first, Charsets.US_ASCII)
        assertTrue(text.startsWith(ResumeSidecar.MAGIC + "\n"))
        assertTrue(text.contains("\nv=2\n"))
        assertTrue(text.contains("\nsize=16\n"))
        assertTrue(text.contains("\nrecv=6\n"))
        assertTrue(text.contains("\nenc=1\n"))
        assertFalse("ETag is base64url encoded, not plaintext", text.contains("strong-tag-123"))
        assertFalse("binding is hashed, no plaintext file names", text.contains("a.bin"))
        assertFalse("no plaintext content", text.contains("secret-content-xyz"))
        assertTrue("no CR/control bytes", first.all { b ->
            val v = b.toInt() and 0xFF
            v == '\n'.code || (v in 0x20..0x7E)
        })

        // Both edges of the receive range round-trip (initial 0 and complete bytes).
        assertEquals(meta(received = 0L), decodeValid(encodeOrFail(meta(received = 0L))))
        assertEquals(
            meta(received = 16L, sha = ResumeSidecar.sha256Hex(ByteArray(16))),
            decodeValid(encodeOrFail(meta(received = 16L, sha = ResumeSidecar.sha256Hex(ByteArray(16))))),
        )
    }

    @Test
    fun differentKeysAndMetadataProduceDistinctTags() {
        val base = encodeOrFail(meta())
        val otherKey = encodeOrFail(meta(), wrongKey)
        assertFalse("different key changes tag", base.contentEquals(otherKey))
        decodeValid(otherKey, wrongKey)
        assertInvalid(otherKey, key, "wrong key")

        val otherBinding = encodeOrFail(meta(binding = "fedcba9876543210fedcba9876543210"))
        assertFalse(base.contentEquals(otherBinding))
        val otherEnc = encodeOrFail(meta(encrypted = true))
        assertFalse(base.contentEquals(otherEnc))
        val otherEtag = encodeOrFail(meta(etag = "\"e2\""))
        assertFalse(base.contentEquals(otherEtag))
        val otherSha = encodeOrFail(meta(sha = ResumeSidecar.sha256Hex("abcdef".toByteArray())))
        assertFalse(base.contentEquals(otherSha))
    }

    @Test
    fun legacyV1AndUnknownVersionsAreRejectedFailSafe() {
        val etag = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("\"e1\"".toByteArray(Charsets.UTF_8))
        val legacyV1 = "v=1\nsize=16\netag=$etag\nenc=0\n".toByteArray(Charsets.UTF_8)
        assertInvalid(legacyV1, label = "legacy v1")
        assertInvalid(legacyV1, k = null, label = "legacy v1 no key")
        val valid = encodeOrFail()
        val text = String(valid, Charsets.US_ASCII)
        for (version in listOf("v=1", "v=3", "v=0", "v=20", "v=02", "V=2", "version=2")) {
            assertInvalid(text.replace("\nv=2\n", "\n$version\n").toByteArray(Charsets.US_ASCII), label = version)
        }
        assertInvalid(text.replace(ResumeSidecar.MAGIC, "WDS-RESUME-SIDECAR-V1").toByteArray(Charsets.US_ASCII), label = "magic")
        assertInvalid(text.replace("\nv=2\n", "\n").toByteArray(Charsets.US_ASCII), label = "missing version")
    }

    @Test
    fun malformedTruncatedOversizedAndControlPayloadsAreRejected() {
        val valid = encodeOrFail()
        val text = String(valid, Charsets.US_ASCII)
        // Every proper prefix (including truncation mid-field / mid-mac / no newline) fails.
        for (cut in 0 until valid.size) {
            assertInvalid(valid.copyOf(cut), label = "prefix $cut")
        }
        assertInvalid(valid + '\n'.code.toByte(), label = "extra newline")
        assertInvalid(valid + "x".toByteArray(), label = "trailing junk")
        assertInvalid(ByteArray(ResumeSidecar.MAX_BYTES + 1) { 'x'.code.toByte() }, label = "oversize")
        assertInvalid(ByteArray(0), label = "empty")
        assertInvalid(text.replace("\n", "\r\n").toByteArray(Charsets.US_ASCII), label = "crlf")

        val mutations = listOf<(String) -> String>(
            { it.replace("\nsize=16\n", "\nsize=10\n") },
            { it.replace("\nsize=16\n", "\nsize=17\n") },
            { it.replace("\nsize=16\n", "\nsize=-1\n") },
            { it.replace("\nsize=16\n", "\nsize=016\n") },
            { it.replace("\nsize=16\n", "\nsize=99999999999999999999\n") },
            { it.replace("\nsize=16\n", "\nsize=99999999999\n") },
            { it.replace("\nrecv=6\n", "\nrecv=0\n") },
            { it.replace("\nrecv=6\n", "\nrecv=17\n") },
            { it.replace("\nrecv=6\n", "\nrecv=-2\n") },
            { it.replace("\nrecv=6\n", "\nrecv=+6\n") },
            { it.replace("\nenc=0\n", "\nenc=2\n") },
            { it.replace("\nenc=0\n", "\nenc=00\n") },
            { it.replace("\nenc=0\n", "\nenc= \n") },
            { it.replace("\nsha=", "\nsha=Z") },
            { it.replace("\nbind=", "\nbind=Z") },
            { it.replace("\nmac=", "\nmac=Z") },
            { it.replace("\nbind=", "\nnode=") },
            { it.replace("\nmac=", "\nunknown=") },
            { it.replace("\nenc=0\nsha=", "\nsha=") },
            { it.replace("\nv=2\nsize=16\n", "\nsize=16\nv=2\n") },
            { it.replace("\nsize=16\nrecv=6\n", "\nrecv=6\nsize=16\n") },
        )
        for ((index, mutate) in mutations.withIndex()) {
            val mutated = mutate(text)
            assertTrue("mutation $index changed payload", mutated != text)
            assertInvalid(mutated.toByteArray(Charsets.US_ASCII), label = "mutation $index")
        }
        // Injected control / non-ASCII bytes fail before parsing.
        for (bad in listOf(0, 1, 9, 13, 0x1F, 0x7F, 0x80, 0xFF)) {
            val bytes = valid.copyOf()
            bytes[bytes.size / 2] = bad.toByte()
            assertInvalid(bytes, label = "byte $bad")
        }
        // Invalid base64url / non-UTF8 etag.
        val etagLine = text.lines().first { it.startsWith("etag=") }
        assertInvalid(text.replace(etagLine, "etag=!!!").toByteArray(Charsets.US_ASCII), label = "bad etag b64")
        assertInvalid(text.replace(etagLine, "etag=").toByteArray(Charsets.US_ASCII), label = "empty etag")
    }

    @Test
    fun hmacTamperMetadataDigestBindingAndTagAllRejected() {
        val valid = encodeOrFail()
        val text = String(valid, Charsets.US_ASCII)
        // Tamper one hex digit in digest, binding and tag while keeping all else valid.
        fun flipHexInLine(linePrefix: String): ByteArray {
            val line = text.lines().first { it.startsWith(linePrefix) }
            val value = line.substringAfter("=")
            val flipped = (if (value[10] == '0') '1' else '0')
            val newValue = value.substring(0, 10) + flipped + value.substring(11)
            return text.replace(line, "$linePrefix$newValue").toByteArray(Charsets.US_ASCII)
        }
        assertInvalid(flipHexInLine("sha="), label = "digest tamper")
        assertInvalid(flipHexInLine("bind="), label = "binding tamper")
        assertInvalid(flipHexInLine("mac="), label = "tag tamper")

        // Re-encode tampered metadata with a tag computed for that metadata,
        // then put the ORIGINAL tag back: decoding the tampered metadata against
        // the original tag must be rejected (not merely a byte-comparison).
        val originalMacLine = text.lines().first { it.startsWith("mac=") }
        fun withOriginalTag(m: ResumeSidecar.Metadata): ByteArray {
            val encoded = String(encodeOrFail(m), Charsets.US_ASCII)
            val swapped = encoded.lines().joinToString("\n", postfix = "\n") { line ->
                if (line.startsWith("mac=")) originalMacLine else line
            }
            return swapped.toByteArray(Charsets.US_ASCII)
        }
        val original = decodeValid(valid)
        val tamperedMetadata = listOf(
            "etag" to original.copy(etag = "\"e2\""),
            "sha" to original.copy(sha256 = ResumeSidecar.sha256Hex("abcdef".toByteArray())),
            "bind" to original.copy(bindingId = "fedcba9876543210fedcba9876543210"),
            "size" to original.copy(expectedSize = 17L),
            "recv" to original.copy(receivedBytes = 5L),
            "enc" to original.copy(encrypted = true),
        )
        for ((label, tampered) in tamperedMetadata) {
            val bytes = withOriginalTag(tampered)
            assertFalse("$label changes payload", bytes.contentEquals(valid))
            assertInvalid(bytes, label = "$label tampered metadata with original tag")
        }
        val different = encodeOrFail(original.copy(etag = "\"e2\""))
        assertFalse(valid.contentEquals(different))
        val lastMac = valid.copyOf()
        val pos = lastMac.size - 3
        lastMac[pos] = (if (lastMac[pos] == '0'.code.toByte()) '1' else '0').code.toByte()
        assertInvalid(lastMac, label = "last mac char")
    }

    @Test
    fun missingWrongOrCorruptKeysFailClosed() {
        val data = meta()
        assertNull("null key encode", ResumeSidecar.encode(data, ByteArray(0)))
        assertNull("short key encode", ResumeSidecar.encode(data, ByteArray(16) { 1 }))
        assertNull("long key encode", ResumeSidecar.encode(data, ByteArray(33) { 1 }))
        val valid = encodeOrFail(data, key)
        for (badKey in listOf<ByteArray?>(
            null,
            ByteArray(0),
            ByteArray(16) { 1 },
            ByteArray(31) { 1 },
            ByteArray(33) { 1 },
            ByteArray(32) { 0 },
        )) {
            assertInvalid(valid, badKey, "bad key ${badKey?.size}")
        }
        // Force a corrupt HMAC key provider variant through ResumeAuth and confirm fail-closed.
        assertNull(ResumeAuth.sanitizeKey(null))
        assertNull(ResumeAuth.sanitizeKey(ByteArray(31)))
        val sanitized = ResumeAuth.sanitizeKey(key)
        assertNotNull(sanitized)
        assertArrayEquals(key, sanitized)
        sanitized!![0] = (sanitized[0].toInt() xor 1).toByte()
        assertArrayEquals("sanitize returns a defensive copy", key, testResumeKey)
        val generated = ResumeAuth.generateKey(java.security.SecureRandom().also { it.setSeed(1234L) })
        assertEquals(ResumeAuth.KEY_BYTES, generated.size)
        assertTrue("generated key is not all zero", generated.any { it.toInt() != 0 })
    }

    @Test
    fun invalidMetadataAndBoundsRejectedByEncode() {
        val sha = ResumeSidecar.SHA256_EMPTY
        val binding = "0123456789abcdef0123456789abcdef"
        val invalid = listOf(
            meta(expected = -1L, sha = sha),
            meta(expected = ResumeSidecar.MAX_EXPECTED_SIZE_BYTES + 1L, received = 0L, sha = sha),
            meta(received = -1L, sha = sha),
            meta(received = 17L, sha = sha),
            meta(etag = "", sha = sha),
            meta(etag = "\"e1\"\n", sha = sha),
            meta(etag = "\u0001bad", sha = sha),
            meta(etag = "x".repeat(ResumeSidecar.MAX_ETAG_BYTES + 1), sha = sha),
            meta(sha = sha.uppercase()),
            meta(sha = sha.dropLast(1)),
            meta(sha = "z".repeat(64)),
            meta(binding = binding.dropLast(1)),
            meta(binding = binding.uppercase()),
            meta(binding = "g".repeat(32)),
        )
        for ((i, data) in invalid.withIndex()) {
            assertNull("invalid metadata $i must not encode", ResumeSidecar.encode(data, key))
        }
        assertNull(ResumeSidecar.encode(meta(), ByteArray(1)))
        assertNotNull(ResumeSidecar.encode(meta(expected = ResumeSidecar.MAX_EXPECTED_SIZE_BYTES, received = 0L, sha = sha), key))
        // Unknown/invalid version with otherwise valid frame fails.
        assertInvalid(encodeOrFail().let { bytes ->
            val t = String(bytes, Charsets.US_ASCII).replace("\nv=2\n", "\nv=3\n")
            t.toByteArray(Charsets.US_ASCII)
        }, label = "v3")
    }

    @Test
    fun fixedSeedFuzzNeverCrashesAndAlwaysRejectsGarbage() {
        val rng = Random(0x50C0DE3L)
        val valid = encodeOrFail()
        repeat(700) { iteration ->
            val len = when (iteration % 5) {
                0 -> rng.nextInt(16)
                1 -> rng.nextInt(ResumeSidecar.MAX_BYTES + 1)
                2 -> ResumeSidecar.MAX_BYTES + 1 + rng.nextInt(64)
                else -> rng.nextInt(512)
            }
            val garbage = ByteArray(len).also { rng.nextBytes(it) }
            val keyChoice = if (iteration % 3 == 0) null else key
            val result = ResumeSidecar.decode(garbage, keyChoice)
            assertTrue("garbage $iteration must be invalid", result is ResumeSidecar.DecodeResult.Invalid)
            val mutated = valid.copyOf()
            when (iteration % 4) {
                0 -> {
                    val idx = rng.nextInt(mutated.size)
                    val old = mutated[idx]
                    var replacement = rng.nextInt(256).toByte()
                    while (replacement == old) replacement = rng.nextInt(256).toByte()
                    mutated[idx] = replacement
                }
                1 -> {
                    val cut = rng.nextInt(mutated.size)
                    assertInvalid(mutated.copyOf(cut), key, "fuzz truncate $iteration")
                }
                2 -> assertInvalid(mutated + ByteArray(rng.nextInt(8) + 1).also { rng.nextBytes(it) }, key, "fuzz append $iteration")
                else -> assertInvalid(mutated.copyOf(mutated.size + 1).also { it[it.size - 1] = rng.nextInt(256).toByte() }, key, "fuzz extend $iteration")
            }
            if (iteration % 4 == 0) {
                assertInvalid(mutated, key, "fuzz byte flip $iteration")
            }
        }
    }

    @Test
    fun digestAccumulatorStreamsAllEdgeSizesAndEnforcesBounds() {
        val digest = ResumeSidecar.DigestAccumulator.empty()
        assertEquals(ResumeSidecar.SHA256_EMPTY, digest.snapshotHex())
        assertEquals(0L, digest.bytesRead)

        val sizes = listOf(0, 1, 2, 7, 1023, 64 * 1024 - 1, 64 * 1024, 64 * 1024 + 1, 200_000)
        for (size in sizes) {
            val bytes = ByteArray(size) { i -> (i * 31 + 17).toByte() }
            val input = ByteArrayInputStream(bytes)
            val acc = ResumeSidecar.DigestAccumulator.read(input, maxBytes = size.toLong(), bufferSize = 4096)
            assertEquals(size.toLong(), acc.bytesRead)
            val expected = ContentHash.sha256(ByteArrayInputStream(bytes))
            assertEquals("size=$size", expected, acc.snapshotHex())
            assertEquals("synthetic digest helper", expected, ResumeSidecar.sha256Hex(bytes))
        }

        // Multi-chunk streaming with a tiny read buffer and snapshot does not consume state.
        val large = ByteArray(512 * 1024) { i -> ((i * 13 + 7) and 0xFF).toByte() }
        val acc = ResumeSidecar.DigestAccumulator.read(ByteArrayInputStream(large), bufferSize = 7)
        assertEquals(large.size.toLong(), acc.bytesRead)
        val before = acc.snapshotHex()
        assertNotNull(before)
        assertEquals(before, acc.snapshotHex())
        acc.update(byteArrayOf(1, 2, 3))
        assertEquals(large.size + 3L, acc.bytesRead)
        assertFalse(before == acc.snapshotHex())

        // A stream longer than the sidecar's received count fails closed.
        var threw = false
        try {
            ResumeSidecar.DigestAccumulator.read(ByteArrayInputStream(ByteArray(17)), maxBytes = 16L)
        } catch (_: IOException) {
            threw = true
        }
        assertTrue("extra stream bytes must fail digest verification", threw)
        val short = ResumeSidecar.DigestAccumulator.read(ByteArrayInputStream(ByteArray(8)), maxBytes = 16L)
        assertEquals(8L, short.bytesRead)
    }

    @Test
    fun resumeAuthPureHelpersHandleCorruptionAndCommitFailuresClosed() {
        val keyBytes = ByteArray(32) { (it + 1).toByte() }
        val encoded = Base64.getEncoder().encodeToString(keyBytes)

        // Decode helper: accepts only valid-size decodable keys; corrupt/legacy/throwing fail closed.
        val decoded = ResumeAuth.decodeStoredKey("wrapped") { encoded }
        assertNotNull(decoded)
        assertArrayEquals(keyBytes, decoded)
        assertNull(ResumeAuth.decodeStoredKey(null) { encoded })
        assertNull(ResumeAuth.decodeStoredKey("") { encoded })
        assertNull(ResumeAuth.decodeStoredKey("wrapped") { throw IllegalStateException("keystore lost") })
        assertNull(ResumeAuth.decodeStoredKey("wrapped") { "!!!not-base64" })
        assertNull(ResumeAuth.decodeStoredKey("wrapped") { Base64.getEncoder().encodeToString(ByteArray(31)) })
        decoded!![0] = (decoded[0].toInt() xor 1).toByte()
        assertArrayEquals(keyBytes, ResumeAuth.decodeStoredKey("wrapped") { encoded })

        // Encode helper: rejects wrong sizes/encryption failures and empty wraps.
        val wrapped = ResumeAuth.encodeKeyForStorage(keyBytes) { "wrapped:$it" }
        assertEquals("wrapped:$encoded", wrapped)
        assertNull(ResumeAuth.encodeKeyForStorage(ByteArray(31)) { "never" })
        assertNull(ResumeAuth.encodeKeyForStorage(keyBytes) { throw IllegalStateException("keystore") })
        assertNull(ResumeAuth.encodeKeyForStorage(keyBytes) { "" })

        // Commit helper: false/throw on commit or read-back mismatch/throw fails closed.
        val stored = linkedMapOf<String, String?>()
        assertTrue(ResumeAuth.commitWrappedKey("w", commit = { stored["k"] = it; true }, readBack = { stored["k"] }))
        assertFalse(ResumeAuth.commitWrappedKey("w", commit = { false }, readBack = { "w" }))
        assertFalse(ResumeAuth.commitWrappedKey("w", commit = { throw IllegalStateException("disk full") }, readBack = { "w" }))
        assertFalse(ResumeAuth.commitWrappedKey("w", commit = { true }, readBack = { "other" }))
        assertFalse(ResumeAuth.commitWrappedKey("w", commit = { true }, readBack = { null }))
        assertFalse(ResumeAuth.commitWrappedKey("w", commit = { true }, readBack = { throw IllegalStateException("io") }))
        assertFalse(ResumeAuth.commitWrappedKey(null, commit = { true }, readBack = { null }))
        assertFalse(ResumeAuth.commitWrappedKey("", commit = { true }, readBack = { "" }))
    }

    @Test
    fun sha256ComparisonAndHexAreConstantTimeFixedShape() {
        val a = ResumeSidecar.sha256Hex("hello".toByteArray())
        val b = ResumeSidecar.sha256Hex("hello".toByteArray())
        val c = ResumeSidecar.sha256Hex("hellp".toByteArray())
        assertEquals(64, a.length)
        assertTrue(ResumeSidecar.sha256Matches(a, b))
        assertFalse(ResumeSidecar.sha256Matches(a, c))
        assertFalse(ResumeSidecar.sha256Matches(a, a.uppercase()))
        assertFalse(ResumeSidecar.sha256Matches(a, a.dropLast(1)))
        assertFalse(ResumeSidecar.sha256Matches(a + "0", b + "0"))
        assertTrue(ResumeSidecar.constantTimeEqualsHex(a, b))
        assertFalse(ResumeSidecar.constantTimeEqualsHex(a, c))
        assertFalse(ResumeSidecar.constantTimeEqualsHex(a, a.dropLast(1)))
    }
}
