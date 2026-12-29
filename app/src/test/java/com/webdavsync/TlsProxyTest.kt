package com.webdavsync

import com.webdavsync.data.ServerProfile
import com.webdavsync.data.WebDavAuth
import com.webdavsync.sync.ProxyConfig
import com.webdavsync.sync.SecretUnreadableException
import com.webdavsync.sync.ServerSecretContexts
import com.webdavsync.sync.ServerSecretResolver
import com.webdavsync.sync.ServerSecrets
import com.webdavsync.sync.TlsCertificates
import com.webdavsync.sync.TlsConfigurationException
import com.webdavsync.sync.WebDavClient
import com.webdavsync.sync.WebDavClientConfig
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.TrustManagerFactory

private data class CapturedHttpRequest(
    val requestLine: String,
    val headers: Map<String, String>,
)

private fun readHeaders(input: InputStream): String? {
    val out = ByteArrayOutputStream()
    var state = 0
    while (state < 4) {
        val b = input.read()
        if (b < 0) return if (out.size() == 0) null else out.toString("ISO-8859-1")
        out.write(b)
        state = when {
            b == '\r'.code && (state == 0 || state == 2) -> state + 1
            b == '\n'.code && (state == 1 || state == 3) -> state + 1
            else -> 0
        }
    }
    return out.toString("ISO-8859-1")
}

private fun parseRequest(headerText: String): CapturedHttpRequest {
    val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
    val requestLine = lines.firstOrNull().orEmpty()
    val headers = lines.drop(1).mapNotNull { line ->
        val colon = line.indexOf(':')
        if (colon < 0) null
        else line.substring(0, colon).trim().lowercase() to line.substring(colon + 1).trim()
    }.toMap()
    return CapturedHttpRequest(requestLine, headers)
}

class TlsProxyTest {

    private fun resourceBytes(name: String): ByteArray =
        javaClass.classLoader!!.getResourceAsStream(name)?.use { it.readBytes() }
            ?: error("missing test resource $name")

    private fun caPem(): String = resourceBytes("tls/ca.crt").toString(Charsets.UTF_8)

    private fun clientP12Base64(): String =
        Base64.getEncoder().encodeToString(resourceBytes("tls/client.p12"))

    private fun serverPin(): String {
        val cert = TlsCertificates.parseCertificates(resourceBytes("tls/server.crt")).single()
        return TlsCertificates.sha256Hex(cert.encoded)
    }

    private fun okHttpOf(client: WebDavClient): OkHttpClient {
        val field = WebDavClient::class.java.getDeclaredField("client")
        field.isAccessible = true
        return field.get(client) as OkHttpClient
    }

    // ---- DAV-03 certificate parsing -----------------------------------------

    @Test
    fun parsesCustomCaPemMultipleDerAndMetadata() {
        val single = TlsCertificates.parseCustomCaPem(caPem())
        assertEquals(1, single.size)
        val info = TlsCertificates.certificateInfo(single.single())
        assertTrue(info.subject.contains("WebDAV Sync Test CA"))
        assertTrue(info.issuer.contains("WebDAV Sync Test CA"))
        assertTrue(info.notAfterEpochMs > info.notBeforeEpochMs)
        assertEquals(64, info.sha256Fingerprint.length)
        assertEquals(TlsCertificates.sha256Hex(single.single().encoded), info.sha256Fingerprint)

        val combined = caPem() + "\n" + resourceBytes("tls/server.crt").toString(Charsets.UTF_8)
        val multiple = TlsCertificates.parseCustomCaPem(combined)
        assertEquals(2, multiple.size)
        assertEquals(2, TlsCertificates.customCaInfo(combined).size)

        val der = TlsCertificates.parseCertificates(resourceBytes("tls/ca.der"))
        assertEquals(1, der.size)
        val normalized = TlsCertificates.normalizePem(resourceBytes("tls/ca.der"))
        assertTrue(normalized.startsWith("-----BEGIN CERTIFICATE-----"))
        assertEquals(1, TlsCertificates.parseCustomCaPem(normalized).size)

        val errEmpty = assertThrows(TlsConfigurationException::class.java) {
            TlsCertificates.parseCustomCaPem("   ")
        }
        assertTrue(errEmpty.message!!.contains("empty", ignoreCase = true))
        val errInvalid = assertThrows(TlsConfigurationException::class.java) {
            TlsCertificates.parseCustomCaPem("-----BEGIN CERTIFICATE-----\nnot-base64\n-----END CERTIFICATE-----")
        }
        assertTrue(errInvalid.message!!.contains("Invalid", ignoreCase = true))
        assertThrows(TlsConfigurationException::class.java) {
            TlsCertificates.parseCustomCaPem("definitely not a certificate")
        }
    }

