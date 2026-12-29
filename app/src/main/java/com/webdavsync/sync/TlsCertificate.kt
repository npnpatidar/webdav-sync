package com.webdavsync.sync

import android.annotation.SuppressLint
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.UnknownHostException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Public metadata of an X.509 certificate for display in the UI/diagnostics. */
data class CertificateInfo(
    val subject: String,
    val issuer: String,
    val notBeforeEpochMs: Long,
    val notAfterEpochMs: Long,
    val sha256Fingerprint: String,
)

/** Invalid custom CA/client-certificate configuration with a user-safe message (never secrets). */
class TlsConfigurationException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/** Result of applying TLS options to an OkHttp client. */
data class TlsSetup(
    val socketFactory: SSLSocketFactory,
    val trustManager: X509TrustManager,
    val hostnameVerifier: javax.net.ssl.HostnameVerifier,
)

/**
 * Generic TLS certificate helpers: optional leaf pinning, user-imported CA
 * chains and PKCS#12 client certificates.
 *
 * Trust precedence (documented and tested):
 * 1. A pinned leaf SHA-256 uses the pinning trust manager (only that leaf is
 *    accepted). It takes precedence over a custom CA when both are configured.
 * 2. Otherwise a custom CA chain is trusted in addition to the system trust
 *    store (so private/self-signed servers work without breaking public ones).
 * 3. Otherwise the platform default trust store is used.
 *
 * Hostname verification is always enabled (including when pinning/custom CA
 * or a client certificate is configured). Passwords and PKCS#12 bytes are
 * never logged or included in error messages.
 */
object TlsCertificates {

    fun sha256Hex(der: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }

