package com.webdavsync.sync

import android.content.Context
import android.content.SharedPreferences
import com.webdavsync.crypto.KeystoreCrypto
import java.security.SecureRandom
import java.util.Base64

/** Supplies the device-local HMAC key for resume sidecars. */
fun interface ResumeKeyProvider {
    /** Returns a 32-byte key, or null when unavailable (callers fail closed). */
    fun key(): ByteArray?
}

/** Pure key validation/generation helpers plus the Android production provider. */
object ResumeAuth {
    const val KEY_BYTES: Int = ResumeSidecar.KEY_BYTES
    const val PREF_CONTEXT = "resume-sidecar-key:v1"

    /** Returns a defensive copy only when [key] is present and has the exact expected size. */
    fun sanitizeKey(key: ByteArray?): ByteArray? =
        key?.takeIf { it.size == KEY_BYTES }?.copyOf()

    fun generateKey(random: SecureRandom = SecureRandom()): ByteArray =
        ByteArray(KEY_BYTES).also { random.nextBytes(it) }

    /**
     * Decodes a Keystore-wrapped Base64 key from SharedPreferences. Returns
     * null for missing/corrupt/wrong-sized values or when decryption fails
     * (e.g. restore from another device); pure JVM-testable so callers can
     * rotate/regenerate under their lock.
     */
    internal fun decodeStoredKey(stored: String?, decrypt: (String) -> String): ByteArray? {
        if (stored.isNullOrEmpty()) return null
        val encoded = runCatching { decrypt(stored) }.getOrNull() ?: return null
        val decoded = runCatching { Base64.getDecoder().decode(encoded) }.getOrNull() ?: return null
        return decoded.takeIf { it.size == KEY_BYTES }
    }

    /**
     * Encodes and wraps a generated key for storage. Returns null on invalid
     * key size or encryption failure (fail closed; never logs key material).
     */
    internal fun encodeKeyForStorage(key: ByteArray, encrypt: (String) -> String): String? {
        if (key.size != KEY_BYTES) return null
        return runCatching {
            val encoded = Base64.getEncoder().encodeToString(key)
            encrypt(encoded)
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /**
     * Checks a committed SharedPreferences write: the commit must report
     * success and a read-back must return exactly [wrapped]. A failed/throws
     * commit or missing/mismatched read-back returns false so callers fail
     * closed instead of handing out a key that would be lost after process
     * death. Pure helper for JVM tests.
     */
    internal fun commitWrappedKey(
        wrapped: String?,
        commit: (String) -> Boolean,
        readBack: () -> String?,
    ): Boolean {
        if (wrapped.isNullOrEmpty()) return false
        val committed = runCatching { commit(wrapped) }.getOrDefault(false)
        if (!committed) return false
        val stored = runCatching { readBack() }.getOrNull()
        return stored == wrapped
    }

    /** Fail-closed default provider for engines without an injected key. */
    val FAIL_CLOSED: ResumeKeyProvider = ResumeKeyProvider { null }
}

/**
 * Production resume sidecar HMAC key: generated once per install, wrapped by
 * [KeystoreCrypto] with a dedicated AAD context, and stored in app-private
 * SharedPreferences. If the Keystore-wrapped value is missing or unreadable
 * (e.g. restore from another device), it is dropped and regenerated: old
 * sidecars then fail verification and are discarded safely (full redownload).
 * Any Keystore/preferences failure (including a failed commit/read-back)
 * returns null so callers fail closed.
 *
 * Production creates one provider per engine, so read/generate/write/rotation
 * are serialized by a process-wide lock ([processLock]) and a validated key is
 * cached process-wide (returned/stored as defensive copies). This prevents two
 * concurrent engine instances from racing to generate different keys. The key
 * is never logged or exported. Limitation: this lock is process-local, not
 * cross-process; Android Keystore/preferences behavior is not covered by pure
 * JVM tests (no device instrumentation run here).
 */
class AndroidResumeKeyProvider(context: Context) : ResumeKeyProvider {
    private val appContext = context.applicationContext

    private fun prefsOrNull(): SharedPreferences? = runCatching {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }.getOrNull()

    private fun commitPrefs(prefs: SharedPreferences, block: SharedPreferences.Editor.() -> Unit): Boolean =
        runCatching { prefs.edit().apply(block).commit() }.getOrDefault(false)

    override fun key(): ByteArray? {
        synchronized(processLock) {
            cachedKey?.let { return it.copyOf() }
            val prefs = prefsOrNull() ?: return null
            val stored = runCatching { prefs.getString(KEY_NAME, null) }.getOrNull()
            if (!stored.isNullOrEmpty()) {
                val decoded = ResumeAuth.decodeStoredKey(stored) {
                    KeystoreCrypto.decrypt(it, ResumeAuth.PREF_CONTEXT)
                }
                if (decoded != null) {
                    cachedKey = decoded.copyOf()
                    return decoded.copyOf()
                }
                // Corrupt/unreadable wrapped key: drop it under the process
                // lock and regenerate. A failed removal commit fails closed.
                val removed = commitPrefs(prefs) { remove(KEY_NAME) }
                if (!removed) return null
            }
            val generated = runCatching { ResumeAuth.generateKey() }.getOrNull() ?: return null
            val wrapped = ResumeAuth.encodeKeyForStorage(generated) {
                KeystoreCrypto.encrypt(it, ResumeAuth.PREF_CONTEXT)
            } ?: return null
            val committed = ResumeAuth.commitWrappedKey(
                wrapped = wrapped,
                commit = { value -> commitPrefs(prefs) { putString(KEY_NAME, value) } },
                readBack = { prefs.getString(KEY_NAME, null) },
            )
            if (!committed) return null
            cachedKey = generated.copyOf()
            return generated.copyOf()
        }
    }

    companion object {
        const val PREFS_NAME = "webdav_sync_resume_auth"
        const val KEY_NAME = "resume_hmac_key_v1"

        /** Process-wide lock: every provider instance in this process shares it. */
        private val processLock = Any()

        /** Validated process-wide key cache (never logged/exported; copies returned). */
        @Volatile
        private var cachedKey: ByteArray? = null
    }
}