    @Test
    fun clientPkcs12MetadataAndClearErrors() {
        val base64 = clientP12Base64()
        val infos = TlsCertificates.clientCertificateInfo(base64, "clientpass")
        assertTrue(infos.isNotEmpty())
        assertTrue(infos.first().subject.contains("WebDAV Sync Test Client"))
        assertTrue(infos.first().notAfterEpochMs > infos.first().notBeforeEpochMs)

        val wrongPassword = assertThrows(TlsConfigurationException::class.java) {
            TlsCertificates.clientCertificateInfo(base64, "wrong-secret-password")
        }
        assertTrue(wrongPassword.message!!.contains("could not be opened", ignoreCase = true))
        assertFalse(wrongPassword.message!!.contains("wrong-secret-password"))
        assertFalse(wrongPassword.message!!.contains("clientpass"))

        val badBase64 = assertThrows(TlsConfigurationException::class.java) {
            TlsCertificates.clientCertificateInfo("!!!not base64!!!", "pass")
        }
        assertTrue(badBase64.message!!.contains("Invalid client certificate", ignoreCase = true))

        assertThrows(TlsConfigurationException::class.java) {
            WebDavClient(
                "https://example.com/dav", "u", "p",
                clientP12Base64 = base64,
                clientCertPassword = "bad-password",
            )
        }
        val invalidCa = assertThrows(IllegalArgumentException::class.java) {
            WebDavClient("https://example.com/dav", "u", "p", customCaPem = "not a ca")
        }
        assertTrue(invalidCa.message!!.contains("certificate", ignoreCase = true))
    }

    @Test
    fun secretResolverUsesContextsAndReportsUnreadableSecretsClearly() {
        val profile = ServerProfile(
            "p1", "Home NAS", "https://nas/dav", "me", "enc-password",
            encryptedClientP12 = "enc-p12",
            encryptedClientCertPassword = "enc-cert-password",
            proxyType = "HTTP", proxyHost = "proxy", proxyPort = 8080,
            proxyUsername = "proxyuser", encryptedProxyPassword = "enc-proxy-password",
        )
        val seen = mutableListOf<String>()
        val resolved = ServerSecretResolver.resolve(profile) { encoded, context ->
            seen += context
            when (encoded) {
                "enc-p12" -> "p12-base64"
                "enc-cert-password" -> "cert-pw"
                "enc-proxy-password" -> "proxy-pw"
                else -> error("unexpected")
            }
        }
        assertEquals(ServerSecrets("p12-base64", "cert-pw", "proxy-pw"), resolved)
        assertEquals(
            listOf(
                ServerSecretContexts.clientP12("p1"),
                ServerSecretContexts.clientCertPassword("p1"),
                ServerSecretContexts.proxyPassword("p1"),
            ),
            seen,
        )
        assertEquals("profile:p1:client-p12", ServerSecretContexts.clientP12("p1"))
        assertEquals("profile:p1:client-cert-password", ServerSecretContexts.clientCertPassword("p1"))
        assertEquals("profile:p1:proxy-password", ServerSecretContexts.proxyPassword("p1"))

        // Proxy off: stale unreadable proxy password must not break direct sync.
        val noProxy = profile.copy(proxyType = null)
        val direct = ServerSecretResolver.resolve(noProxy) { encoded, _ ->
            when (encoded) {
                "enc-p12" -> "p12-base64"
                "enc-cert-password" -> "cert-pw"
                else -> error("unexpected")
            }
        }
        assertNull(direct.proxyPassword)

        val unreadableProxy = assertThrows(SecretUnreadableException::class.java) {
            ServerSecretResolver.resolve(profile) { encoded, _ ->
                when (encoded) {
                    "enc-p12" -> "p12-base64"
                    "enc-cert-password" -> "cert-pw"
                    else -> throw IllegalStateException("keystore key missing")
                }
            }
        }
        assertTrue(unreadableProxy.message!!.contains("proxy password"))
        assertTrue(unreadableProxy.message!!.contains("Home NAS"))
        assertTrue(unreadableProxy.message!!.contains("re-enter", ignoreCase = true))
        assertFalse(unreadableProxy.message!!.contains("enc-proxy-password"))

        val unreadableP12 = assertThrows(SecretUnreadableException::class.java) {
            ServerSecretResolver.resolve(profile.copy(proxyType = null)) { _, _ ->
                throw IllegalStateException("bad key")
            }
        }
        assertTrue(unreadableP12.message!!.contains("client certificate"))
        assertTrue(unreadableP12.message!!.contains("import the .p12/.pfx", ignoreCase = true))
    }

