package com.webdavsync.sync

import com.webdavsync.data.ServerProfile
import com.webdavsync.data.WebDavAuth

/**
 * Complete wire/transport configuration for one [WebDavClient], built from a
 * [ServerProfile] or an unsaved server form. Keeping this single builder
 * guarantees connection tests, remote folder browsing, capability probes and
 * sync workers pass every profile field (transport, TLS, proxy, secrets).
 */
data class WebDavClientConfig(
    val baseUrl: String,
    val username: String,
    val password: String,
    val auth: WebDavAuth = WebDavAuth.BASIC,
    /** Total attempts incl. first (1..10; default 2). */
    val maxRequestAttempts: Int = DEFAULT_MAX_REQUEST_ATTEMPTS,
    /**
     * Per-client global HTTP 429 cooldown cap in seconds (0 disables;
     * clamped to 0..RetryAfter.MAX_SECONDS; default 60). Cooldown state is
     * process-memory only, per client, and not persisted.
     */
    val globalBackoffMaxSeconds: Long = RetryAfterTracker.DEFAULT_MAX_BACKOFF_SECONDS,
    val pinnedCertSha256: String = "",
    val connectTimeoutSeconds: Int = WebDavClient.DEFAULT_CONNECT_TIMEOUT_SECONDS,
    val readTimeoutSeconds: Int = WebDavClient.DEFAULT_READ_TIMEOUT_SECONDS,
    val writeTimeoutSeconds: Int = WebDavClient.DEFAULT_WRITE_TIMEOUT_SECONDS,
    val expectContinue: Boolean = false,
    val http2Enabled: Boolean = true,
    val requireHttps: Boolean = false,
    val customCaPem: String? = null,
    val clientP12Base64: String? = null,
    val clientCertPassword: String? = null,
    val proxyType: String? = null,
    val proxyHost: String? = null,
    val proxyPort: Int? = null,
    val proxyUsername: String? = null,
    val proxyPassword: String? = null,
    /**
     * XFER-04 file body transfer pacing in bytes/second (0 = unlimited;
     * clamped to 0..[Bandwidth.MAX_LIMIT_BYTES_PER_SEC]). Applies only to PUT
     * request bodies and GET response bodies; control requests are not
     * throttled. One client shares a limiter per direction across its streams.
     */
    val uploadLimitBytesPerSec: Long = 0L,
    val downloadLimitBytesPerSec: Long = 0L,
    /**
     * Runtime pause/cancel/system-stop controls + optional deterministic
     * clock/sleep for this client's shared bandwidth limiters. Defaults to an
     * inert real-time runtime so profile/form/connection-test clients keep
     * working; per-run production factories replace it with the engine's
     * TransferControl + coroutine-job checks.
     */
    val bandwidthRuntime: BandwidthRuntime = BandwidthRuntime.NONE,
) {
    fun create(): WebDavClient = WebDavClient(
        baseUrl = baseUrl,
        username = username,
        password = password,
        auth = auth,
        // WebDavClient's legacy parameter name is `retries`, but the retry
        // interceptor treats the value as the maximum TOTAL attempt count
        // (0/1 = single attempt, 2..10 = total attempts). Passing clamped
        // maxRequestAttempts (>=1) gives exact total-attempt semantics.
        retries = maxRequestAttempts.coerceIn(MIN_REQUEST_ATTEMPTS, MAX_REQUEST_ATTEMPTS),
        globalBackoffMaxSeconds = globalBackoffMaxSeconds,
        pinnedCertSha256 = pinnedCertSha256,
        connectTimeoutSeconds = connectTimeoutSeconds,
        readTimeoutSeconds = readTimeoutSeconds,
        writeTimeoutSeconds = writeTimeoutSeconds,
        expectContinue = expectContinue,
        http2Enabled = http2Enabled,
        requireHttps = requireHttps,
        customCaPem = customCaPem,
        clientP12Base64 = clientP12Base64,
        clientCertPassword = clientCertPassword,
        proxyType = proxyType,
        proxyHost = proxyHost,
        proxyPort = proxyPort,
        proxyUsername = proxyUsername,
        proxyPassword = proxyPassword,
        uploadLimitBytesPerSec = uploadLimitBytesPerSec.coerceIn(0L, Bandwidth.MAX_LIMIT_BYTES_PER_SEC),
        downloadLimitBytesPerSec = downloadLimitBytesPerSec.coerceIn(0L, Bandwidth.MAX_LIMIT_BYTES_PER_SEC),
        bandwidthClockNanos = bandwidthRuntime.clockNanos,
        bandwidthSleepNanos = bandwidthRuntime.sleepNanos,
        bandwidthReleased = bandwidthRuntime.released,
        bandwidthCancelled = bandwidthRuntime.cancelled,
    )

    companion object {
        const val MIN_REQUEST_ATTEMPTS = 1
        const val MAX_REQUEST_ATTEMPTS = 10
        const val DEFAULT_MAX_REQUEST_ATTEMPTS = 2

        /**
         * Maps every persisted profile field (transport, TLS, proxy and
         * already-decrypted optional secrets) into client settings.
         */
        fun fromProfile(
            profile: ServerProfile,
            password: String,
            secrets: ServerSecrets = ServerSecrets(),
        ): WebDavClientConfig = WebDavClientConfig(
            baseUrl = profile.baseUrl,
            username = profile.username,
            password = password,
            auth = profile.auth,
            maxRequestAttempts = profile.maxRequestAttempts.coerceIn(
                MIN_REQUEST_ATTEMPTS,
                MAX_REQUEST_ATTEMPTS,
            ),
            pinnedCertSha256 = profile.pinnedCertSha256,
            connectTimeoutSeconds = profile.connectTimeoutSeconds.coerceIn(
                WebDavClient.MIN_TIMEOUT_SECONDS,
                WebDavClient.MAX_TIMEOUT_SECONDS,
            ),
            readTimeoutSeconds = profile.readTimeoutSeconds.coerceIn(
                WebDavClient.MIN_TIMEOUT_SECONDS,
                WebDavClient.MAX_TIMEOUT_SECONDS,
            ),
            writeTimeoutSeconds = profile.writeTimeoutSeconds.coerceIn(
                WebDavClient.MIN_TIMEOUT_SECONDS,
                WebDavClient.MAX_TIMEOUT_SECONDS,
            ),
            expectContinue = profile.expectContinue,
            http2Enabled = profile.http2Enabled,
            requireHttps = profile.requireHttps,
            customCaPem = profile.customCaPem,
            clientP12Base64 = secrets.clientP12Base64,
            clientCertPassword = secrets.clientCertPassword,
            proxyType = profile.proxyType,
            proxyHost = profile.proxyHost,
            proxyPort = profile.proxyPort,
            proxyUsername = profile.proxyUsername,
            proxyPassword = secrets.proxyPassword,
        )
    }
}
