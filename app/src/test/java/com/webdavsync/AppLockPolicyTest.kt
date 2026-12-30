package com.webdavsync

import com.webdavsync.sync.AppLockPolicy
import com.webdavsync.sync.AppLockSettings
import com.webdavsync.sync.AppLockState
import com.webdavsync.sync.LockDecision
import com.webdavsync.sync.LockMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLockPolicyTest {

    private val enabled = AppLockSettings(
        enabled = true,
        method = LockMethod.BIOMETRIC,
        timeoutSeconds = 60,
        lockOnScreenOff = false,
    )
    private val disabled = AppLockSettings(
        enabled = false,
        method = LockMethod.NONE,
        timeoutSeconds = 60,
        lockOnScreenOff = false,
    )

    @Test
    fun validationAcceptsValidMethodsAndTimeouts() {
        assertTrue(disabled.validate().valid)
        assertTrue(disabled.isValid())
        for (method in listOf(LockMethod.BIOMETRIC, LockMethod.PIN, LockMethod.BIOMETRIC_OR_PIN)) {
            for (timeout in listOf(0, 15, 30, 60, 120, 300)) {
                val settings = AppLockSettings(true, method, timeout, false)
                val validation = settings.validate()
                assertTrue("expected valid $settings", validation.valid)
                assertTrue(validation.errors.isEmpty())
                assertEquals(validation, AppLockPolicy.validate(settings))
            }
        }
    }

    @Test
    fun validationRejectsMissingMethodAndDisallowedTimeouts() {
        val noMethod = AppLockSettings(enabled = true, method = LockMethod.NONE, timeoutSeconds = 60)
        val missing = noMethod.validate()
        assertFalse(missing.valid)
        assertFalse(missing.isValid())
        assertTrue(missing.errors.any { it.contains("method", ignoreCase = true) })

        for (timeout in listOf(-1, 1, 14, 29, 45, 61, 121, 301, Int.MAX_VALUE)) {
            val settings = enabled.copy(timeoutSeconds = timeout)
            val validation = settings.validate()
            assertFalse("timeout $timeout should be invalid", validation.valid)
            assertTrue(validation.errors.any { it.contains("Timeout", ignoreCase = true) })
        }

        val bothInvalid = AppLockSettings(true, LockMethod.NONE, 45)
        assertEquals(2, bothInvalid.validate().errors.size)

        // Disabled settings still validate the timeout field; method can be preselected.
        assertTrue(AppLockSettings(false, LockMethod.BIOMETRIC, 60).isValid())
        assertFalse(AppLockSettings(false, LockMethod.BIOMETRIC, 45).isValid())
        // lockOnScreenOff is allowed with or without immediate timeout.
        assertTrue(AppLockSettings(true, LockMethod.PIN, 0, lockOnScreenOff = true).isValid())
    }

    @Test
    fun launchIsLockedWhenEnabledAndUnlockedWhenDisabled() {
        val lockedState = AppLockPolicy.initial(enabled)
        assertTrue(lockedState.locked)
        assertNull(lockedState.backgroundedAtMs)
        val launch = AppLockPolicy.onAppForeground(lockedState, nowMs = 0L, settings = enabled)
        assertEquals(LockDecision.LOCKED, launch.decision)
        assertTrue(launch.state.locked)
        assertTrue(launch.requiresUnlock)
        assertTrue(AppLockPolicy.requiresUnlock(lockedState, 0L, enabled))
        assertEquals(LockDecision.LOCKED, AppLockPolicy.onAppForeground(0L, null, enabled))

        val unlockedState = AppLockPolicy.initial(disabled)
        assertFalse(unlockedState.locked)
        val launchDisabled = AppLockPolicy.onAppForeground(unlockedState, 0L, disabled)
        assertEquals(LockDecision.UNLOCKED, launchDisabled.decision)
        assertFalse(launchDisabled.state.locked)
        assertFalse(AppLockPolicy.requiresUnlock(unlockedState, 0L, disabled))
        assertEquals(LockDecision.UNLOCKED, AppLockPolicy.onAppForeground(0L, 123L, disabled))
        assertEquals(LockDecision.UNLOCKED, AppLockPolicy.onAppForeground(0L, null, disabled))
    }

    @Test
    fun unlockPersistsInForegroundUntilBackgrounded() {
        val lockedState = AppLockPolicy.initial(enabled)
        val unlocked = AppLockPolicy.onUnlocked(lockedState, nowMs = 1000L)
        assertFalse(unlocked.locked)
        assertNull(unlocked.backgroundedAtMs)
        assertEquals(1000L, unlocked.lastUnlockedAtMs)
        assertEquals(0, unlocked.failedAttempts)
        assertFalse(AppLockPolicy.requiresUnlock(unlocked, 2000L, enabled))

        // Duplicate foreground/resume without a background event must not re-lock
        // (avoids a lock loop right after BiometricPrompt returns).
        val resume = AppLockPolicy.onAppForeground(unlocked, 2000L, enabled)
        assertEquals(LockDecision.UNLOCKED, resume.decision)
        assertFalse(resume.state.locked)
        assertEquals(1000L, resume.state.lastUnlockedAtMs)

        // Immediate timeout (0) still requires a background/resume to lock.
        val immediateSettings = enabled.copy(timeoutSeconds = 0)
        val immediateUnlocked = AppLockPolicy.onUnlocked(AppLockPolicy.initial(immediateSettings), 1000L)
        val duplicate = AppLockPolicy.onAppForeground(immediateUnlocked, 1000L, immediateSettings)
        assertEquals(LockDecision.UNLOCKED, duplicate.decision)
        assertFalse(duplicate.state.locked)
    }

    @Test
    fun resumeWithinTimeoutStaysUnlockedAndAfterTimeoutLocks() {
        val unlocked = AppLockPolicy.onUnlocked(AppLockPolicy.initial(enabled), 1000L)
        val backgrounded = AppLockPolicy.onBackground(unlocked, 2000L, enabled)
        assertFalse(backgrounded.locked)
        assertEquals(2000L, backgrounded.backgroundedAtMs)

        // 60s timeout -> locks at 62000ms.
        assertFalse(AppLockPolicy.requiresUnlock(backgrounded, 61999L, enabled))
        assertTrue(AppLockPolicy.requiresUnlock(backgrounded, 62000L, enabled))
        assertTrue(AppLockPolicy.requiresUnlock(backgrounded, 90000L, enabled))
        assertEquals(LockDecision.UNLOCKED, AppLockPolicy.onAppForeground(61999L, 2000L, enabled))
        assertEquals(LockDecision.LOCKED, AppLockPolicy.onAppForeground(62000L, 2000L, enabled))

        val within = AppLockPolicy.onAppForeground(backgrounded, 61999L, enabled)
        assertEquals(LockDecision.UNLOCKED, within.decision)
        assertFalse(within.state.locked)
        assertNull(within.state.backgroundedAtMs)
        assertEquals(1000L, within.state.lastUnlockedAtMs)
        assertFalse(AppLockPolicy.requiresUnlock(within.state, 90000L, enabled))

        val expired = AppLockPolicy.onAppForeground(backgrounded, 62000L, enabled)
        assertEquals(LockDecision.LOCKED, expired.decision)
        assertTrue(expired.state.locked)
        assertNull(expired.state.backgroundedAtMs)
        assertTrue(AppLockPolicy.requiresUnlock(expired.state, 62000L, enabled))

        // Re-lock then unlock works and timeout applies again.
        val failed = AppLockPolicy.onAuthenticationFailed(expired.state)
        assertTrue(failed.locked)
        assertEquals(1, failed.failedAttempts)
        val unlockedAgain = AppLockPolicy.onUnlocked(failed, 70000L)
        assertFalse(unlockedAgain.locked)
        assertEquals(0, unlockedAgain.failedAttempts)
        val bgAgain = AppLockPolicy.onBackground(unlockedAgain, 71000L, enabled)
        assertEquals(LockDecision.UNLOCKED, AppLockPolicy.onAppForeground(bgAgain, 72000L, enabled).decision)
        val bgAgain2 = AppLockPolicy.onBackground(unlockedAgain, 71000L, enabled)
        assertEquals(LockDecision.LOCKED, AppLockPolicy.onAppForeground(bgAgain2, 131000L, enabled).decision)
    }

    @Test
    fun repeatedBackgroundEventsCannotExtendUnlockWindow() {
        val unlocked = AppLockPolicy.onUnlocked(AppLockPolicy.initial(enabled), 1000L)
        val first = AppLockPolicy.onBackground(unlocked, 2000L, enabled)
        val repeated = AppLockPolicy.onBackground(first, 50000L, enabled)
        assertEquals(2000L, repeated.backgroundedAtMs)
        // Still expired relative to the first background event.
        assertTrue(AppLockPolicy.requiresUnlock(repeated, 62000L, enabled))
        assertEquals(LockDecision.LOCKED, AppLockPolicy.onAppForeground(repeated, 62000L, enabled).decision)
    }

    @Test
    fun immediateTimeoutLocksOnAnyResume() {
        val immediate = enabled.copy(timeoutSeconds = 0)
        val unlocked = AppLockPolicy.onUnlocked(AppLockPolicy.initial(immediate), 1000L)
        assertFalse(unlocked.locked)
        val backgrounded = AppLockPolicy.onBackground(unlocked, 2000L, immediate)
        assertTrue(AppLockPolicy.requiresUnlock(backgrounded, 2000L, immediate))
        assertEquals(LockDecision.LOCKED, AppLockPolicy.onAppForeground(2000L, 2000L, immediate))
        val resumed = AppLockPolicy.onAppForeground(backgrounded, 2000L, immediate)
        assertEquals(LockDecision.LOCKED, resumed.decision)
        assertTrue(resumed.state.locked)
        assertNull(resumed.state.backgroundedAtMs)
        // Even a zero/negative elapsed time locks at timeout 0.
        assertTrue(AppLockPolicy.requiresUnlock(backgrounded, 1999L, immediate))
        assertEquals(LockDecision.LOCKED, AppLockPolicy.onAppForeground(backgrounded, 1999L, immediate).decision)
    }

    @Test
    fun clockRollbackFailsClosedLocked() {
        val unlocked = AppLockPolicy.onUnlocked(AppLockPolicy.initial(enabled), 1000L)
        val backgrounded = AppLockPolicy.onBackground(unlocked, 10000L, enabled)

        // Clock moved backwards: fail closed instead of extending the unlock window.
        assertTrue(AppLockPolicy.requiresUnlock(backgrounded, 5000L, enabled))
        assertEquals(0L, AppLockPolicy.elapsedMs(10000L, 5000L))
        assertEquals(0L, AppLockPolicy.elapsedMs(10000L, 10000L))
        val skewed = AppLockPolicy.onAppForeground(backgrounded, 5000L, enabled)
        assertEquals(LockDecision.LOCKED, skewed.decision)
        assertTrue(skewed.state.locked)
        assertNull(skewed.state.backgroundedAtMs)
        assertEquals(LockDecision.LOCKED, AppLockPolicy.onAppForeground(5000L, 10000L, enabled))
        // Equal timestamp is not rollback; positive timeout still applies.
        assertEquals(LockDecision.UNLOCKED, AppLockPolicy.onAppForeground(10000L, 10000L, enabled))

        // Immediate timeout locks as usual.
        val immediate = enabled.copy(timeoutSeconds = 0)
        val immediateBg = AppLockPolicy.onBackground(
            AppLockPolicy.onUnlocked(AppLockPolicy.initial(immediate), 1000L),
            10000L,
            immediate,
        )
        assertEquals(LockDecision.LOCKED, AppLockPolicy.onAppForeground(immediateBg, 5000L, immediate).decision)

        // Overflowing differences clamp to locked, never wrap to unlocked.
        val extreme = unlocked.copy(backgroundedAtMs = Long.MIN_VALUE)
        assertTrue(AppLockPolicy.requiresUnlock(extreme, Long.MAX_VALUE, enabled))
        assertEquals(
            LockDecision.LOCKED,
            AppLockPolicy.onAppForeground(extreme, Long.MAX_VALUE, enabled).decision,
        )
    }

    @Test
    fun invalidEnabledTimeoutAndMethodFailClosedInAllTransitions() {
        val invalidTimeout = enabled.copy(timeoutSeconds = 7)
        assertFalse(invalidTimeout.validate().valid)
        assertTrue(invalidTimeout.enabled)
        val invalidCombos = listOf(
            invalidTimeout,
            AppLockSettings(enabled = true, method = LockMethod.NONE, timeoutSeconds = 60),
            AppLockSettings(enabled = true, method = LockMethod.PIN, timeoutSeconds = -5),
        )
        val unlocked = AppLockPolicy.onUnlocked(AppLockState(locked = false, lastUnlockedAtMs = 1000L), 1000L)
        for (invalid in invalidCombos) {
            assertTrue(AppLockPolicy.initial(invalid).locked)
            assertTrue(AppLockPolicy.requiresUnlock(unlocked, 2000L, invalid))
            assertEquals(LockDecision.LOCKED, AppLockPolicy.onAppForeground(2000L, 1500L, invalid))
            val resumed = AppLockPolicy.onAppForeground(unlocked, 2000L, invalid)
            assertEquals(LockDecision.LOCKED, resumed.decision)
            assertTrue(resumed.state.locked)
            assertTrue(AppLockPolicy.onBackground(unlocked, 2000L, invalid).locked)
            assertTrue(AppLockPolicy.onScreenOff(unlocked, 2000L, invalid).locked)
        }
    }

    @Test
    fun disabledFailedAuthAndScreenOffAttemptsBehaviorIsExplicit() {
        val disabledState = AppLockPolicy.initial(disabled)
        val failed = AppLockPolicy.onAuthenticationFailed(disabledState)
        assertTrue(failed.locked)
        assertEquals(1, failed.failedAttempts)
        // Next disabled transition clears the locked/failure state.
        val cleared = AppLockPolicy.onAppForeground(failed, 0L, disabled)
        assertEquals(LockDecision.UNLOCKED, cleared.decision)
        assertFalse(cleared.state.locked)
        assertEquals(0, cleared.state.failedAttempts)
        assertFalse(AppLockPolicy.onScreenOff(failed, 0L, disabled).locked)
        assertFalse(AppLockPolicy.onBackground(failed, 0L, disabled).locked)

        // Locked + screen off preserves failed attempts when lockOnScreenOff/fail-closed locks.
        val lockedWithAttempts = AppLockState(locked = true, failedAttempts = 3)
        val offLock = AppLockPolicy.onScreenOff(lockedWithAttempts, 2000L, enabled.copy(lockOnScreenOff = true))
        assertTrue(offLock.locked)
        assertEquals(3, offLock.failedAttempts)
        val offNoLock = AppLockPolicy.onScreenOff(lockedWithAttempts, 2000L, enabled)
        assertTrue(offNoLock.locked)
        assertEquals(3, offNoLock.failedAttempts)
        val offInvalid = AppLockPolicy.onScreenOff(
            AppLockState(locked = false, failedAttempts = 4),
            2000L,
            enabled.copy(timeoutSeconds = 7),
        )
        assertTrue(offInvalid.locked)
        assertEquals(0, offInvalid.failedAttempts)

        // Attempt counter saturates from MAX-1 and at MAX.
        val almost = AppLockState(locked = true, failedAttempts = Int.MAX_VALUE - 1)
        assertEquals(Int.MAX_VALUE, AppLockPolicy.onAuthenticationFailed(almost).failedAttempts)
        val maxed = AppLockState(locked = true, failedAttempts = Int.MAX_VALUE)
        assertEquals(Int.MAX_VALUE, AppLockPolicy.onAuthenticationFailed(maxed).failedAttempts)
        assertEquals(Int.MAX_VALUE, AppLockPolicy.onAuthenticationFailed(AppLockState(failedAttempts = Int.MAX_VALUE)).failedAttempts)
        assertEquals(1, AppLockPolicy.onAuthenticationFailed(AppLockState()).failedAttempts)
    }

    @Test
    fun screenOffLocksWhenConfiguredAndStartsTimeoutOtherwise() {
        val lockOnOff = enabled.copy(lockOnScreenOff = true)
        val unlocked = AppLockPolicy.onUnlocked(AppLockPolicy.initial(lockOnOff), 1000L)
        val off = AppLockPolicy.onScreenOff(unlocked, 2000L, lockOnOff)
        assertTrue(off.locked)
        assertEquals(2000L, off.backgroundedAtMs)
        assertTrue(AppLockPolicy.requiresUnlock(off, 2000L, lockOnOff))
        val foreground = AppLockPolicy.onAppForeground(off, 2000L, lockOnOff)
        assertEquals(LockDecision.LOCKED, foreground.decision)
        assertTrue(foreground.state.locked)

        val noImmediateLock = enabled.copy(lockOnScreenOff = false)
        val unlocked2 = AppLockPolicy.onUnlocked(AppLockPolicy.initial(noImmediateLock), 1000L)
        val off2 = AppLockPolicy.onScreenOff(unlocked2, 2000L, noImmediateLock)
        assertFalse(off2.locked)
        assertEquals(2000L, off2.backgroundedAtMs)
        assertFalse(AppLockPolicy.requiresUnlock(off2, 2000L, noImmediateLock))
        assertFalse(AppLockPolicy.requiresUnlock(off2, 61999L, noImmediateLock))
        assertTrue(AppLockPolicy.requiresUnlock(off2, 62000L, noImmediateLock))
        val backQuickly = AppLockPolicy.onAppForeground(off2, 10000L, noImmediateLock)
        assertEquals(LockDecision.UNLOCKED, backQuickly.decision)
        assertFalse(backQuickly.state.locked)
        val off3 = AppLockPolicy.onScreenOff(backQuickly.state, 20000L, noImmediateLock)
        val backLate = AppLockPolicy.onAppForeground(off3, 80000L, noImmediateLock)
        assertEquals(LockDecision.LOCKED, backLate.decision)
        assertTrue(backLate.state.locked)

        // Screen off does not unlock an already locked state.
        val alreadyLocked = AppLockPolicy.onScreenOff(AppLockPolicy.initial(noImmediateLock), 2000L, noImmediateLock)
        assertTrue(alreadyLocked.locked)
    }

    @Test
    fun failedAuthRemainsLockedAndSuccessUnlocks() {
        val locked = AppLockPolicy.initial(enabled)
        val fail1 = AppLockPolicy.onAuthenticationFailed(locked)
        assertTrue(fail1.locked)
        assertEquals(1, fail1.failedAttempts)
        val fail2 = AppLockPolicy.onAuthenticationFailed(fail1)
        assertTrue(fail2.locked)
        assertEquals(2, fail2.failedAttempts)
        assertTrue(AppLockPolicy.requiresUnlock(fail2, 999999L, enabled))
        assertEquals(LockDecision.LOCKED, AppLockPolicy.onAppForeground(fail2, 999999L, enabled).decision)

        // Failure from an unexpected unlocked state must not leave it unlocked.
        val unlocked = AppLockPolicy.onUnlocked(locked, 1000L)
        val failedFromUnlocked = AppLockPolicy.onAuthenticationFailed(unlocked)
        assertTrue(failedFromUnlocked.locked)
        assertEquals(1, failedFromUnlocked.failedAttempts)

        val success = AppLockPolicy.onAuthenticationSucceeded(fail2, 5000L)
        assertEquals(AppLockPolicy.onUnlocked(fail2, 5000L), success)
        assertFalse(success.locked)
        assertEquals(0, success.failedAttempts)
        assertEquals(5000L, success.lastUnlockedAtMs)
        assertNull(success.backgroundedAtMs)
        assertNotNull(success.lastUnlockedAtMs)

        // Stateless unlock helper starts unlocked.
        val stateless = AppLockPolicy.onUnlocked(7000L)
        assertFalse(stateless.locked)
        assertNull(stateless.backgroundedAtMs)
        assertEquals(7000L, stateless.lastUnlockedAtMs)

        // Attempt counter saturates instead of overflowing.
        val saturated = AppLockState(locked = true, failedAttempts = Int.MAX_VALUE)
        assertEquals(Int.MAX_VALUE, AppLockPolicy.onAuthenticationFailed(saturated).failedAttempts)
    }

    @Test
    fun disablingLockClearsLockedStateAndBackgroundTimer() {
        val lockedState = AppLockState(
            locked = true,
            backgroundedAtMs = 2000L,
            lastUnlockedAtMs = 1000L,
            failedAttempts = 3,
        )
        val foreground = AppLockPolicy.onAppForeground(lockedState, 3000L, disabled)
        assertEquals(LockDecision.UNLOCKED, foreground.decision)
        assertFalse(foreground.state.locked)
        assertNull(foreground.state.backgroundedAtMs)
        assertEquals(0, foreground.state.failedAttempts)
        assertFalse(AppLockPolicy.requiresUnlock(lockedState, 3000L, disabled))

        val background = AppLockPolicy.onBackground(lockedState, 4000L, disabled)
        assertFalse(background.locked)
        assertNull(background.backgroundedAtMs)

        val screenOffSettings = disabled.copy(lockOnScreenOff = true)
        val screenOff = AppLockPolicy.onScreenOff(lockedState, 4000L, screenOffSettings)
        assertFalse(screenOff.locked)
        assertNull(screenOff.backgroundedAtMs)

        // Unlocked state with pending timeout becomes irrelevant when disabled.
        val pending = AppLockPolicy.onBackground(
            AppLockPolicy.onUnlocked(AppLockPolicy.initial(enabled), 1000L),
            2000L,
            enabled,
        )
        assertFalse(AppLockPolicy.requiresUnlock(pending, 999999L, disabled))
        val cleared = AppLockPolicy.onAppForeground(pending, 999999L, disabled)
        assertEquals(LockDecision.UNLOCKED, cleared.decision)
        assertFalse(cleared.state.locked)
    }

    @Test
    fun invalidEnabledMethodFailsClosed() {
        val invalid = AppLockSettings(enabled = true, method = LockMethod.NONE, timeoutSeconds = 60)
        val initial = AppLockPolicy.initial(invalid)
        assertTrue(initial.locked)
        assertTrue(AppLockPolicy.requiresUnlock(initial, 0L, invalid))

        // Even a previously unlocked state is re-locked by foreground when method is NONE.
        val unlocked = AppLockPolicy.onUnlocked(
            AppLockState(locked = false, lastUnlockedAtMs = 1000L),
            1000L,
        )
        assertTrue(AppLockPolicy.requiresUnlock(unlocked, 2000L, invalid))
        val resumed = AppLockPolicy.onAppForeground(unlocked, 2000L, invalid)
        assertEquals(LockDecision.LOCKED, resumed.decision)
        assertTrue(resumed.state.locked)
        assertNull(resumed.state.backgroundedAtMs)
        assertEquals(LockDecision.LOCKED, AppLockPolicy.onAppForeground(2000L, 1000L, invalid))
    }

    @Test
    fun stateTransitionsDoNotUnintentionallyUnlock() {
        var state = AppLockPolicy.initial(enabled)
        // Foreground while locked stays locked.
        state = AppLockPolicy.onAppForeground(state, 100L, enabled).state
        assertTrue(state.locked)
        // Background while locked stays locked.
        state = AppLockPolicy.onBackground(state, 200L, enabled)
        assertTrue(state.locked)
        // Screen off while locked stays locked.
        state = AppLockPolicy.onScreenOff(state, 300L, enabled)
        assertTrue(state.locked)
        // Failed auth stays locked.
        state = AppLockPolicy.onAuthenticationFailed(state)
        assertTrue(state.locked)
        // Only authentication success unlocks.
        state = AppLockPolicy.onUnlocked(state, 1000L)
        assertFalse(state.locked)
        // Background then expired foreground locks again.
        state = AppLockPolicy.onBackground(state, 2000L, enabled)
        val expired = AppLockPolicy.onAppForeground(state, 62000L, enabled)
        assertEquals(LockDecision.LOCKED, expired.decision)
        assertTrue(expired.state.locked)
        // And subsequent events never unlock.
        assertTrue(AppLockPolicy.onBackground(expired.state, 63000L, enabled).locked)
        assertTrue(AppLockPolicy.onScreenOff(expired.state, 64000L, enabled).locked)
        assertTrue(AppLockPolicy.onAppForeground(expired.state, 65000L, enabled).state.locked)
        assertTrue(AppLockPolicy.onAuthenticationFailed(expired.state).locked)
    }
}