    // ---- DAV-03 TLS handshakes against a local TLS WebDAV responder --------

    @Test
    fun customCaTrustsServerAndPinTakesPrecedence() {
        withTlsServer(needClientAuth = false) { port ->
            val url = "https://localhost:$port/dav/"
            val withoutCa = WebDavClient(
                url, "alice", "s3cret",
                connectTimeoutSeconds = 5, readTimeoutSeconds = 5,
            ).testConnectionDetailed()
            assertNotNull("untrusted private CA must fail without custom CA", withoutCa)

            val withCa = WebDavClient(
                url, "alice", "s3cret",
                customCaPem = caPem(),
                connectTimeoutSeconds = 5, readTimeoutSeconds = 5,
            )
            assertNull(withCa.testConnectionDetailed())
            // Custom CA also works with multiple certs in the PEM chain.
            val withChain = WebDavClient(
                url, "alice", "s3cret",
                customCaPem = caPem() + "\n" + resourceBytes("tls/server.crt").toString(Charsets.UTF_8),
                connectTimeoutSeconds = 5, readTimeoutSeconds = 5,
            )
            assertNull(withChain.testConnectionDetailed())

            val pin = WebDavClient(
                url, "alice", "s3cret",
                pinnedCertSha256 = serverPin(),
                connectTimeoutSeconds = 5, readTimeoutSeconds = 5,
            )
            assertNull(pin.testConnectionDetailed())

            // Pinned leaf takes precedence over a usable custom CA: a wrong
            // pin must still fail even though the custom CA would trust it.
            val wrongPinWithCa = WebDavClient(
                url, "alice", "s3cret",
                pinnedCertSha256 = "0".repeat(64),
                customCaPem = caPem(),
                connectTimeoutSeconds = 5, readTimeoutSeconds = 5,
            )
            assertNotNull(wrongPinWithCa.testConnectionDetailed())

            val wrongPin = WebDavClient(
                url, "alice", "s3cret",
                pinnedCertSha256 = "0".repeat(64),
                connectTimeoutSeconds = 5, readTimeoutSeconds = 5,
            )
            assertNotNull(wrongPin.testConnectionDetailed())
        }
    }

    @Test
    fun clientCertificateRequiredServerWorksWithPkcs12AndFailsWithout() {
        withTlsServer(needClientAuth = true) { port ->
            val url = "https://localhost:$port/dav/"
            val noClientCert = WebDavClient(
                url, "alice", "s3cret",
                customCaPem = caPem(),
                connectTimeoutSeconds = 5, readTimeoutSeconds = 5,
            ).testConnectionDetailed()
            assertNotNull("mTLS server must reject a client without a certificate", noClientCert)

            val withClientCert = WebDavClient(
                url, "alice", "s3cret",
                customCaPem = caPem(),
                clientP12Base64 = clientP12Base64(),
                clientCertPassword = "clientpass",
                connectTimeoutSeconds = 5, readTimeoutSeconds = 5,
            )
            assertNull(withClientCert.testConnectionDetailed())
        }
    }

    private class TlsTestServer(needClientAuth: Boolean) : Closeable {
        private val serverSocket: SSLServerSocket
        private val requests = CopyOnWriteArrayList<CapturedHttpRequest>()
        @Volatile
        private var closed = false
        private val thread: Thread

