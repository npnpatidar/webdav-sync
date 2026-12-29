package com.webdavsync.sync

import com.webdavsync.data.ServerProfile

/** Clear user-facing error for a persisted secret that cannot be decrypted on this device. */
class SecretUnreadableException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** Decrypted optional profile secrets (kept in memory only; never persisted/logged). */
data class ServerSecrets(
    val clientP12Base64: String? = null,
    val clientCertPassword: String? = null,
    val proxyPassword: String? = null,
)

/** Keystore AES-GCM AAD context strings for server-profile secrets. */
object ServerSecretContexts {
    fun password(profileId: String) = "profile:$profileId:password"
    fun clientP12(profileId: String) = "profile:$profileId:client-p12"
    fun clientCertPassword(profileId: String) = "profile:$profileId:client-cert-password"
    fun proxyPassword(profileId: String) = "profile:$profileId:proxy-password"
}

/** Resolves encrypted optional profile secrets with clear, secret-free errors. */
object ServerSecretResolver {
    /**
     * Decrypts the client certificate (and its password) and proxy password
     * when configured. Missing ciphertext maps to null; unreadable ciphertext
     * (e.g. Keystore key lost after restore) throws [SecretUnreadableException]
     * telling the user to re-enter the secret in Servers.
     */
    fun resolve(
        profile: ServerProfile,
        decrypt: (encoded: String, context: String) -> String,
    ): ServerSecrets {
        val name = profile.name.ifBlank { profile.id }
        val p12Encoded = profile.encryptedClientP12?.takeIf { it.isNotEmpty() }
        val p12 = if (p12Encoded != null) {
            decryptOrThrow(
                encoded = p12Encoded,
                context = ServerSecretContexts.clientP12(profile.id),
                message = "Saved client certificate for server \"$name\" cannot be read on this device — " +
                    "import the .p12/.pfx file again in Servers.",
                decrypt = decrypt,
            )
        } else {
            null
        }
        val certPasswordEncoded = profile.encryptedClientCertPassword?.takeIf { it.isNotEmpty() }
        val certPassword = if (p12 != null && certPasswordEncoded != null) {
            decryptOrThrow(
                encoded = certPasswordEncoded,
                context = ServerSecretContexts.clientCertPassword(profile.id),
                message = "Saved client certificate password for server \"$name\" cannot be read on this device — " +
                    "import the client certificate again in Servers.",
                decrypt = decrypt,
            )
        } else {
            if (p12 != null) "" else null
        }
        val proxyActive = !profile.proxyType.isNullOrBlank()
        val proxyPasswordEncoded = profile.encryptedProxyPassword?.takeIf { it.isNotEmpty() }
        val proxyPassword = if (proxyActive && proxyPasswordEncoded != null) {
            decryptOrThrow(
                encoded = proxyPasswordEncoded,
                context = ServerSecretContexts.proxyPassword(profile.id),
                message = "Saved proxy password for server \"$name\" cannot be read on this device — " +
                    "re-enter the proxy password in Servers.",
                decrypt = decrypt,
            )
        } else {
            null
        }
        return ServerSecrets(
            clientP12Base64 = p12,
            clientCertPassword = certPassword,
            proxyPassword = proxyPassword,
        )
    }

    private fun decryptOrThrow(
        encoded: String,
        context: String,
        message: String,
        decrypt: (encoded: String, context: String) -> String,
    ): String = try {
        decrypt(encoded, context)
    } catch (e: Exception) {
        throw SecretUnreadableException(message, e)
    }
}
