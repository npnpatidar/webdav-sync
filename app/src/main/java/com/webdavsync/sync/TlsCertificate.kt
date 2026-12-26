package com.webdavsync.sync

import android.annotation.SuppressLint
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/** Generic TLS certificate helpers for optional self-signed certificate pinning. */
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

    /** Socket factory + hostname verifier trusting only the pinned leaf certificate. */
    @SuppressLint("CustomX509TrustManager")
    internal fun pinnedSsl(pinHex: String): Pair<SSLSocketFactory, X509TrustManager> {
        val expected = pinHex.trim().lowercase()
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val cert = chain?.firstOrNull()
                    ?: throw java.security.cert.CertificateException("Server presented no certificate")
                val actual = sha256Hex(cert.encoded)
                if (!MessageDigest.isEqual(actual.toByteArray(), expected.toByteArray())) {
                    throw java.security.cert.CertificateException(
                        "Server certificate fingerprint does not match the pinned certificate",
                    )
                }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
        return context.socketFactory to trustManager
    }

    internal fun hostnameVerifier(): javax.net.ssl.HostnameVerifier =
        javax.net.ssl.HostnameVerifier { hostname, session ->
            HttpsURLConnection.getDefaultHostnameVerifier().verify(hostname, session)
        }
}
