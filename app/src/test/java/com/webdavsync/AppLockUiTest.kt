package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.sync.AppLockPolicy
import com.webdavsync.sync.AppLockSettings
import com.webdavsync.sync.LockMethod
import com.webdavsync.ui.AppLockController
import com.webdavsync.ui.SecurityUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLockUiTest {

    private fun enabledAppSettings(
        timeout: Int = 60,
        lockOnScreenOff: Boolean = false,
    ) = AppSettings(
        appLockEnabled = true,
        appLockTimeoutSeconds = timeout,
        appLockOnScreenOff = lockOnScreenOff,
    )

    private fun controller(
        settings: AppSettings = enabledAppSettings(),
        deviceSecure: Boolean = true,
    ): AppLockController = AppLockController.fromAppSettings(settings, deviceSecure)

    @Test
    fun timeoutOptionsUseAllowedPolicyValuesAndHumanLabels() {
        assertEquals(listOf(0, 15, 30, 60, 120, 300), SecurityUi.APP_LOCK_TIMEOUT_SECONDS)
        assertEquals(AppLockPolicy.ALLOWED_TIMEOUT_SECONDS, SecurityUi.APP_LOCK_TIMEOUT_SECONDS)
        assertEquals(
            listOf(
                0 to "Immediate",
                15 to "15s",
                30 to "30s",
                60 to "1m",
                120 to "2m",
                300 to "5m",
            ),
            SecurityUi.appLockTimeoutOptions(),
        )
        assertEquals("Immediate", SecurityUi.appLockTimeoutLabel(0))
        assertEquals("5m", SecurityUi.appLockTimeoutLabel(300))
        assertTrue(SecurityUi.appLockTimeoutLabel(45).contains("invalid"))
        assertEquals("Off", SecurityUi.appLockSummary(AppSettings()))
        val summary = SecurityUi.appLockSummary(enabledAppSettings(15, lockOnScreenOff = true))
        assertTrue(summary.startsWith("On"))
        assertTrue(summary.contains("15s"))
        assertTrue(summary.contains("screen off"))
    }

    @Test
    fun mapsSettingsToDeviceCredentialMethodWithoutPersistingInAppPin() {
        val disabled = SecurityUi.toAppLockSettings(AppSettings())
        assertFalse(disabled.enabled)
        assertEquals(LockMethod.NONE, disabled.method)
        assertTrue(disabled.isValid())

        val enabled = SecurityUi.toAppLockSettings(enabledAppSettings(30, lockOnScreenOff = true))
        assertTrue(enabled.enabled)
        assertEquals(LockMethod.BIOMETRIC_OR_PIN, enabled.method)
        assertEquals(30, enabled.timeoutSeconds)
        assertTrue(enabled.lockOnScreenOff)
        assertTrue(enabled.isValid())

        val invalidTimeout = SecurityUi.toAppLockSettings(enabledAppSettings(timeout = 45))
        assertFalse(invalidTimeout.validate().valid)
        assertTrue(invalidTimeout.validate().errors.any { it.contains("Timeout") })
    }

    @Test
    fun validationRequiresDeviceScreenLockToEnableAndValidTimeout() {
        assertTrue(SecurityUi.canEnableAppLock(true))
        assertFalse(SecurityUi.canEnableAppLock(false))
        assertTrue(SecurityUi.validateAppLock(false, 60, false, deviceSecure = false).isEmpty())
        assertTrue(SecurityUi.validateAppLock(true, 60, false, deviceSecure = true).isEmpty())
        assertTrue(SecurityUi.validateAppLock(true, 0, true, deviceSecure = true).isEmpty())

        val insecureErrors = SecurityUi.validateAppLock(true, 60, false, deviceSecure = false)
        assertTrue(insecureErrors.contains("${SecurityUi.DEVICE_INSECURE_GUIDANCE}."))

        val timeoutErrors = SecurityUi.validateAppLock(true, 45, false, deviceSecure = true)
        assertTrue(timeoutErrors.any { it.contains("Timeout") })
        val disabledTimeoutErrors = SecurityUi.validateAppLock(false, 45, false, deviceSecure = true)
        assertTrue(disabledTimeoutErrors.any { it.contains("Timeout") })
        assertEquals(
            2,
            SecurityUi.validateAppLock(true, 45, false, deviceSecure = false).size,
        )
    }

    @Test
    fun securitySettingsShortcutSelectsSecurityWithFallbackToSettings() {
        assertEquals(
            "android.settings.SECURITY_SETTINGS",
            SecurityUi.SECURITY_SETTINGS_ACTION,
        )
        assertEquals("android.settings.SETTINGS", SecurityUi.APP_SETTINGS_ACTION)
        assertEquals(
            listOf(
                SecurityUi.SECURITY_SETTINGS_ACTION,
                SecurityUi.APP_SETTINGS_ACTION,
            ),
            SecurityUi.securitySettingsActions(securitySettingsResolvable = true),
        )
        assertEquals(
            listOf(SecurityUi.APP_SETTINGS_ACTION),
            SecurityUi.securitySettingsActions(securitySettingsResolvable = false),
        )
        assertTrue(SecurityUi.OPEN_SECURITY_SETTINGS_LABEL.contains("security", ignoreCase = true))
    }

    @Test
    fun lockGateGuidanceOffersSettingsShortcutAndNeverBypassesFailClosedStates() {
        val ready = SecurityUi.appLockGateState(deviceSecure = true, configValid = true)
        assertTrue(ready.showUnlock)
        assertNull(ready.guidance)
        assertFalse(ready.showSettingsShortcut)

        val insecure = SecurityUi.appLockGateState(deviceSecure = false, configValid = true)
        assertFalse(insecure.showUnlock)
        assertTrue(insecure.showSettingsShortcut)
        assertTrue(insecure.guidance!!.contains("screen PIN"))
        assertTrue(insecure.guidance!!.contains("system settings"))

        val invalid = SecurityUi.appLockGateState(deviceSecure = true, configValid = false)
        assertFalse(invalid.showUnlock)
        assertTrue(invalid.showSettingsShortcut)
        assertTrue(invalid.guidance!!.contains("invalid", ignoreCase = true))
        assertTrue(invalid.guidance!!.contains("stays locked"))

        val bothInsecureAndInvalid = SecurityUi.appLockGateState(
            deviceSecure = false,
            configValid = false,
        )
        assertFalse(bothInsecureAndInvalid.showUnlock)
        assertTrue(bothInsecureAndInvalid.showSettingsShortcut)
        assertTrue(bothInsecureAndInvalid.guidance!!.contains("invalid", ignoreCase = true))
        assertTrue(bothInsecureAndInvalid.guidance!!.contains("screen PIN"))

        // Policy still refuses to unlock programmatic invalid configs even
        // after a successful credential callback (no bypass in controller).
        val invalidController = controller(enabledAppSettings(timeout = 45))
        val afterAuth = invalidController.onAuthResult(true, 1000L)
        assertTrue(afterAuth.requiresUnlock(1000L))
    }

    @Test
    fun coldStartIsLockedWhenEnabledAndUnlockedWhenDisabled() {
        val locked = controller()
        assertTrue(locked.enabled)
        assertTrue(locked.requiresUnlock(0L))
        assertTrue(locked.requiresUnlock(123456L))
        assertTrue(locked.state.locked)
        val started = locked.onStart(0L)
        assertTrue(started.requiresUnlock(0L))
        assertTrue(started.state.locked)

        val disabled = controller(AppSettings())
        assertFalse(disabled.requiresUnlock(0L))
        assertFalse(disabled.onStart(0L).requiresUnlock(0L))
        // Disabled lock never gates even when the device has no screen lock.
        val disabledInsecure = controller(AppSettings(), deviceSecure = false)
        assertFalse(disabledInsecure.requiresUnlock(0L))
    }

    @Test
    fun invalidPersistedEnabledSettingsFailClosedLocked() {
        val invalid = controller(enabledAppSettings(timeout = 45))
        assertFalse(SecurityUi.toAppLockSettings(enabledAppSettings(timeout = 45)).isValid())
        assertTrue(invalid.requiresUnlock(0L))
        assertTrue(invalid.onStart(0L).requiresUnlock(0L))
        // Even a successful auth callback cannot satisfy an invalid config.
        val afterAuth = invalid.onAuthResult(true, 1000L)
        assertTrue(afterAuth.requiresUnlock(1000L))
        assertTrue(afterAuth.onStart(1000L).state.locked)
        // Disabling clears fail-closed lock so the user can recover by editing settings.
        val disabled = afterAuth.onSettingsChanged(AppLockSettings(), 2000L)
        assertFalse(disabled.requiresUnlock(2000L))
        assertFalse(disabled.state.locked)
    }

    @Test
    fun unlockPersistsInForegroundUntilBackgroundTimeoutExpires() {
        var c = controller()
        c = c.onAuthResult(true, 1000L)
        assertFalse(c.requiresUnlock(2000L))
        assertEquals(0, c.failedAttempts)
        // Duplicate foreground events do not re-lock.
        c = c.onStart(2000L)
        assertFalse(c.requiresUnlock(2000L))

        // Background at 2000; 60s timeout locks at 62000.
        val backgrounded = c.onStop(2000L)
        assertEquals(2000L, backgrounded.state.backgroundedAtMs)
        assertFalse(backgrounded.requiresUnlock(61999L))
        assertTrue(backgrounded.requiresUnlock(62000L))
        assertTrue(backgrounded.requiresUnlock(90000L))

        // Resume just before the timeout stays unlocked and clears the timer.
        val resumed = backgrounded.onStart(61999L)
        assertFalse(resumed.requiresUnlock(90000L))
        assertNull(resumed.state.backgroundedAtMs)

        // A later background starts a fresh timeout.
        val backgroundedAgain = resumed.onStop(100000L)
        val lockedAgain = backgroundedAgain.onStart(160000L)
        assertTrue(lockedAgain.requiresUnlock(160000L))
        assertTrue(lockedAgain.state.locked)

        // Unlock works again after re-locking.
        val unlockedAgain = lockedAgain.onAuthResult(true, 170000L)
        assertFalse(unlockedAgain.requiresUnlock(170001L))
        assertEquals(170000L, unlockedAgain.state.lastUnlockedAtMs)
    }

    @Test
    fun immediateTimeoutLocksOnAnyBackgroundResume() {
        var c = controller(enabledAppSettings(timeout = 0))
        c = c.onAuthResult(true, 1000L)
        assertFalse(c.requiresUnlock(1000L))
        val backgrounded = c.onStop(1000L)
        assertTrue(backgrounded.requiresUnlock(1000L))
        val resumed = backgrounded.onStart(1000L)
        assertTrue(resumed.requiresUnlock(1000L))
        assertTrue(resumed.state.locked)
    }

    @Test
    fun repeatedBackgroundEventsCannotExtendUnlockWindow() {
        var c = controller().onAuthResult(true, 1000L)
        val first = c.onStop(2000L)
        val repeated = first.onStop(50000L)
        assertEquals(2000L, repeated.state.backgroundedAtMs)
        assertTrue(repeated.requiresUnlock(62000L))
        val resumed = repeated.onStart(62000L)
        assertTrue(resumed.requiresUnlock(62000L))
    }

    @Test
    fun screenOffLocksWhenConfiguredAndStartsTimeoutOtherwise() {
        val lockOnOff = controller(enabledAppSettings(lockOnScreenOff = true))
        val unlocked = lockOnOff.onAuthResult(true, 1000L)
        val off = unlocked.onScreenOff(5000L)
        assertTrue(off.state.locked)
        assertTrue(off.requiresUnlock(5000L))
        assertTrue(off.onStart(5000L).requiresUnlock(5000L))

        val timeoutOnly = controller(enabledAppSettings(lockOnScreenOff = false))
        val unlocked2 = timeoutOnly.onAuthResult(true, 1000L)
        val off2 = unlocked2.onScreenOff(5000L)
        assertFalse(off2.state.locked)
        assertFalse(off2.requiresUnlock(5000L))
        assertFalse(off2.requiresUnlock(64999L))
        assertTrue(off2.requiresUnlock(65000L))
        val quickReturn = off2.onStart(10000L)
        assertFalse(quickReturn.requiresUnlock(10000L))
        val off3 = quickReturn.onScreenOff(20000L)
        val lateReturn = off3.onStart(80000L)
        assertTrue(lateReturn.requiresUnlock(80000L))
        assertTrue(lateReturn.state.locked)

        // Screen off while already locked stays locked.
        val alreadyLocked = lockOnOff.onScreenOff(1000L)
        assertTrue(alreadyLocked.requiresUnlock(1000L))
    }

    @Test
    fun failedOrCancelledAuthenticationStaysLockedAndIncrementsAttempts() {
        var c = controller()
        c = c.onAuthResult(false, 1000L)
        assertTrue(c.requiresUnlock(1000L))
        assertEquals(1, c.failedAttempts)
        c = c.onAuthResult(false, 2000L)
        assertEquals(2, c.failedAttempts)
        assertTrue(c.state.locked)

        c = c.onAuthResult(true, 3000L)
        assertFalse(c.requiresUnlock(3000L))
        assertEquals(0, c.failedAttempts)
        assertFalse(c.state.locked)
    }

    @Test
    fun clockRollbackFailsClosedLocked() {
        var c = controller().onAuthResult(true, 1000L)
        val backgrounded = c.onStop(10_000L)
        assertTrue(backgrounded.requiresUnlock(5_000L))
        val rolledBack = backgrounded.onStart(5_000L)
        assertTrue(rolledBack.requiresUnlock(5_000L))
        assertTrue(rolledBack.state.locked)
    }

    @Test
    fun disablingClearsLockStateTimersAttemptsAndIgnoresCallbacks() {
        var c = controller()
        c = c.onAuthResult(false, 1000L)
        c = c.onStop(2000L)
        assertEquals(1, c.failedAttempts)

        val disabledSettings = AppLockSettings(
            enabled = false,
            method = LockMethod.NONE,
            timeoutSeconds = 60,
            lockOnScreenOff = false,
        )
        c = c.onSettingsChanged(disabledSettings, 3000L)
        assertFalse(c.requiresUnlock(3000L))
        assertFalse(c.state.locked)
        assertNull(c.state.backgroundedAtMs)
        assertEquals(0, c.failedAttempts)

        // Disabled lifecycle events stay unlocked.
        assertFalse(c.onStart(4000L).requiresUnlock(4000L))
        assertFalse(c.onStop(5000L).requiresUnlock(5000L))
        assertFalse(c.onScreenOff(6000L).requiresUnlock(6000L))
        assertFalse(c.onSettingsChanged(disabledSettings.copy(lockOnScreenOff = true), 7000L).requiresUnlock(7000L))

        // Authentication callbacks while disabled never lock or count attempts.
        val failedIgnored = c.onAuthResult(false, 8000L)
        assertFalse(failedIgnored.requiresUnlock(8000L))
        assertEquals(0, failedIgnored.failedAttempts)
        val okIgnored = c.onAuthResult(true, 9000L)
        assertFalse(okIgnored.requiresUnlock(9000L))
    }

    @Test
    fun enablingWhileUnlockedLocksImmediatelyAndTimeoutChangesUseNewValue() {
        var c = controller(AppSettings())
        assertFalse(c.requiresUnlock(0L))

        val enabled = SecurityUi.toAppLockSettings(enabledAppSettings(timeout = 60))
        c = c.onSettingsChanged(enabled, 1000L)
        assertTrue(c.requiresUnlock(1000L))
        assertTrue(c.state.locked)

        c = c.onAuthResult(true, 2000L)
        assertFalse(c.requiresUnlock(2000L))

        // Changing timeout/screen-off while enabled does not unlock or re-lock a
        // foreground unlocked state immediately.
        val changed = c.onSettingsChanged(
            enabled.copy(timeoutSeconds = 15, lockOnScreenOff = true),
            3000L,
        )
        assertFalse(changed.requiresUnlock(3000L))

        // But a screen-off now locks immediately (new setting applies).
        assertTrue(changed.onScreenOff(4000L).requiresUnlock(4000L))

        // Timeout change while backgrounded is evaluated against the new timeout.
        val backgrounded = c.onStop(10_000L)
        val shortened = backgrounded.onSettingsChanged(enabled.copy(timeoutSeconds = 15), 20_000L)
        assertFalse(shortened.requiresUnlock(24_999L))
        assertTrue(shortened.requiresUnlock(25_000L))
        assertTrue(shortened.onStart(25_000L).requiresUnlock(25_000L))

        // Invalid enabled changes fail closed locked.
        val invalid = c.onSettingsChanged(enabled.copy(timeoutSeconds = 45), 30_000L)
        assertTrue(invalid.requiresUnlock(30_000L))
        assertTrue(invalid.state.locked)

        // Disable then re-enable locks immediately again.
        c = c.onSettingsChanged(AppLockSettings(), 40_000L)
        assertFalse(c.requiresUnlock(40_000L))
        c = c.onSettingsChanged(enabled, 41_000L)
        assertTrue(c.requiresUnlock(41_000L))
    }

    @Test
    fun deviceScreenLockUnavailableFailsClosedAndNeverAutoUnlocks() {
        var c = controller(deviceSecure = true).onAuthResult(true, 1000L)
        assertFalse(c.requiresUnlock(1000L))

        c = c.onDeviceSecureChanged(false)
        assertTrue(c.requiresUnlock(1000L))
        assertTrue(c.state.locked)
        // Auth callback while insecure cannot unlock.
        c = c.onAuthResult(true, 2000L)
        assertTrue(c.requiresUnlock(2000L))
        assertTrue(c.state.locked)

        // Becoming secure again must not auto-unlock; user still must authenticate.
        c = c.onDeviceSecureChanged(true)
        assertTrue(c.requiresUnlock(3000L))
        assertTrue(c.state.locked)
        c = c.onAuthResult(true, 4000L)
        assertFalse(c.requiresUnlock(4000L))

        // Same no-auto-unlock rule when starting insecure then becoming secure.
        var fresh = controller(deviceSecure = false)
        assertTrue(fresh.requiresUnlock(0L))
        fresh = fresh.onDeviceSecureChanged(true)
        assertTrue(fresh.requiresUnlock(0L))
        assertTrue(fresh.state.locked)
        fresh = fresh.onAuthResult(true, 1000L)
        assertFalse(fresh.requiresUnlock(1000L))

        // Disabling app lock removes the device-secure gate too.
        val disabled = fresh.onSettingsChanged(AppLockSettings(), 2000L)
        val insecureDisabled = disabled.onDeviceSecureChanged(false)
        assertFalse(insecureDisabled.requiresUnlock(3000L))
    }
}
