package com.webdavsync.sync

import android.annotation.SuppressLint
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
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
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resume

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

    /** Maximum raw certificate input accepted by parsers (PEM/DER). */
    const val MAX_CERTIFICATE_INPUT_BYTES = 256 * 1024
    /** Maximum raw PKCS#12/.pfx input accepted after Base64 decoding. */
    const val MAX_PKCS12_INPUT_BYTES = 512 * 1024
    /** Maximum certificates accepted in a custom CA bundle or client chain. */
    const val MAX_CERTIFICATE_COUNT = 32

    fun sha256Hex(der: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }

    /**
     * Suspending trust-on-first-use fetch of the server's leaf certificate
     * SHA-256 fingerprint using the full profile wire configuration (proxy,
     * client certificate, timeouts, HTTP/1.1 vs HTTP/2, requireHttps is NOT
     * applied here because the certificate must be fetched first). Only the
     * server trust check is intentionally unverified; hostname verification
     * is intentionally relaxed for TOFU fetching (the UI shows the
     * fingerprint for explicit user confirmation before pinning). The call is
     * cancellable and always closes/evicts the temporary OkHttp client.
     */
    suspend fun fetchServerCertificateSha256(config: WebDavClientConfig): Result<String> =
        suspendCancellableCoroutine { cont ->
            val tofu = try {
                buildTofuClient(config)
            } catch (e: Exception) {
                if (cont.isActive) cont.resume(Result.failure(e))
                return@suspendCancellableCoroutine
            }
            val client = tofu.client
            val cleaned = AtomicBoolean(false)
            fun cleanup() {
                if (cleaned.compareAndSet(false, true)) {
                    runCatching { client.connectionPool.evictAll() }
                    runCatching { client.dispatcher.executorService.shutdown() }
                }
            }
            val request = try {
                val url = config.baseUrl.trim().trimEnd('/') + "/"
                Request.Builder()
                    .url(url)
                    .head()
                    .header("Accept-Encoding", "identity")
                    .build()
            } catch (e: Exception) {
                cleanup()
                if (cont.isActive) cont.resume(Result.failure(e))
                return@suspendCancellableCoroutine
            }
            val call = client.newCall(request)
            cont.invokeOnCancellation {
                call.cancel()
                cleanup()
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    cleanup()
                    if (cont.isActive) cont.resume(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = response.use { resp ->
                        runCatching {
                            val cert = (resp.handshake?.peerCertificates?.firstOrNull() as? X509Certificate)
                                ?: tofu.capturedLeaf.get()
                                ?: throw UnknownHostException("Server did not present an X.509 certificate")
                            sha256Hex(cert.encoded)
                        }
                    }
                    cleanup()
                    if (cont.isActive) cont.resume(result)
                }
            })
        }

    /**
     * Backwards-compatible blocking TOFU fetch for a bare base URL (used by
     * older callers/tests). Prefer the config/suspend overload above.
     */
    @SuppressLint("CustomX509TrustManager")
    fun fetchServerCertificateSha256(baseUrl: String): Result<String> = runBlocking {
        fetchServerCertificateSha256(
            WebDavClientConfig(
                baseUrl = baseUrl,
                username = "",
                password = "",
                readTimeoutSeconds = 15,
                writeTimeoutSeconds = 15,
            ),
        )
    }

    private class TofuClient(
        val client: OkHttpClient,
        val capturedLeaf: java.util.concurrent.atomic.AtomicReference<X509Certificate?>,
    )

    @SuppressLint("CustomX509TrustManager")
    private fun buildTofuClient(config: WebDavClientConfig): TofuClient {
        val capturedLeaf = java.util.concurrent.atomic.AtomicReference<X509Certificate?>(null)
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                // TOFU: accept any chain but remember the presented leaf for
                // the fingerprint (Handshake.peerCertificates can be empty on
                // resumed/partial TLS sessions).
                capturedLeaf.set(chain?.firstOrNull())
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val password = config.clientCertPassword.orEmpty()
        val keyManagers = createKeyManagers(config.clientP12Base64, password)
        val context = SSLContext.getInstance("TLS")
        context.init(keyManagers, arrayOf<TrustManager>(trustAll), SecureRandom())
        val clientTimes = config
        val client = OkHttpClient.Builder()
            .connectTimeout(
                clientTimes.connectTimeoutSeconds.coerceIn(
                    WebDavClient.MIN_TIMEOUT_SECONDS,
                    WebDavClient.MAX_TIMEOUT_SECONDS,
                ).toLong(),
                TimeUnit.SECONDS,
            )
            .readTimeout(
                clientTimes.readTimeoutSeconds.coerceIn(
                    WebDavClient.MIN_TIMEOUT_SECONDS,
                    WebDavClient.MAX_TIMEOUT_SECONDS,
                ).toLong(),
                TimeUnit.SECONDS,
            )
            .writeTimeout(
                clientTimes.writeTimeoutSeconds.coerceIn(
                    WebDavClient.MIN_TIMEOUT_SECONDS,
                    WebDavClient.MAX_TIMEOUT_SECONDS,
                ).toLong(),
                TimeUnit.SECONDS,
            )
            .followRedirects(false)
            .followSslRedirects(false)
            .apply {
                if (!config.http2Enabled) protocols(listOf(Protocol.HTTP_1_1))
                ProxyConfig.apply(
                    this,
                    config.proxyType,
                    config.proxyHost,
                    config.proxyPort,
                    config.proxyUsername,
                    config.proxyPassword,
                )
            }
            .sslSocketFactory(context.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .build()
        return TofuClient(client, capturedLeaf)
    }

    // ---- custom CA / client certificate parsing -----------------------------

    /**
     * Parses one or more X.509 certificates from PEM or DER bytes. Throws
     * [TlsConfigurationException] with a clear message when empty/invalid.
     */
    fun parseCertificates(input: ByteArray): List<X509Certificate> {
        if (input.isEmpty()) throw TlsConfigurationException("Certificate file is empty.")
        if (input.size > MAX_CERTIFICATE_INPUT_BYTES) {
            throw TlsConfigurationException(
                "Certificate data is too large (limit ${MAX_CERTIFICATE_INPUT_BYTES / 1024} KiB).",
            )
        }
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
        if (parsed.size > MAX_CERTIFICATE_COUNT) {
            throw TlsConfigurationException(
                "Certificate file contains too many certificates (limit $MAX_CERTIFICATE_COUNT).",
            )
        }
        return parsed
    }

    /** Parses a stored PEM certificate chain (also tolerates DER Base64 text). */
    fun parseCustomCaPem(pem: String): List<X509Certificate> {
        val trimmed = pem.trim()
        if (trimmed.isEmpty()) throw TlsConfigurationException("Custom CA certificate is empty.")
        // Reject oversized input before decoding/parsing (Base64 expands 4/3).
        if (trimmed.length > MAX_CERTIFICATE_INPUT_BYTES * 2) {
            throw TlsConfigurationException(
                "Custom CA certificate is too large (limit ${MAX_CERTIFICATE_INPUT_BYTES / 1024} KiB).",
            )
        }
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
        val maxBase64Chars = ((MAX_PKCS12_INPUT_BYTES + 2) / 3) * 4
        if (compact.length > maxBase64Chars) {
            throw TlsConfigurationException(
                "Client certificate file is too large (limit ${MAX_PKCS12_INPUT_BYTES / 1024} KiB).",
            )
        }
        val bytes = try {
            Base64.getDecoder().decode(compact)
        } catch (e: IllegalArgumentException) {
            throw TlsConfigurationException("Invalid client certificate file (PKCS#12/.pfx).", e)
        }
        if (bytes.size > MAX_PKCS12_INPUT_BYTES) {
            throw TlsConfigurationException(
                "Client certificate file is too large (limit ${MAX_PKCS12_INPUT_BYTES / 1024} KiB).",
            )
        }
        return bytes
    }

    private fun loadPkcs12(base64: String, password: String): KeyStore {
        val bytes = decodeBase64Strictish(base64)
        val chars = password.toCharArray()
        return try {
            KeyStore.getInstance("PKCS12").apply {
                load(ByteArrayInputStream(bytes), chars)
            }
        } catch (e: Exception) {
            throw TlsConfigurationException(
                "Client certificate could not be opened — check the PKCS#12/.pfx file and its password.",
                e,
            )
        } finally {
            chars.fill('\u0000')
        }
    }

    private fun certificateChainFromKeyStore(store: KeyStore): List<X509Certificate> {
        // Preserve leaf-first chain order and deduplicate issuer certificates.
        val certs = LinkedHashMap<String, X509Certificate>()
        val aliases = store.aliases()
        while (aliases.hasMoreElements()) {
            val alias = aliases.nextElement()
            val chain = runCatching { store.getCertificateChain(alias) }.getOrNull()
            if (chain != null) {
                for (cert in chain) {
                    if (cert is X509Certificate) {
                        certs.putIfAbsent(sha256Hex(cert.encoded), cert)
                    }
                }
            } else {
                val cert = store.getCertificate(alias) as? X509Certificate ?: continue
                certs.putIfAbsent(sha256Hex(cert.encoded), cert)
            }
        }
        if (certs.isEmpty()) {
            throw TlsConfigurationException("Client certificate file contains no certificate.")
        }
        if (certs.size > MAX_CERTIFICATE_COUNT) {
            throw TlsConfigurationException(
                "Client certificate file contains too many certificates (limit $MAX_CERTIFICATE_COUNT).",
            )
        }
        return certs.values.toList()
    }

    /**
     * Metadata for the certificate chain inside a PKCS#12/.pfx client
     * certificate (leaf first, then issuer chain when present).
     */
    fun clientCertificateInfo(base64: String, password: String): List<CertificateInfo> {
        val store = loadPkcs12(base64, password)
        return certificateChainFromKeyStore(store).map(::certificateInfo)
    }

    /**
     * Full validation used by the server form/save path: opens PKCS#12,
     * verifies a private-key entry exists and that KeyManagerFactory can
     * initialize with the password, then returns the certificate chain info.
     */
    fun validateClientCertificate(base64: String, password: String): List<CertificateInfo> {
        val store = loadPkcs12(base64, password)
        // Validate private key presence and password via KMF init (zeroes chars).
        initKeyManagers(store, password)
        return certificateChainFromKeyStore(store).map(::certificateInfo)
    }

    private fun initKeyManagers(store: KeyStore, password: String): Array<KeyManager> {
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
        val chars = password.toCharArray()
        return try {
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(store, chars)
            kmf.keyManagers
        } catch (e: Exception) {
            throw TlsConfigurationException(
                "Client certificate private key could not be loaded — check the PKCS#12/.pfx file and its password.",
                e,
            )
        } finally {
            chars.fill('\u0000')
        }
    }

    private fun createKeyManagers(base64: String?, password: String): Array<KeyManager>? {
        val p12 = base64?.trim().orEmpty()
        if (p12.isEmpty()) return null
        val store = loadPkcs12(p12, password)
        return initKeyManagers(store, password)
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

        val keyManagers: Array<KeyManager>? = createKeyManagers(
            clientP12Base64,
            clientCertPassword.orEmpty(),
        )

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
        if (!expected.matches(Regex("[0-9a-f]{64}"))) {
            throw TlsConfigurationException(
                "Pinned certificate fingerprint must be 64 hex characters (SHA-256).",
            )
        }
        return object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val cert = chain?.firstOrNull()
                    ?: throw CertificateException("Server presented no certificate")
                // Pinned leaves must also be within their validity window.
                cert.checkValidity()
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