        init {
            fun bytes(name: String): ByteArray =
                TlsTestServer::class.java.classLoader!!.getResourceAsStream(name)!!.use { it.readBytes() }
            val serverStore = KeyStore.getInstance("PKCS12").apply {
                load(bytes("tls/server.p12").inputStream(), "serverpass".toCharArray())
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(serverStore, "serverpass".toCharArray())
            val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                val ca = TlsCertificates.parseCertificates(bytes("tls/ca.crt")).single()
                setCertificateEntry("test-ca", ca)
            }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(trustStore)
            val context = SSLContext.getInstance("TLS")
            context.init(kmf.keyManagers, tmf.trustManagers, null)
            serverSocket = context.serverSocketFactory.createServerSocket(0, 50) as SSLServerSocket
            serverSocket.needClientAuth = needClientAuth
            thread = Thread {
                while (!closed) {
                    val socket = try {
                        serverSocket.accept() as javax.net.ssl.SSLSocket
                    } catch (_: SocketException) {
                        break
                    } catch (_: Exception) {
                        continue
                    }
                    try {
                        socket.soTimeout = 5_000
                        socket.startHandshake()
                        val input = socket.getInputStream()
                        val headers = readHeaders(input) ?: continue
                        val request = parseRequest(headers)
                        requests += request
                        if (request.headers["content-length"]?.toIntOrNull()?.let { it > 0 } == true) {
                            val length = request.headers["content-length"]!!.toInt()
                            var remaining = length
                            while (remaining > 0) {
                                val skip = input.skip(remaining.toLong()).toInt()
                                if (skip <= 0) break
                                remaining -= skip
                            }
                        }
                        val body = """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:">""" +
                            """<d:response><d:href>/dav/</d:href><d:propstat><d:prop>""" +
                            """<d:resourcetype><d:collection/></d:resourcetype></d:prop>""" +
                            """<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"""
                        val bodyBytes = body.toByteArray(Charsets.UTF_8)
                        val response = "HTTP/1.1 207 Multi-Status\r\n" +
                            "Content-Type: application/xml; charset=utf-8\r\n" +
                            "Content-Length: ${bodyBytes.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        socket.getOutputStream().write(response.toByteArray(Charsets.ISO_8859_1))
                        socket.getOutputStream().write(bodyBytes)
                        socket.getOutputStream().flush()
                    } catch (_: Exception) {
                        // Failed handshake / closed connection: keep serving.
                    } finally {
                        runCatching { socket.close() }
                    }
                }
            }.also { it.isDaemon = true; it.start() }
        }

        val port: Int get() = serverSocket.localPort
        val recorded: List<CapturedHttpRequest> get() = requests

        override fun close() {
            closed = true
            runCatching { serverSocket.close() }
            thread.join(2_000)
        }
    }

    private fun withTlsServer(needClientAuth: Boolean, block: (Int) -> Unit) {
        val server = TlsTestServer(needClientAuth)
        try {
            block(server.port)
        } finally {
            server.close()
        }
    }

    // ---- DAV-05 proxy routing + Basic 407 auth ------------------------------

    @Test
    fun httpProxyRoutesRequestUsesAbsoluteUriAndAnswers407BasicChallenge() {
        val proxy = LocalProxy(auth = "puser" to "ppass")
        try {
            val client = WebDavClient(
                "http://dav.example.invalid/dav",
                "alice", "serverpass",
                proxyType = "HTTP",
                proxyHost = "127.0.0.1",
                proxyPort = proxy.port,
                proxyUsername = "puser",
                proxyPassword = "ppass",
                connectTimeoutSeconds = 5,
                readTimeoutSeconds = 5,
            )
            assertNull(client.testConnectionDetailed())
            val requests = proxy.awaitRequests(2)
            val first = requests.first()
            val authed = requests.last()
            assertTrue(
                "request line was ${first.requestLine}",
                first.requestLine.startsWith("PROPFIND http://dav.example.invalid/dav/ HTTP/1.1"),
            )
            assertNull(first.headers["proxy-authorization"])
            assertEquals(
                Credentials.basic("puser", "ppass", Charsets.UTF_8),
                authed.headers["proxy-authorization"],
            )
            assertEquals(
                Credentials.basic("alice", "serverpass", Charsets.UTF_8),
                authed.headers["authorization"],
            )
            assertFalse(authed.headers["proxy-authorization"]!!.contains("serverpass"))
            assertFalse(authed.headers["authorization"]!!.contains("ppass"))
            // No HTTP/2 upgrade weirdness: request was routed through the proxy listener.
            assertTrue(proxy.connectionCount >= 1)
        } finally {
            proxy.close()
        }
    }

