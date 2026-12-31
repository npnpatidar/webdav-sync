package com.webdavsync.sync

import android.content.Context
import androidx.core.content.edit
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

    /** Fail-closed default provider for engines without an injected key. */
    val FAIL_CLOSED: ResumeKeyProvider = ResumeKeyProvider { null }
}

/**
 * Production resume sidecar HMAC key: generated once per install, wrapped by
 * [KeystoreCrypto] with a dedicated AAD context, and stored in app-private
 * SharedPreferences. If the Keystore-wrapped value is missing or unreadable
 * (e.g. restore from another device), it is dropped and regenerated: old
 * sidecars then fail verification and are discarded safely (full redownload).
 * Any Keystore/preferences failure returns null so callers fail closed.
 */
class AndroidResumeKeyProvider(context: Context) : ResumeKeyProvider {
    private val appContext = context.applicationContext
    private val prefs by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    @Synchronized
    override fun key(): ByteArray? {
        val stored = runCatching { prefs.getString(KEY_NAME, null) }.getOrNull()
        if (!stored.isNullOrEmpty()) {
            val decoded = runCatching {
                val encoded = KeystoreCrypto.decrypt(stored, ResumeAuth.PREF_CONTEXT)
                Base64.getDecoder().decode(encoded)
            }.getOrNull()
            if (decoded != null && decoded.size == ResumeAuth.KEY_BYTES) return decoded
            runCatching { prefs.edit(commit = true) { remove(KEY_NAME) } }
        }
        return runCatching {
            val generated = ResumeAuth.generateKey()
            val encoded = Base64.getEncoder().encodeToString(generated)
            val wrapped = KeystoreCrypto.encrypt(encoded, ResumeAuth.PREF_CONTEXT)
            prefs.edit(commit = true) { putString(KEY_NAME, wrapped) }
            if (prefs.getString(KEY_NAME, null) != wrapped) return null
            generated
        }.getOrNull()
    }

    companion object {
        const val PREFS_NAME = "webdav_sync_resume_auth"
        const val KEY_NAME = "resume_hmac_key_v1"
    }
}
