package com.webdavsync

import com.webdavsync.sync.SyncCollection
import com.webdavsync.sync.SyncCollectionLimits
import com.webdavsync.sync.SyncCollectionReportResult
import com.webdavsync.sync.SyncLevel
import com.webdavsync.sync.SyncTokenFetchResult
import com.webdavsync.sync.WebDavClient
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
 * rclone server does not advertise `DAV:sync-collection` or support RFC 6578
 * REPORT (it answers 405), so this test normally stays skipped. It never
 * logs the URL, username, password, sync tokens or remote paths, and it
 * performs only the read-only token PROPFIND and REPORT sync-collection
 * (no PUT/DELETE/uploads).
 *
 * Point it at an RFC 6578-capable server (for example Nextcloud/SabreDAV):
 * expects a valid token and a positive multistatus parse. Servers that do
 * not expose a sync-token/REPORT (such as rclone) skip via JUnit assumption.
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
        val tokenResult = client.fetchSyncToken("")
        if (tokenResult !is SyncTokenFetchResult.Available) {
            val reason = (tokenResult as SyncTokenFetchResult.Unavailable).reason
            assumeTrue(
                "live sync-collection test skipped: server does not expose DAV:sync-token ($reason)",
                false,
            )
            return
        }
        val token = tokenResult.token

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
        if (reportResult is SyncCollectionReportResult.Fallback) {
            assumeTrue(
                "live sync-collection test skipped: server rejects REPORT sync-collection " +
                    "(${reportResult.reason})",
                false,
            )
            return
        }
        val parsed = (reportResult as SyncCollectionReportResult.Multistatus).response
        assertTrue(
            "sync-collection response did not parse: ${parsed.error?.code}",
            parsed.ok,
        )
        assertNull(parsed.error)
        assertTrue(parsed.syncTokenPresent)
        assertNotNull(parsed.nextSyncToken)
        assertTrue(SyncCollection.isValidSyncToken(parsed.nextSyncToken!!))
        assertTrue("sync-collection response was not complete", parsed.complete)
    }
}