    @Test
    fun directProxyWithoutCredentialsIsRoutedWithoutProxyAuthHeader() {
        val proxy = LocalProxy(auth = null)
        try {
            val client = WebDavClient(
                "http://dav.example.invalid/dav",
                "alice", "serverpass",
                proxyType = "HTTP",
                proxyHost = "127.0.0.1",
                proxyPort = proxy.port,
                connectTimeoutSeconds = 5,
                readTimeoutSeconds = 5,
            )
            assertNull(client.testConnectionDetailed())
            val request = proxy.awaitRequests(1).single()
            assertTrue(request.requestLine.startsWith("PROPFIND http://dav.example.invalid/dav/ HTTP/1.1"))
            assertNull(request.headers["proxy-authorization"])
            assertNotNull(request.headers["authorization"])
        } finally {
            proxy.close()
        }
    }

    @Test
    fun tlsConnectionThroughHttpConnectProxyWorksWithCustomCa() {
        withTlsServer(needClientAuth = false) { tlsPort ->
            val proxy = ConnectProxy()
            try {
                val client = WebDavClient(
                    "https://localhost:$tlsPort/dav/",
                    "alice", "s3cret",
                    customCaPem = caPem(),
                    proxyType = "HTTP",
                    proxyHost = "127.0.0.1",
                    proxyPort = proxy.port,
                    connectTimeoutSeconds = 5,
                    readTimeoutSeconds = 5,
                )
                assertNull(client.testConnectionDetailed())
                val request = proxy.awaitRequests(1).single()
                assertTrue(
                    "request line was ${request.requestLine}",
                    request.requestLine.startsWith("CONNECT localhost:$tlsPort HTTP/1.1"),
                )
                assertNull(request.headers["proxy-authorization"])
            } finally {
                proxy.close()
            }
        }
    }

    private class ConnectProxy : Closeable {
        private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val requests = CopyOnWriteArrayList<CapturedHttpRequest>()
        @Volatile
        private var closed = false
        private val thread = Thread {
            while (!closed) {
                val client = try {
                    serverSocket.accept()
                } catch (_: SocketException) {
                    break
                } catch (_: Exception) {
                    continue
                }
                try {
                    client.soTimeout = 5_000
                    val input = client.getInputStream()
                    val headerText = readHeaders(input) ?: continue
                    val request = parseRequest(headerText)
                    requests += request
                    val parts = request.requestLine.split(" ")
                    val hostPort = parts.getOrNull(1).orEmpty().split(":")
                    val host = hostPort.firstOrNull().orEmpty()
                    val port = hostPort.getOrNull(1)?.toIntOrNull() ?: 443
                    val upstream = java.net.Socket()
                    upstream.connect(java.net.InetSocketAddress(host, port), 5_000)
                    client.getOutputStream().write(
                        "HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1),
                    )
                    client.getOutputStream().flush()
                    val down = Thread {
                        try {
                            upstream.getInputStream().copyTo(client.getOutputStream())
                            client.getOutputStream().flush()
                        } catch (_: Exception) {
                        } finally {
                            runCatching { client.close() }
                            runCatching { upstream.close() }
                        }
                    }.also { it.isDaemon = true; it.start() }
                    try {
                        input.copyTo(upstream.getOutputStream())
                        upstream.getOutputStream().flush()
                    } catch (_: Exception) {
                    } finally {
                        runCatching { upstream.shutdownOutput() }
                        down.join(2_000)
                        runCatching { upstream.close() }
                        runCatching { client.close() }
                    }
                } catch (_: Exception) {
                    runCatching { client.close() }
                }
            }
        }.also { it.isDaemon = true; it.start() }

