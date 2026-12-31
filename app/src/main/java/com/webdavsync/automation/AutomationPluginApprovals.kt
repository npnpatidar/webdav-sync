package com.webdavsync.automation

import android.content.Context
import androidx.core.content.edit
import java.security.MessageDigest
import java.util.Locale

/**
 * User-approved plugin bundle hashes (AUTO-04).
 *
 * Locale/Tasker hosts have no caller authentication, so when the explicit
 * plugin opt-in is enabled the app only accepts canonical bundles that the
 * user explicitly saved in the plugin editor. Only SHA-256 hashes of the
 * canonical bundle JSON are stored (no secrets or raw bundle contents), the
 * set is deduplicated and bounded, and disabling the plugin opt-in makes the
 * receiver ignore approvals entirely (fail closed).
 */
object AutomationPluginApprovals {
    const val MAX_APPROVALS: Int = 50
    const val HASH_HEX_CHARS: Int = 64
    const val STORE_NAME: String = "automation_plugin_approvals"
    const val KEY_HASHES: String = "approved_bundle_hashes"

    fun canonicalJson(request: PluginRequest): String = PluginBundleCodec.encodeJson(request)

    fun approvedBundleHash(request: PluginRequest): String =
        sha256Hex(canonicalJson(request))

    fun isValidHash(hash: String): Boolean =
        hash.length == HASH_HEX_CHARS && hash.all { it in '0'..'9' || it in 'a'..'f' }

    /** Deduplicates valid hashes (newest occurrence wins) and caps the list. */
    fun prune(hashes: Collection<String>, maxEntries: Int = MAX_APPROVALS): List<String> {
        if (maxEntries <= 0) return emptyList()
        val out = ArrayList<String>()
        for (raw in hashes) {
            val hash = raw.trim().lowercase(Locale.ROOT)
            if (!isValidHash(hash)) continue
            out.remove(hash)
            out.add(hash)
        }
        while (out.size > maxEntries) out.removeAt(0)
        return out
    }

    fun approve(
        existing: Collection<String>,
        request: PluginRequest,
        maxEntries: Int = MAX_APPROVALS,
    ): List<String> = prune(existing + approvedBundleHash(request), maxEntries)

    fun isApproved(existing: Collection<String>, request: PluginRequest): Boolean =
        approvedBundleHash(request) in existing

    /**
     * Security policy for the plugin opt-in toggle: turning the opt-in off
     * clears all saved bundle approvals, so re-enabling starts fail-closed and
     * requires saving/approving plugin actions again.
     */
    fun shouldClearOnDisable(previousEnabled: Boolean, newEnabled: Boolean): Boolean =
        previousEnabled && !newEnabled

    /** Newline-separated storage codec (SharedPreferences string, bounded). */
    fun encodeHashes(hashes: Collection<String>): String =
        prune(hashes).joinToString("\n")

    fun decodeHashes(raw: String?): List<String> =
        if (raw.isNullOrEmpty()) emptyList() else prune(raw.split('\n'))

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val out = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xFF
            out.append(HEX[value ushr 4])
            out.append(HEX[value and 0x0F])
        }
        return out.toString()
    }

    private const val HEX = "0123456789abcdef"
}

/**
 * SharedPreferences-backed approval store using applicationContext. Uninstall
 * clears app preferences automatically; no raw bundle or secret is persisted.
 */
class AutomationPluginApprovalStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(
        AutomationPluginApprovals.STORE_NAME,
        Context.MODE_PRIVATE,
    )

    fun approvedHashes(): Set<String> = synchronized(LOCK) {
        AutomationPluginApprovals.decodeHashes(
            prefs.getString(AutomationPluginApprovals.KEY_HASHES, null),
        ).toSet()
    }

    fun approve(request: PluginRequest): String {
        val hash = AutomationPluginApprovals.approvedBundleHash(request)
        synchronized(LOCK) {
            val existing = AutomationPluginApprovals.decodeHashes(
                prefs.getString(AutomationPluginApprovals.KEY_HASHES, null),
            )
            val next = AutomationPluginApprovals.approve(existing, request)
            prefs.edit {
                putString(
                    AutomationPluginApprovals.KEY_HASHES,
                    AutomationPluginApprovals.encodeHashes(next),
                )
            }
        }
        return hash
    }

    fun clear() {
        synchronized(LOCK) {
            prefs.edit { remove(AutomationPluginApprovals.KEY_HASHES) }
        }
    }

    private companion object {
        val LOCK = Any()
    }
}
