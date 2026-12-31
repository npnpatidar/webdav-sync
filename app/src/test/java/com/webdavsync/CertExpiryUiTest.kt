package com.webdavsync

import com.webdavsync.sync.CertificateInfo
import com.webdavsync.sync.TlsCertificates
import com.webdavsync.ui.CertExpiryResult
import com.webdavsync.ui.CertExpiryStatus
import com.webdavsync.ui.CertExpiryUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class CertExpiryUiTest {

    private val day = CertExpiryUi.MILLIS_PER_DAY
    private val now = 1_800_000_000_000L

    private fun resourceBytes(name: String): ByteArray =
        javaClass.classLoader!!.getResourceAsStream(name)!!.use { it.readBytes() }

    private fun resourceText(name: String): String = resourceBytes(name).toString(Charsets.UTF_8)

    private fun info(
        subject: String,
        issuer: String,
        notAfterEpochMs: Long,
        notBeforeEpochMs: Long = notAfterEpochMs - 365 * day,
    ) = CertificateInfo(
        subject = subject,
        issuer = issuer,
        notBeforeEpochMs = notBeforeEpochMs,
        notAfterEpochMs = notAfterEpochMs,
        sha256Fingerprint = "0".repeat(64),
    )

    private fun fixtureInfo(name: String): CertificateInfo =
        TlsCertificates.parseCertificates(resourceBytes(name)).single()
            .let(TlsCertificates::certificateInfo)

    @Test
    fun thresholdBoundariesDayCountsAndClockInjection() {
        val exactThreshold = CertExpiryUi.evaluateCertificateInfo(
            info("CN=leaf", "CN=leaf", now + 30 * day),
            nowMs = now,
        )
        assertEquals(CertExpiryStatus.EXPIRING_SOON, exactThreshold.status)
        assertEquals(30, exactThreshold.daysRemaining)
        assertTrue(exactThreshold.hasWarning)

        val justOutsideThreshold = CertExpiryUi.evaluateCertificateInfo(
            info("CN=leaf", "CN=leaf", now + 30 * day + 1),
            nowMs = now,
        )
        assertEquals(CertExpiryStatus.OK, justOutsideThreshold.status)
        assertEquals(31, justOutsideThreshold.daysRemaining)
        assertFalse(justOutsideThreshold.hasWarning)

        val justBeforeExpiry = CertExpiryUi.evaluateCertificateInfo(
            info("CN=leaf", "CN=leaf", now + 1),
            nowMs = now,
        )
        assertEquals(CertExpiryStatus.EXPIRING_SOON, justBeforeExpiry.status)
        assertEquals(1, justBeforeExpiry.daysRemaining)

        val atExpiry = CertExpiryUi.evaluateCertificateInfo(
            info("CN=leaf", "CN=leaf", now),
            nowMs = now,
        )
        assertEquals(CertExpiryStatus.EXPIRED, atExpiry.status)
        assertNull(atExpiry.daysRemaining)
        assertEquals(now, atExpiry.expiresAtEpochMs)
        assertTrue(atExpiry.hasWarning)

        val alreadyExpired = CertExpiryUi.evaluateCertificateInfo(
            info("CN=leaf", "CN=leaf", now - 1),
            nowMs = now,
        )
        assertEquals(CertExpiryStatus.EXPIRED, alreadyExpired.status)

        // Clock injection moves the same certificate between OK/soon/expired.
        val cert = info("CN=leaf", "CN=leaf", now + 100 * day)
        assertEquals(
            CertExpiryStatus.OK,
            CertExpiryUi.evaluateCertificateInfo(cert, nowMs = now).status,
        )
        assertEquals(
            CertExpiryStatus.EXPIRING_SOON,
            CertExpiryUi.evaluateCertificateInfo(cert, nowMs = now + 95 * day).status,
        )
        assertEquals(
            CertExpiryStatus.EXPIRED,
            CertExpiryUi.evaluateCertificateInfo(cert, nowMs = now + 101 * day).status,
        )

        // Configurable threshold and safe bounds for unusual thresholds/clocks.
        val fiveDays = info("CN=leaf", "CN=leaf", now + 5 * day)
        assertEquals(
            CertExpiryStatus.OK,
            CertExpiryUi.evaluateCertificateInfo(fiveDays, now, expirySoonDays = 3).status,
        )
        assertEquals(
            CertExpiryStatus.EXPIRING_SOON,
            CertExpiryUi.evaluateCertificateInfo(fiveDays, now, expirySoonDays = 5).status,
        )
        assertEquals(
            CertExpiryStatus.OK,
            CertExpiryUi.evaluateCertificateInfo(fiveDays, now, expirySoonDays = -10).status,
        )
        val farFuture = CertExpiryUi.evaluateCertificateInfo(
            info("CN=leaf", "CN=leaf", Long.MAX_VALUE, notBeforeEpochMs = 0L),
            nowMs = 0L,
        )
        assertEquals(CertExpiryStatus.OK, farFuture.status)
        assertEquals(Int.MAX_VALUE, farFuture.daysRemaining)
    }

    @Test
    fun parsesPemDerAndBase64ExpiryWithFixtureCerts() {
        val ca = fixtureInfo("tls/ca.crt")
        val nearExpiry = ca.notAfterEpochMs - 5 * day

        val pem = CertExpiryUi.evaluatePem(resourceText("tls/ca.crt"), nowMs = nearExpiry)
        assertEquals(CertExpiryStatus.EXPIRING_SOON, pem.status)
        assertEquals(5, pem.daysRemaining)
        assertEquals(ca.notAfterEpochMs, pem.expiresAtEpochMs)
        assertEquals(1, pem.certificateCount)
        assertTrue(pem.hasWarning)

        val pemOk = CertExpiryUi.evaluatePem(
            resourceText("tls/ca.crt"),
            nowMs = ca.notAfterEpochMs - 31 * day,
        )
        assertEquals(CertExpiryStatus.OK, pemOk.status)
        assertEquals(31, pemOk.daysRemaining)

        val pemExpired = CertExpiryUi.evaluatePem(
            resourceText("tls/ca.crt"),
            nowMs = ca.notAfterEpochMs,
        )
        assertEquals(CertExpiryStatus.EXPIRED, pemExpired.status)

        val der = CertExpiryUi.evaluateDer(resourceBytes("tls/ca.der"), nowMs = nearExpiry)
        assertEquals(CertExpiryStatus.EXPIRING_SOON, der.status)
        assertEquals(5, der.daysRemaining)
        assertEquals(ca.notAfterEpochMs, der.expiresAtEpochMs)

        val base64 = Base64.getEncoder().encodeToString(resourceBytes("tls/ca.der"))
        val fromBase64 = CertExpiryUi.evaluateBase64(base64, nowMs = nearExpiry)
        assertEquals(CertExpiryStatus.EXPIRING_SOON, fromBase64.status)
        assertEquals(ca.notAfterEpochMs, fromBase64.expiresAtEpochMs)

        val expiredFixture = fixtureInfo("tls/expired-server.crt")
        val expiredResult = CertExpiryUi.evaluatePem(
            resourceText("tls/expired-server.crt"),
            nowMs = now,
        )
        assertEquals(CertExpiryStatus.EXPIRED, expiredResult.status)
        assertEquals(expiredFixture.notAfterEpochMs, expiredResult.expiresAtEpochMs)
        assertTrue(expiredResult.hasWarning)

        val futureFixture = fixtureInfo("tls/future-server.crt")
        assertEquals(
            CertExpiryStatus.OK,
            CertExpiryUi.evaluatePem(resourceText("tls/future-server.crt"), nowMs = now).status,
        )
        assertEquals(
            CertExpiryStatus.EXPIRED,
            CertExpiryUi.evaluatePem(
                resourceText("tls/future-server.crt"),
                nowMs = futureFixture.notAfterEpochMs,
            ).status,
        )
    }

    @Test
    fun malformedAndBlankInputsNeverThrow() {
        fun assertUnknown(result: CertExpiryResult) {
            assertEquals(CertExpiryStatus.UNKNOWN, result.status)
            assertEquals(0, result.certificateCount)
            assertFalse(result.hasWarning)
            assertNull(CertExpiryUi.warningMessage(result, CertExpiryUi.LABEL_CUSTOM_CA))
        }

        fun assertUnparseable(result: CertExpiryResult) {
            assertEquals(CertExpiryStatus.UNPARSEABLE, result.status)
            assertFalse(result.hasWarning)
            assertNull(CertExpiryUi.warningMessage(result, CertExpiryUi.LABEL_CUSTOM_CA))
        }

        assertUnknown(CertExpiryUi.evaluatePem(""))
        assertUnknown(CertExpiryUi.evaluatePem("   \n"))
        assertUnknown(CertExpiryUi.evaluateDer(ByteArray(0)))
        assertUnknown(CertExpiryUi.evaluateBase64(" \t "))
        assertUnknown(CertExpiryUi.evaluateCustomCaPem(null))
        assertUnknown(CertExpiryUi.evaluateCustomCaPem("  "))
        assertUnknown(CertExpiryUi.evaluateCustomCaInfo(null))
        assertUnknown(CertExpiryUi.evaluateCustomCaInfo(emptyList()))
        assertUnknown(CertExpiryUi.evaluateLeafInfo(null))
        assertUnknown(CertExpiryUi.evaluateLeafInfo(emptyList()))
        assertUnknown(CertExpiryUi.evaluateClientP12(null, "password"))
        assertUnknown(CertExpiryUi.evaluateClientP12("   ", "password"))

        assertUnparseable(CertExpiryUi.evaluatePem("not a certificate"))
        assertUnparseable(
            CertExpiryUi.evaluatePem(
                "-----BEGIN CERTIFICATE-----\nnot-base64\n-----END CERTIFICATE-----",
            ),
        )
        assertUnparseable(CertExpiryUi.evaluateDer(byteArrayOf(1, 2, 3, 4)))
        assertUnparseable(CertExpiryUi.evaluateBase64("!!!not-base64!!!"))
        assertUnparseable(CertExpiryUi.evaluateCustomCaPem("definitely not a certificate"))
        assertUnparseable(CertExpiryUi.evaluateClientP12("!!!not-base64!!!", "pass"))

        val validP12 = Base64.getEncoder().encodeToString(resourceBytes("tls/client.p12"))
        assertUnparseable(CertExpiryUi.evaluateClientP12(validP12, "wrong-password"))
    }

    @Test
    fun customCaUsesEarliestExpiryAndClientChainUsesLeaf() {
        val root = info("CN=Root", "CN=Root", now + 10 * day)
        val intermediate = info("CN=Intermediate", "CN=Root", now + 200 * day)
        val leaf = info("CN=Leaf", "CN=Intermediate", now + 100 * day)
        val chain = listOf(root, intermediate, leaf)

        assertEquals(leaf, CertExpiryUi.selectLeafInfo(chain))
        assertEquals(leaf, CertExpiryUi.selectLeafInfo(chain.reversed()))
        assertEquals(root, CertExpiryUi.selectLeafInfo(listOf(root)))

        val leafResult = CertExpiryUi.evaluateLeafInfo(chain, nowMs = now)
        assertEquals(CertExpiryStatus.OK, leafResult.status)
        assertEquals(100, leafResult.daysRemaining)
        assertEquals(3, leafResult.certificateCount)
        assertEquals("CN=Leaf", leafResult.subject)
        assertFalse(leafResult.hasWarning)

        val reversedLeaf = CertExpiryUi.evaluateLeafInfo(chain.reversed(), nowMs = now)
        assertEquals("CN=Leaf", reversedLeaf.subject)
        assertEquals(CertExpiryStatus.OK, reversedLeaf.status)

        val caResult = CertExpiryUi.evaluateCustomCaInfo(chain, nowMs = now)
        assertEquals(CertExpiryStatus.EXPIRING_SOON, caResult.status)
        assertEquals(10, caResult.daysRemaining)
        assertEquals(3, caResult.certificateCount)
        assertEquals("CN=Root", caResult.subject)
        assertTrue(caResult.hasWarning)

        // A CA bundle containing an already-expired certificate warns even when
        // another certificate in the bundle is still valid.
        val combined = resourceText("tls/ca.crt") + "\n" + resourceText("tls/expired-server.crt")
        val combinedResult = CertExpiryUi.evaluateCustomCaPem(combined, nowMs = now)
        assertEquals(CertExpiryStatus.EXPIRED, combinedResult.status)
        assertEquals(2, combinedResult.certificateCount)

        // PKCS#12 chain: leaf metadata is selected and expiry is evaluated.
        val p12 = Base64.getEncoder().encodeToString(resourceBytes("tls/client.p12"))
        val p12Infos = TlsCertificates.clientCertificateInfo(p12, "clientpass")
        assertEquals(2, p12Infos.size)
        val p12Near = p12Infos.first().notAfterEpochMs - 7 * day
        val p12Result = CertExpiryUi.evaluateClientP12(p12, "clientpass", nowMs = p12Near)
        assertEquals(CertExpiryStatus.EXPIRING_SOON, p12Result.status)
        assertEquals(7, p12Result.daysRemaining)
        assertEquals(2, p12Result.certificateCount)
        assertEquals(p12Infos.first().subject, p12Result.subject)
        assertTrue(p12Result.hasWarning)
    }

    @Test
    fun warningMessagesOnlyForActionableStatesAndAreSafe() {
        val expiringOne = CertExpiryUi.evaluateCertificateInfo(
            info("CN=leaf", "CN=leaf", now + day),
            nowMs = now,
        )
        val oneDay = CertExpiryUi.warningMessage(expiringOne, CertExpiryUi.LABEL_CLIENT_CERTIFICATE)
        assertNotNull(oneDay)
        assertTrue(oneDay!!.contains("Client certificate expires in 1 day "))
        assertFalse(oneDay.contains("1 days"))
        assertTrue(oneDay.contains("Server settings"))

        val expiringFive = CertExpiryUi.evaluateCertificateInfo(
            info("CN=leaf", "CN=leaf", now + 5 * day),
            nowMs = now,
        )
        val fiveDays = CertExpiryUi.warningMessage(expiringFive, CertExpiryUi.LABEL_CUSTOM_CA)
        assertTrue(fiveDays!!.contains("Custom CA certificate expires in 5 days"))
        assertTrue(fiveDays.contains("Server settings"))

        val expired = CertExpiryUi.evaluateCertificateInfo(
            info("CN=leaf", "CN=leaf", now - day),
            nowMs = now,
        )
        val expiredMessage = CertExpiryUi.warningMessage(expired, CertExpiryUi.LABEL_CUSTOM_CA)
        assertTrue(expiredMessage!!.contains("Custom CA certificate expired on "))
        assertTrue(expiredMessage.contains("Server settings"))

        val ok = CertExpiryUi.evaluateCertificateInfo(
            info("CN=leaf", "CN=leaf", now + 100 * day),
            nowMs = now,
        )
        assertNull(CertExpiryUi.warningMessage(ok, CertExpiryUi.LABEL_CUSTOM_CA))
        assertNull(
            CertExpiryUi.warningMessage(
                CertExpiryResult(CertExpiryStatus.UNPARSEABLE),
                CertExpiryUi.LABEL_CLIENT_CERTIFICATE,
            ),
        )
        assertNull(
            CertExpiryUi.warningMessage(
                CertExpiryResult(CertExpiryStatus.UNKNOWN),
                CertExpiryUi.LABEL_CLIENT_CERTIFICATE,
            ),
        )
    }

    @Test
    fun pinnedFingerprintOnlyIsUnknownWithNoWarning() {
        val pinned = CertExpiryUi.evaluatePinnedCertificate("ab".repeat(32), nowMs = now)
        assertEquals(CertExpiryStatus.UNKNOWN, pinned.status)
        assertFalse(pinned.hasWarning)
        assertNull(pinned.expiresAtEpochMs)
        assertNull(pinned.daysRemaining)
        assertNull(CertExpiryUi.warningMessage(pinned, CertExpiryUi.LABEL_PINNED_CERTIFICATE))

        val blank = CertExpiryUi.evaluatePinnedCertificate("", nowMs = now)
        assertEquals(CertExpiryStatus.UNKNOWN, blank.status)
    }
}