        val port: Int get() = serverSocket.localPort

        fun awaitRequests(count: Int): List<CapturedHttpRequest> {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (requests.size < count && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue("expected $count requests, got ${requests.size}", requests.size >= count)
            return requests.toList()
        }

        override fun close() {
            closed = true
            runCatching { serverSocket.close() }
            thread.join(2_000)
        }
    }

    @Test
    fun socksProxyIsConfiguredAndInvalidProxyConfigsAreRejected() {
        val http = WebDavClient(
            "http://dav.example.invalid/dav", "u", "p",
            proxyType = "HTTP", proxyHost = "proxy.local", proxyPort = 3128,
            proxyUsername = "pu", proxyPassword = "ppw",
        )
        val httpClient = okHttpOf(http)
        assertEquals(Proxy.Type.HTTP, httpClient.proxy!!.type())
        val httpAddr = httpClient.proxy!!.address() as java.net.InetSocketAddress
        assertEquals("proxy.local", httpAddr.hostString)
        assertEquals(3128, httpAddr.port)

        val socks = WebDavClient(
            "http://dav.example.invalid/dav", "u", "p",
            proxyType = "SOCKS", proxyHost = "127.0.0.1", proxyPort = 1080,
        )
        assertEquals(Proxy.Type.SOCKS, okHttpOf(socks).proxy!!.type())

        for (bad in listOf(
            Triple("FTP", "127.0.0.1", 8080),
            Triple("HTTP", "", 8080),
            Triple("HTTP", "127.0.0.1", 0),
            Triple("HTTP", "127.0.0.1", 65536),
        )) {
            val e = assertThrows(IllegalArgumentException::class.java) {
                WebDavClient(
                    "http://dav.example.invalid/dav", "u", "p",
                    proxyType = bad.first, proxyHost = bad.second, proxyPort = bad.third,
                )
            }
            assertNotNull(e.message)
        }
        assertNotNull(ProxyConfig.validate("HTTP", "host", null))
        assertNull(ProxyConfig.validate(null, null, null, null))
        assertNotNull(ProxyConfig.validate(null, "stale-host", null, null))
    }

    private class LocalProxy(private val auth: Pair<String, String>?) : Closeable {
        private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val requests = CopyOnWriteArrayList<CapturedHttpRequest>()
        @Volatile
        private var closed = false
        @Volatile
        var connectionCount: Int = 0
            private set
        private val thread = Thread {
            while (!closed) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: SocketException) {
                    break
                } catch (_: Exception) {
                    continue
                }
                try {
                    connectionCount++
                    handle(socket)
                } catch (_: Exception) {
                    // Ignore and keep serving the next proxy request.
                } finally {
                    runCatching { socket.close() }
                }
            }
        }.also { it.isDaemon = true; it.start() }

        val port: Int get() = serverSocket.localPort

