package com.webdavsync

import com.webdavsync.sync.EffectiveTransferConcurrency
import com.webdavsync.sync.FailurePolicy
import com.webdavsync.sync.TransferConcurrency
import com.webdavsync.sync.TransferConcurrencyRuleOverride
import com.webdavsync.sync.TransferConcurrencySettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferConcurrencyTest {

    @Test
    fun defaultsAreSequentialOneWorkerEachAndContinueOnFailure() {
        val settings = TransferConcurrencySettings()
        assertEquals(1, settings.uploadWorkers)
        assertEquals(1, settings.downloadWorkers)
        assertEquals(FailurePolicy.CONTINUE, settings.failurePolicy)
        val effective = TransferConcurrency.resolve(null, settings)
        assertEquals(EffectiveTransferConcurrency(1, 1, FailurePolicy.CONTINUE), effective)
        assertTrue(effective.isSequential)
        assertTrue(effective.isDefault)
        assertEquals(1, TransferConcurrency.DEFAULT_WORKERS)
        assertEquals(1, TransferConcurrency.MIN_WORKERS)
        assertEquals(4, TransferConcurrency.MAX_WORKERS)
        assertEquals(FailurePolicy.CONTINUE, TransferConcurrency.DEFAULT_FAILURE_POLICY)
    }

    @Test
    fun globalSettingsResolveAndOverridesInheritIndependently() {
        val settings = TransferConcurrencySettings(
            uploadWorkers = 3,
            downloadWorkers = 2,
            failurePolicy = FailurePolicy.FAIL_FAST,
        )
        val global = TransferConcurrency.resolve(null, settings)
        assertEquals(EffectiveTransferConcurrency(3, 2, FailurePolicy.FAIL_FAST), global)
        assertFalse(global.isSequential)
        assertFalse(global.isDefault)

        // All-null override inherits everything.
        val inherit = TransferConcurrency.resolve(TransferConcurrencyRuleOverride(), settings)
        assertEquals(global, inherit)

        // Partial overrides inherit the other fields.
        val uploadOnly = TransferConcurrency.resolve(
            TransferConcurrencyRuleOverride(uploadWorkers = 4),
            settings,
        )
        assertEquals(EffectiveTransferConcurrency(4, 2, FailurePolicy.FAIL_FAST), uploadOnly)
        val downloadOnly = TransferConcurrency.resolve(
            TransferConcurrencyRuleOverride(downloadWorkers = 1, failurePolicy = FailurePolicy.CONTINUE),
            settings,
        )
        assertEquals(EffectiveTransferConcurrency(3, 1, FailurePolicy.CONTINUE), downloadOnly)

        // Explicit 1 override beats a larger global value.
        val explicitOne = TransferConcurrency.resolve(
            TransferConcurrencyRuleOverride(uploadWorkers = 1, downloadWorkers = 1),
            settings,
        )
        assertEquals(EffectiveTransferConcurrency(1, 1, FailurePolicy.FAIL_FAST), explicitOne)
        assertTrue(explicitOne.isSequential)
        assertTrue(
            TransferConcurrency.resolve(
                TransferConcurrencyRuleOverride(failurePolicy = FailurePolicy.CONTINUE),
                settings,
            ).failurePolicy == FailurePolicy.CONTINUE,
        )
    }

    @Test
    fun valuesClampToBoundedRangeAndNeverBecomeUnbounded() {
        assertEquals(1, TransferConcurrency.clampWorkers(Int.MIN_VALUE))
        assertEquals(1, TransferConcurrency.clampWorkers(-5))
        assertEquals(1, TransferConcurrency.clampWorkers(0))
        assertEquals(1, TransferConcurrency.clampWorkers(1))
        assertEquals(4, TransferConcurrency.clampWorkers(4))
        assertEquals(4, TransferConcurrency.clampWorkers(5))
        assertEquals(4, TransferConcurrency.clampWorkers(99))
        assertEquals(4, TransferConcurrency.clampWorkers(Int.MAX_VALUE))

        assertEquals(1, TransferConcurrency.normalizeWorkers(null))
        assertEquals(1, TransferConcurrency.normalizeWorkers(0))
        assertEquals(4, TransferConcurrency.normalizeWorkers(100))
        assertEquals(3, TransferConcurrency.normalizeWorkers(3))

        // Resolver defensively clamps corrupt/out-of-range in-memory values.
        val clampedSettings = TransferConcurrency.resolve(
            TransferConcurrencyRuleOverride(downloadWorkers = -7),
            TransferConcurrencySettings(uploadWorkers = 99, downloadWorkers = 0),
        )
        assertEquals(4, clampedSettings.uploadWorkers)
        assertEquals(1, clampedSettings.downloadWorkers)
        for (u in listOf(Int.MIN_VALUE, -1, 0, 1, 4, 5, 1000)) {
            for (d in listOf(Int.MIN_VALUE, -1, 0, 1, 4, 5, 1000)) {
                val e = TransferConcurrency.resolve(
                    TransferConcurrencyRuleOverride(uploadWorkers = u, downloadWorkers = d),
                    TransferConcurrencySettings(),
                )
                assertTrue(e.uploadWorkers in 1..4)
                assertTrue(e.downloadWorkers in 1..4)
            }
        }
    }

    @Test
    fun corruptPersistedValuesNormalizeConservativelyForFutureCodec() {
        // Unknown/corrupt global values fail safe to 1, not max.
        assertNull(TransferConcurrency.sanitizePersistedOverride(5).also {})
        assertEquals(1, TransferConcurrency.sanitizePersistedGlobal(null))
        assertEquals(1, TransferConcurrency.sanitizePersistedGlobal(-1))
        assertEquals(1, TransferConcurrency.sanitizePersistedGlobal(0))
        assertEquals(1, TransferConcurrency.sanitizePersistedGlobal(5))
        assertEquals(1, TransferConcurrency.sanitizePersistedGlobal(99))
        assertEquals(2, TransferConcurrency.sanitizePersistedGlobal(2))
        assertEquals(4, TransferConcurrency.sanitizePersistedGlobal(4))
        // Corrupt/unknown rule overrides drop to null (inherit), per codec precedent.
        assertNull(TransferConcurrency.sanitizePersistedOverride(null))
        assertNull(TransferConcurrency.sanitizePersistedOverride(0))
        assertNull(TransferConcurrency.sanitizePersistedOverride(-3))
        assertNull(TransferConcurrency.sanitizePersistedOverride(5))
        assertNull(TransferConcurrency.sanitizePersistedOverride(99))
        assertEquals(3, TransferConcurrency.sanitizePersistedOverride(3))
    }

    @Test
    fun validationReportsBoundsForSettingsAndRuleOverrides() {
        assertEquals(emptyList<String>(), TransferConcurrency.validateSettings(TransferConcurrencySettings()))
        assertEquals(
            emptyList<String>(),
            TransferConcurrency.validateSettings(TransferConcurrencySettings(4, 1, FailurePolicy.FAIL_FAST)),
        )
        val badSettings = TransferConcurrency.validateSettings(
            TransferConcurrencySettings(uploadWorkers = 0, downloadWorkers = 5),
        )
        assertEquals(2, badSettings.size)
        assertTrue(badSettings.any { it.contains("Upload workers") })
        assertTrue(badSettings.any { it.contains("Download workers") })
        assertFalse(TransferConcurrency.isValidSettings(TransferConcurrencySettings(-1, 2)))
        assertTrue(TransferConcurrency.isValidSettings(TransferConcurrencySettings(1, 4)))

        assertEquals(
            emptyList<String>(),
            TransferConcurrency.validateRuleOverride(TransferConcurrencyRuleOverride()),
        )
        assertEquals(
            emptyList<String>(),
            TransferConcurrency.validateRuleOverride(
                TransferConcurrencyRuleOverride(uploadWorkers = 1, downloadWorkers = 4),
            ),
        )
        val badRule = TransferConcurrency.validateRuleOverride(
            TransferConcurrencyRuleOverride(
                uploadWorkers = -1,
                downloadWorkers = 10,
                failurePolicy = FailurePolicy.FAIL_FAST,
            ),
        )
        assertEquals(2, badRule.size)
        assertTrue(badRule.any { it.contains("upload worker override") })
        assertTrue(badRule.any { it.contains("download worker override") })
        assertFalse(
            TransferConcurrency.isValidRuleOverride(
                TransferConcurrencyRuleOverride(uploadWorkers = 0),
            ),
        )
        assertFalse(
            TransferConcurrency.isValidRuleOverride(
                TransferConcurrencyRuleOverride(downloadWorkers = 99),
            ),
        )
        assertTrue(TransferConcurrency.isValidRuleOverride(TransferConcurrencyRuleOverride()))
    }

    @Test
    fun formattingAndSummaryHelpersAreDeterministic() {
        assertEquals("Inherit", TransferConcurrency.formatWorkers(null))
        assertEquals("1 worker", TransferConcurrency.formatWorkers(1))
        assertEquals("2 workers", TransferConcurrency.formatWorkers(2))
        assertEquals("4 workers", TransferConcurrency.formatWorkers(4))
        // Out-of-range formatting normalizes conservatively into bounds.
        assertEquals("1 worker", TransferConcurrency.formatWorkers(0))
        assertEquals("4 workers", TransferConcurrency.formatWorkers(99))

        val effective = EffectiveTransferConcurrency(2, 3, FailurePolicy.FAIL_FAST)
        val expected = "Upload 2 workers · Download 3 workers · Fail fast"
        assertEquals(expected, TransferConcurrency.summary(effective))
        assertEquals(
            expected,
            TransferConcurrency.summary(
                TransferConcurrencyRuleOverride(uploadWorkers = 2, downloadWorkers = 3, failurePolicy = FailurePolicy.FAIL_FAST),
                TransferConcurrencySettings(),
            ),
        )
        assertEquals(
            "Upload 1 worker · Download 1 worker · Continue on failure",
            TransferConcurrency.ruleSummary(null, TransferConcurrencySettings()),
        )
        assertNotEquals(expected, TransferConcurrency.summary(EffectiveTransferConcurrency()))
        assertEquals(FailurePolicy.CONTINUE.label, "Continue on failure")
        assertEquals(FailurePolicy.FAIL_FAST.label, "Fail fast")
    }
}
