package com.webdavsync

import com.webdavsync.sync.ContentHash
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class ContentHashTest {

    @Test
    fun sha256MatchesKnownVectors() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            ContentHash.sha256(ByteArrayInputStream(ByteArray(0))),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            ContentHash.sha256(ByteArrayInputStream("abc".toByteArray())),
        )
        val millionA = ByteArray(1_000_000) { 'a'.code.toByte() }
        assertEquals(
            "cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0",
            ContentHash.sha256(ByteArrayInputStream(millionA)),
        )
    }

    @Test
    fun sha256PerChunkCallbackCanAbortAndPropagatesCancellation() {
        val data = ByteArray(200_000) { 'a'.code.toByte() }
        var callbacks = 0
        val thrown = runCatching {
            ContentHash.sha256(ByteArrayInputStream(data)) {
                callbacks++
                if (callbacks == 2) throw kotlinx.coroutines.CancellationException("cancelled")
            }
        }.exceptionOrNull()
        assertTrue(thrown is kotlinx.coroutines.CancellationException)
        assertEquals(2, callbacks)
    }

    @Test
    fun sha256StreamsInBoundedChunksAndDoesNotCloseInput() {
        val data = ByteArray(200_000) { (it % 251).toByte() }
        var maxRequested = 0
        var closed = false
        val input = object : InputStream() {
            private var pos = 0
            override fun read(): Int = if (pos < data.size) data[pos++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                maxRequested = maxOf(maxRequested, len)
                if (pos >= data.size) return -1
                val n = minOf(len, data.size - pos)
                System.arraycopy(data, pos, b, off, n)
                pos += n
                return n
            }
            override fun close() {
                closed = true
            }
        }
        val digest = ContentHash.sha256(input)
        assertEquals(64, digest.length)
        assertFalse("ContentHash must not close the caller's stream", closed)
        assertEquals("stream must be read with a bounded 64 KiB buffer", 64 * 1024, maxRequested)
        // Deterministic across differently-sized chunks.
        assertEquals(digest, ContentHash.sha256(ByteArrayInputStream(data)))
    }
}