        private fun handle(socket: Socket) {
            socket.soTimeout = 5_000
            val input = socket.getInputStream()
            val headersText = readHeaders(input) ?: return
            val request = parseRequest(headersText)
            requests += request
            val responseBody = """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:">""" +
                """<d:response><d:href>/dav/</d:href><d:propstat><d:prop>""" +
                """<d:resourcetype><d:collection/></d:resourcetype></d:prop>""" +
                """<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"""
            val contentLength = request.headers["content-length"]?.toIntOrNull() ?: 0
            if (contentLength > 0) {
                var remaining = contentLength
                while (remaining > 0) {
                    val skipped = input.skip(remaining.toLong()).toInt()
                    if (skipped <= 0) break
                    remaining -= skipped
                }
            }
            val out = socket.getOutputStream()
            if (auth != null) {
                val expected = Credentials.basic(auth.first, auth.second, Charsets.UTF_8)
                val got = request.headers["proxy-authorization"]
                if (got != expected) {
                    out.write(
                        ("HTTP/1.1 407 Proxy Authentication Required\r\n" +
                            "Proxy-Authenticate: Basic realm=\"Test Proxy\"\r\n" +
                            "Content-Length: 0\r\nConnection: close\r\n\r\n")
                            .toByteArray(Charsets.ISO_8859_1),
                    )
                    out.flush()
                    return
                }
            }
            val bodyBytes = responseBody.toByteArray(Charsets.UTF_8)
            out.write(
                ("HTTP/1.1 207 Multi-Status\r\n" +
                    "Content-Type: application/xml; charset=utf-8\r\n" +
                    "Content-Length: ${bodyBytes.size}\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
            )
            out.write(bodyBytes)
            out.flush()
        }

        fun awaitRequests(count: Int): List<CapturedHttpRequest> {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (requests.size < count && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue("expected $count proxy requests, got ${requests.size}", requests.size >= count)
            return requests.toList()
        }

        override fun close() {
            closed = true
            runCatching { serverSocket.close() }
            thread.join(2_000)
        }
    }

    // ---- shared factory wiring (P1 fix 1) -----------------------------------

    @Test
    fun profileClientFactoryWiresEveryTransportTlsProxyAndSecretField() {
        val profile = ServerProfile(
            id = "p1",
            name = "NAS",
            baseUrl = "https://nas.local/dav",
            username = "alice",
            encryptedPassword = "enc-password",
            auth = WebDavAuth.DIGEST,
            pinnedCertSha256 = "ab".repeat(32),
            connectTimeoutSeconds = 11,
            readTimeoutSeconds = 22,
            writeTimeoutSeconds = 33,
            maxRequestAttempts = 4,
            expectContinue = true,
            http2Enabled = false,
            requireHttps = true,
            customCaPem = caPem(),
            encryptedClientP12 = "enc-p12",
            encryptedClientCertPassword = "enc-cert-pw",
            proxyType = "HTTP",
            proxyHost = "proxy.local",
            proxyPort = 8080,
            proxyUsername = "proxyuser",
            encryptedProxyPassword = "enc-proxy-pw",
        )
        val secrets = ServerSecrets(
            clientP12Base64 = clientP12Base64(),
            clientCertPassword = "clientpass",
            proxyPassword = "proxy-secret",
        )
        val config = WebDavClientConfig.fromProfile(profile, "server-password", secrets)
        assertEquals(profile.baseUrl, config.baseUrl)
        assertEquals(profile.username, config.username)
        assertEquals("server-password", config.password)
        assertEquals(profile.auth, config.auth)
        assertEquals(4, config.maxRequestAttempts)
        assertEquals(profile.pinnedCertSha256, config.pinnedCertSha256)
        assertEquals(11, config.connectTimeoutSeconds)
        assertEquals(22, config.readTimeoutSeconds)
        assertEquals(33, config.writeTimeoutSeconds)
        assertTrue(config.expectContinue)
        assertFalse(config.http2Enabled)
        assertTrue(config.requireHttps)
        assertEquals(profile.customCaPem, config.customCaPem)
        assertEquals(secrets.clientP12Base64, config.clientP12Base64)
        assertEquals(secrets.clientCertPassword, config.clientCertPassword)
        assertEquals(profile.proxyType, config.proxyType)
        assertEquals(profile.proxyHost, config.proxyHost)
        assertEquals(profile.proxyPort, config.proxyPort)
        assertEquals(profile.proxyUsername, config.proxyUsername)
        assertEquals(secrets.proxyPassword, config.proxyPassword)

        val client = WebDavClient.fromProfile(profile, "server-password", secrets)
        val http = okHttpOf(client)
        assertEquals(11_000, http.connectTimeoutMillis)
        assertEquals(22_000, http.readTimeoutMillis)
        assertEquals(33_000, http.writeTimeoutMillis)
        assertEquals(listOf(Protocol.HTTP_1_1), http.protocols)
        assertEquals(Proxy.Type.HTTP, http.proxy!!.type())
        val profileProxyAddr = http.proxy!!.address() as java.net.InetSocketAddress
        assertEquals("proxy.local", profileProxyAddr.hostString)
        assertEquals(8080, profileProxyAddr.port)
        // Pinned leaf is wired (pin takes precedence); client cert and proxy auth
        // were accepted by the SSL/proxy configuration.
        assertNotNull(http.sslSocketFactory)
        assertNotNull(http.proxyAuthenticator)
    }

}
