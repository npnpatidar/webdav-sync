package com.webdavsync

import com.webdavsync.sync.SyncCollection
import com.webdavsync.sync.SyncCollectionFallbackReason
import com.webdavsync.sync.SyncCollectionLimits
import com.webdavsync.sync.SyncCollectionReportResult
import com.webdavsync.sync.SyncLevel
import com.webdavsync.sync.SyncTokenFetchResult
import com.webdavsync.sync.SyncTokenUnavailableReason
import com.webdavsync.sync.WebDavClient
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * DAV-02 S6 live-server integration test (opt-in, read-only). Skipped unless
 * all three dedicated env vars are set:
 *
 *   WEBDAV_TEST_SYNC_COLLECTION_URL=https://dav.example.com/remote.php/dav/files/alice/ \
 *   WEBDAV_TEST_SYNC_COLLECTION_USER=alice \
 *   WEBDAV_TEST_SYNC_COLLECTION_PASSWORD=secret \
 *   ./gradlew :app:testDebugUnitTest --tests '*LiveSyncCollectionTest*'
 *
 * The dedicated variables are intentionally separate from
 * `WEBDAV_TEST_URL`/`USER`/`PASSWORD` used by [LiveWebDavTest]: a default
 * rclone server does not support RFC 6578 REPORT (it maps to an unsupported
 * protocol/405 fallback), so this test normally stays skipped. It never
 * logs the URL, username, password, sync tokens or remote paths, and it
 * performs only the read-only token PROPFIND and REPORT sync-collection
 * (no PUT/DELETE/uploads).
 *
 * Only an explicitly unsupported server skips via JUnit assumption: token
 * PROPFIND `PROPERTY_UNSUPPORTED` (no DAV:sync-token property support) and
 * REPORT `UNSUPPORTED_PROTOCOL`/HTTP 405/501 (rclone's unsupported map).
 * Malformed/invalid token responses, protocol/parse failures and any other
 * fallback/HTTP/network error fail the test instead of masking a broken
 * compliant server.
 */
class LiveSyncCollectionTest {

    @Test
    fun reportSyncCollectionRoundTripOnCompliantServer() {
        val url = System.getenv("WEBDAV_TEST_SYNC_COLLECTION_URL")
        val user = System.getenv("WEBDAV_TEST_SYNC_COLLECTION_USER")
        val password = System.getenv("WEBDAV_TEST_SYNC_COLLECTION_PASSWORD")
        assumeTrue(
            "live sync-collection test skipped: set WEBDAV_TEST_SYNC_COLLECTION_URL, " +
                "WEBDAV_TEST_SYNC_COLLECTION_USER and WEBDAV_TEST_SYNC_COLLECTION_PASSWORD",
            !url.isNullOrBlank() && !user.isNullOrBlank() && !password.isNullOrBlank(),
        )
        val client = WebDavClient(url!!.trimEnd('/'), user!!, password!!)

        // Token-first read-only Depth-0 PROPFIND (never sends REPORT).
        val token = when (val tokenResult = client.fetchSyncToken("")) {
            is SyncTokenFetchResult.Available -> tokenResult.token
            is SyncTokenFetchResult.Unavailable -> {
                if (tokenResult.reason == SyncTokenUnavailableReason.PROPERTY_UNSUPPORTED) {
                    assumeTrue(
                        "live sync-collection test skipped: server does not expose DAV:sync-token " +
                            "(property unsupported, HTTP ${tokenResult.httpStatus})",
                        false,
                    )
                    return
                }
                fail(
                    "live sync-collection test failed: unexpected sync-token result " +
                        "(${tokenResult.reason}, HTTP ${tokenResult.httpStatus})",
                )
                return
            }
        }

        // Incremental REPORT from the just-fetched token; an unchanged
        // collection should return a valid 207 sync-collection multistatus.
        val reportResult = client.reportSyncCollection(
            remoteRelativePath = "",
            syncToken = token,
            syncLevel = SyncLevel.ONE,
            limit = null,
            initialSync = false,
            limits = SyncCollectionLimits(),
            origin = null,
        )
        val parsed = when (reportResult) {
            is SyncCollectionReportResult.Multistatus -> reportResult.response
            is SyncCollectionReportResult.Fallback -> {
                val reason = reportResult.reason
                val status = reportResult.httpStatus
                if (reason == SyncCollectionFallbackReason.UNSUPPORTED_PROTOCOL ||
                    status == 405 || status == 501
                ) {
                    assumeTrue(
                        "live sync-collection test skipped: server rejects REPORT sync-collection " +
                            "($reason, HTTP $status)",
                        false,
                    )
                    return
                }
                fail(
                    "live sync-collection test failed: unexpected REPORT fallback " +
                        "($reason, HTTP $status)",
                )
                return
            }
        }
        assertTrue(
            "sync-collection response did not parse: ${parsed.error?.code}",
            parsed.ok,
        )
        assertFalse(
            "sync-collection response requires fallback: ${parsed.error?.code}",
            parsed.requiresFallback,
        )
        assertNull(parsed.error)
        assertTrue(parsed.syncTokenPresent)
        assertNotNull(parsed.nextSyncToken)
        assertTrue(SyncCollection.isValidSyncToken(parsed.nextSyncToken!!))
        assertTrue("sync-collection response was not complete", parsed.complete)
    }
}