    /**
     * Fetches the server's leaf certificate SHA-256 fingerprint. This first
     * connection is unverified (trust-on-first-use): the UI must show the
     * fingerprint and ask the user to confirm it before pinning.
     */
    // Intentionally unverified TOFU fetch; the UI shows the fingerprint for
    // explicit user confirmation before it is pinned (never used for sync).
    @SuppressLint("CustomX509TrustManager")
    fun fetchServerCertificateSha256(baseUrl: String): Result<String> = runCatching {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .sslSocketFactory(context.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .build()
        val url = baseUrl.trim().trimEnd('/') + "/"
        val request = Request.Builder().url(url).head().header("Accept-Encoding", "identity").build()
        client.newCall(request).execute().use { response ->
            val cert = response.handshake?.peerCertificates?.firstOrNull() as? X509Certificate
                ?: throw UnknownHostException("Server did not present an X.509 certificate")
            sha256Hex(cert.encoded)
        }
    }

    // ---- custom CA / client certificate parsing -----------------------------

    /**
     * Parses one or more X.509 certificates from PEM or DER bytes. Throws
     * [TlsConfigurationException] with a clear message when empty/invalid.
     */
    fun parseCertificates(input: ByteArray): List<X509Certificate> {
        if (input.isEmpty()) throw TlsConfigurationException("Certificate file is empty.")
        val parsed = try {
            val factory = CertificateFactory.getInstance("X.509")
            factory.generateCertificates(ByteArrayInputStream(input))
                .filterIsInstance<X509Certificate>()
        } catch (e: Exception) {
            throw TlsConfigurationException("Invalid certificate file — expected PEM or DER X.509 certificate(s).", e)
        }
        if (parsed.isEmpty()) {
            throw TlsConfigurationException("No X.509 certificate found in the file.")
        }
        return parsed
    }

    /** Parses a stored PEM certificate chain (also tolerates DER Base64 text). */
    fun parseCustomCaPem(pem: String): List<X509Certificate> {
        val trimmed = pem.trim()
        if (trimmed.isEmpty()) throw TlsConfigurationException("Custom CA certificate is empty.")
        val bytes = if (trimmed.contains("-----BEGIN CERTIFICATE-----")) {
            trimmed.toByteArray(Charsets.UTF_8)
        } else {
            // Tolerate a bare Base64 DER body pasted/stored without PEM guards.
            try {
                Base64.getMimeDecoder().decode(trimmed)
            } catch (e: IllegalArgumentException) {
                throw TlsConfigurationException("Invalid custom CA certificate — expected PEM or DER X.509 data.", e)
            }
        }
        return parseCertificates(bytes)
    }

    /** Validates [input] (PEM/CRT/DER) and returns a deterministic PEM bundle. */
    fun normalizePem(input: ByteArray): String = encodePem(parseCertificates(input))

    /** Validates a stored custom CA PEM and returns a canonical PEM bundle. */
    fun normalizeCustomCaPem(pem: String): String = encodePem(parseCustomCaPem(pem))

    private fun encodePem(certs: List<X509Certificate>): String {
        val encoder = Base64.getMimeEncoder(64, "\n".toByteArray(Charsets.US_ASCII))
        return certs.joinToString("\n") { cert ->
            "-----BEGIN CERTIFICATE-----\n${encoder.encodeToString(cert.encoded)}\n-----END CERTIFICATE-----"
        }
    }

    fun certificateInfo(cert: X509Certificate): CertificateInfo = CertificateInfo(
        subject = cert.subjectX500Principal.name,
        issuer = cert.issuerX500Principal.name,
        notBeforeEpochMs = cert.notBefore.time,
        notAfterEpochMs = cert.notAfter.time,
        sha256Fingerprint = sha256Hex(cert.encoded),
    )

    /** Metadata for the certificates stored in a custom CA PEM bundle. */
    fun customCaInfo(pem: String): List<CertificateInfo> = parseCustomCaPem(pem).map(::certificateInfo)

    private fun decodeBase64Strictish(base64: String): ByteArray {
        val compact = base64.filterNot { it.isWhitespace() }
        if (compact.isEmpty()) throw TlsConfigurationException("Client certificate file is empty.")
        return try {
            Base64.getDecoder().decode(compact)
        } catch (e: IllegalArgumentException) {
            throw TlsConfigurationException("Invalid client certificate file (PKCS#12/.pfx).", e)
        }
    }

    private fun loadPkcs12(base64: String, password: String): KeyStore {
        val bytes = decodeBase64Strictish(base64)
        return try {
            KeyStore.getInstance("PKCS12").apply {
                load(ByteArrayInputStream(bytes), password.toCharArray())
            }
        } catch (e: Exception) {
            throw TlsConfigurationException(
                "Client certificate could not be opened — check the PKCS#12/.pfx file and its password.",
                e,
            )
        }
    }

    private fun certificateChainFromKeyStore(store: KeyStore): List<X509Certificate> {
        val certs = mutableListOf<X509Certificate>()
        val aliases = store.aliases()
        while (aliases.hasMoreElements()) {
            val alias = aliases.nextElement()
            val cert = store.getCertificate(alias) as? X509Certificate ?: continue
            certs += cert
        }
        if (certs.isEmpty()) {
            throw TlsConfigurationException("Client certificate file contains no certificate.")
        }
        return certs
    }

    /** Metadata for the certificate(s) inside a PKCS#12/.pfx client certificate. */
    fun clientCertificateInfo(base64: String, password: String): List<CertificateInfo> {
        val store = loadPkcs12(base64, password)
        return certificateChainFromKeyStore(store).map(::certificateInfo)
    }

    // ---- SSL context construction ------------------------------------------

    /**
     * Builds the TLS setup for a profile. Returns null when no custom CA,
     * client certificate or leaf pin is configured (leave OkHttp defaults).
     * Throws [TlsConfigurationException] for invalid config/bad PKCS#12 password.
     */
    fun createTlsSetup(
        customCaPem: String? = null,
        clientP12Base64: String? = null,
        clientCertPassword: String? = null,
        pinnedCertSha256: String? = null,
    ): TlsSetup? {
        val pin = pinnedCertSha256?.trim().orEmpty()
        val ca = customCaPem?.trim().orEmpty()
        val p12 = clientP12Base64?.trim().orEmpty()
        if (pin.isEmpty() && ca.isEmpty() && p12.isEmpty()) return null

        val trustManager: X509TrustManager = when {
            pin.isNotEmpty() -> pinnedTrustManager(pin)
            ca.isNotEmpty() -> {
                val custom = trustManagerForCertificates(parseCustomCaPem(ca))
                CompositeTrustManager(custom, systemTrustManager())
            }
            else -> systemTrustManager()
        }

        val keyManagers: Array<KeyManager>? = if (p12.isNotEmpty()) {
            val password = clientCertPassword.orEmpty()
            val store = loadPkcs12(p12, password)
            val hasKey = runCatching {
                val aliases = store.aliases()
                var found = false
                while (aliases.hasMoreElements()) {
                    if (store.isKeyEntry(aliases.nextElement())) found = true
                }
                found
            }.getOrDefault(false)
            if (!hasKey) {
                throw TlsConfigurationException("Client certificate file does not contain a private key.")
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(store, password.toCharArray())
            kmf.keyManagers
        } else {
            null
        }

        val context = SSLContext.getInstance("TLS")
        context.init(keyManagers, arrayOf<TrustManager>(trustManager), SecureRandom())
        return TlsSetup(
            socketFactory = context.socketFactory,
            trustManager = trustManager,
            hostnameVerifier = hostnameVerifier(),
        )
    }

    private fun trustManagerForCertificates(certs: List<X509Certificate>): X509TrustManager {
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            certs.forEachIndexed { index, cert -> setCertificateEntry("custom-ca-$index", cert) }
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(keyStore)
        return firstX509(tmf)
    }

    private fun systemTrustManager(): X509TrustManager {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(null as KeyStore?)
        return firstX509(tmf)
    }

    private fun firstX509(tmf: TrustManagerFactory): X509TrustManager =
        tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
            ?: throw TlsConfigurationException("No X.509 trust manager available on this device.")

    /**
     * Tries the custom CA trust manager first and falls back to the platform
     * trust store, so importing a private CA does not break public servers.
     */
    @SuppressLint("CustomX509TrustManager")
    private class CompositeTrustManager(
        private val custom: X509TrustManager,
        private val system: X509TrustManager,
    ) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            try {
                custom.checkClientTrusted(chain, authType)
            } catch (customError: CertificateException) {
                system.checkClientTrusted(chain, authType)
            }
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            try {
                custom.checkServerTrusted(chain, authType)
            } catch (customError: CertificateException) {
                try {
                    system.checkServerTrusted(chain, authType)
                } catch (systemError: CertificateException) {
                    throw customError
                }
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> =
            custom.acceptedIssuers + system.acceptedIssuers
    }

    @SuppressLint("CustomX509TrustManager")
    internal fun pinnedTrustManager(pinHex: String): X509TrustManager {
        val expected = pinHex.trim().lowercase()
        return object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val cert = chain?.firstOrNull()
                    ?: throw CertificateException("Server presented no certificate")
                val actual = sha256Hex(cert.encoded)
                if (!MessageDigest.isEqual(actual.toByteArray(), expected.toByteArray())) {
                    throw CertificateException(
                        "Server certificate fingerprint does not match the pinned certificate",
                    )
                }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
    }

    /** Socket factory + hostname verifier trusting only the pinned leaf certificate. */
    @SuppressLint("CustomX509TrustManager")
    internal fun pinnedSsl(pinHex: String): Pair<SSLSocketFactory, X509TrustManager> {
        val trustManager = pinnedTrustManager(pinHex)
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
        return context.socketFactory to trustManager
    }

    private val defaultHostnameVerifier: javax.net.ssl.HostnameVerifier by lazy {
        // OkHttp's default verifier (SAN/CN aware) works on Android and JVM;
        // platform HttpsURLConnection defaults are unavailable in unit tests.
        OkHttpClient.Builder().build().hostnameVerifier
    }

    internal fun hostnameVerifier(): javax.net.ssl.HostnameVerifier = defaultHostnameVerifier
}
