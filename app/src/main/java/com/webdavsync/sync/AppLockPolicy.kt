package com.webdavsync.sync

/**
 * App-lock authentication method (SEC-01). Concrete biometric prompt /
 * device-credential UI wiring happens in the integration phase; this file is
 * pure JVM policy with no Android imports.
 */
enum class LockMethod { NONE, BIOMETRIC, PIN, BIOMETRIC_OR_PIN }

/**
 * App-lock settings. [validate] / [AppLockPolicy.validate] check allowed
 * values before persisting or applying them.
 */
data class AppLockSettings(
    val enabled: Boolean = false,
    val method: LockMethod = LockMethod.NONE,
    val timeoutSeconds: Int = 60,
    val lockOnScreenOff: Boolean = false,
) {
    fun validate(): AppLockValidation = AppLockPolicy.validate(this)

    fun isValid(): Boolean = validate().valid
}

/** Validation outcome; [valid] is true when [errors] is empty. */
data class AppLockValidation(
    val valid: Boolean,
    val errors: List<String> = emptyList(),
) {
    fun isValid(): Boolean = valid
}

/**
 * Immutable app-lock state.
 *
 * [locked] starts true so a fresh state is locked; [AppLockPolicy.initial]
 * sets it according to whether the lock is enabled. [backgroundedAtMs] records
 * when the app last left the foreground (or had the screen turned off while
 * unlocked) and is cleared when the app returns to the foreground.
 */
data class AppLockState(
    val locked: Boolean = true,
    val backgroundedAtMs: Long? = null,
    val lastUnlockedAtMs: Long? = null,
    val failedAttempts: Int = 0,
)

enum class LockDecision { LOCKED, UNLOCKED }

data class AppLockTransition(
    val state: AppLockState,
    val decision: LockDecision,
) {
    val requiresUnlock: Boolean get() = decision == LockDecision.LOCKED
}

/**
 * Pure app-lock state machine.
 *
 * Security rules:
 * - Launch is locked whenever the lock is enabled ([initial] is locked; the
 *   stateless foreground decision treats `backgroundedAtMs == null` as launch
 *   and returns [LockDecision.LOCKED]).
 * - Resume within `timeoutSeconds` of going to background while unlocked stays
 *   unlocked; at/after the timeout (or with timeout `0`, immediate) it locks.
 *   Negative elapsed time (clock skew) is clamped to zero.
 * - Screen off locks immediately only when `lockOnScreenOff` is true; either
 *   way it starts the resume timeout clock so leaving the screen off longer
 *   than the timeout also locks on return.
 * - Disabling the lock clears the locked flag and background timer in all
 *   transitions and makes [requiresUnlock] return false.
 * - Authentication success unlocks until the next background/screen-off
 *   timeout; authentication failure keeps/puts the state locked and increments
 *   `failedAttempts` (no lockout policy here; UI may surface attempts).
 * - Enabled settings with method [LockMethod.NONE] are invalid and fail
 *   closed (foreground returns LOCKED / requiresUnlock true).
 * - No intent/widget bypass is represented in policy: the host integration
 *   must call these transitions for every foreground entry and treat any state
 *   whose [requiresUnlock] is true as gated.
 */
object AppLockPolicy {

    /** Allowed values for [AppLockSettings.timeoutSeconds] (0 = immediate). */
    val ALLOWED_TIMEOUT_SECONDS: List<Int> = listOf(0, 15, 30, 60, 120, 300)

    /** Validates settings; enabled lock requires a real authentication method. */
    fun validate(settings: AppLockSettings): AppLockValidation {
        val errors = mutableListOf<String>()
        if (settings.enabled && settings.method == LockMethod.NONE) {
            errors.add("Select a lock method when app lock is enabled.")
        }
        if (settings.timeoutSeconds !in ALLOWED_TIMEOUT_SECONDS) {
            errors.add(
                "Timeout must be one of ${ALLOWED_TIMEOUT_SECONDS.joinToString(", ")} seconds.",
            )
        }
        return AppLockValidation(valid = errors.isEmpty(), errors = errors.toList())
    }

    /** Fresh state for a cold start: locked when enabled, unlocked otherwise. */
    fun initial(settings: AppLockSettings = AppLockSettings()): AppLockState =
        AppLockState(locked = settings.enabled)

    /**
     * Stateless foreground decision. `backgroundedAtMs == null` means launch or
     * unknown background context and therefore locks when enabled.
     */
    fun onAppForeground(
        nowMs: Long,
        backgroundedAtMs: Long?,
        settings: AppLockSettings,
    ): LockDecision {
        if (!settings.enabled) return LockDecision.UNLOCKED
        if (settings.method == LockMethod.NONE) return LockDecision.LOCKED // fail closed
        if (backgroundedAtMs == null) return LockDecision.LOCKED
        return if (isTimeoutExpired(backgroundedAtMs, nowMs, settings.timeoutSeconds)) {
            LockDecision.LOCKED
        } else {
            LockDecision.UNLOCKED
        }
    }

    /**
     * Stateful foreground transition: returns the next state and decision.
     * An already unlocked state with no background timestamp stays unlocked
     * (duplicate resume events after authentication do not re-lock).
     */
    fun onAppForeground(
        state: AppLockState,
        nowMs: Long,
        settings: AppLockSettings,
    ): AppLockTransition {
        if (!settings.enabled) {
            return AppLockTransition(
                state = state.copy(
                    locked = false,
                    backgroundedAtMs = null,
                    failedAttempts = 0,
                ),
                decision = LockDecision.UNLOCKED,
            )
        }
        if (state.locked) {
            return AppLockTransition(
                state = state.copy(backgroundedAtMs = null),
                decision = LockDecision.LOCKED,
            )
        }
        if (settings.method == LockMethod.NONE) {
            // Invalid enabled configuration: fail closed.
            return AppLockTransition(
                state = state.copy(
                    locked = true,
                    backgroundedAtMs = null,
                    failedAttempts = 0,
                ),
                decision = LockDecision.LOCKED,
            )
        }
        val backgroundedAt = state.backgroundedAtMs
        if (backgroundedAt == null) {
            // Already unlocked and still in the foreground.
            return AppLockTransition(state = state, decision = LockDecision.UNLOCKED)
        }
        return if (isTimeoutExpired(backgroundedAt, nowMs, settings.timeoutSeconds)) {
            AppLockTransition(
                state = state.copy(
                    locked = true,
                    backgroundedAtMs = null,
                    failedAttempts = 0,
                ),
                decision = LockDecision.LOCKED,
            )
        } else {
            AppLockTransition(
                state = state.copy(backgroundedAtMs = null),
                decision = LockDecision.UNLOCKED,
            )
        }
    }

    /**
     * True when the UI must show the lock gate for [state] at [nowMs].
     * Disabled settings never require unlocking; enabled invalid method
     * fails closed.
     */
    fun requiresUnlock(
        state: AppLockState,
        nowMs: Long,
        settings: AppLockSettings,
    ): Boolean {
        if (!settings.enabled) return false
        if (state.locked) return true
        if (settings.method == LockMethod.NONE) return true
        val backgroundedAt = state.backgroundedAtMs ?: return false
        return isTimeoutExpired(backgroundedAt, nowMs, settings.timeoutSeconds)
    }

    /**
     * Records going to background. Repeated background events keep the first
     * timestamp so they cannot extend the unlock window.
     */
    fun onBackground(
        state: AppLockState,
        nowMs: Long,
        settings: AppLockSettings,
    ): AppLockState {
        if (!settings.enabled) {
            return state.copy(locked = false, backgroundedAtMs = null, failedAttempts = 0)
        }
        val backgroundedAt = state.backgroundedAtMs ?: nowMs
        return state.copy(backgroundedAtMs = backgroundedAt)
    }

    /**
     * Records screen-off. Starts the timeout clock; additionally locks
     * immediately when [AppLockSettings.lockOnScreenOff] is enabled.
     */
    fun onScreenOff(
        state: AppLockState,
        nowMs: Long,
        settings: AppLockSettings,
    ): AppLockState {
        if (!settings.enabled) {
            return state.copy(locked = false, backgroundedAtMs = null, failedAttempts = 0)
        }
        val backgroundedAt = state.backgroundedAtMs ?: nowMs
        if (settings.lockOnScreenOff) {
            val attempts = if (state.locked) state.failedAttempts else 0
            return state.copy(
                locked = true,
                backgroundedAtMs = backgroundedAt,
                failedAttempts = attempts,
            )
        }
        return state.copy(backgroundedAtMs = backgroundedAt)
    }

    /** Stateless unlock result (authentication succeeded at [nowMs]). */
    fun onUnlocked(nowMs: Long): AppLockState = AppLockState(
        locked = false,
        backgroundedAtMs = null,
        lastUnlockedAtMs = nowMs,
        failedAttempts = 0,
    )

    /** Stateful unlock transition after successful authentication. */
    fun onUnlocked(state: AppLockState, nowMs: Long): AppLockState = state.copy(
        locked = false,
        backgroundedAtMs = null,
        lastUnlockedAtMs = nowMs,
        failedAttempts = 0,
    )

    /** Alias for [onUnlocked] for call-site readability. */
    fun onAuthenticationSucceeded(state: AppLockState, nowMs: Long): AppLockState =
        onUnlocked(state, nowMs)

    /**
     * Failed/cancelled authentication: remains locked (even if called from an
     * unexpected unlocked state) and increments failed attempts without an
     * automatic lockout.
     */
    fun onAuthenticationFailed(state: AppLockState): AppLockState {
        val attempts = if (state.failedAttempts >= Int.MAX_VALUE - 1) {
            Int.MAX_VALUE
        } else {
            state.failedAttempts + 1
        }
        return state.copy(
            locked = true,
            backgroundedAtMs = null,
            failedAttempts = attempts,
        )
    }

    private fun isTimeoutExpired(
        backgroundedAtMs: Long,
        nowMs: Long,
        timeoutSeconds: Int,
    ): Boolean {
        val timeout = timeoutSeconds.coerceAtLeast(0)
        if (timeout == 0) return true // immediate
        val elapsed = elapsedMs(backgroundedAtMs, nowMs)
        return elapsed >= timeout.toLong() * 1000L
    }

    /** Non-negative elapsed time with clock-skew/overflow clamping. */
    internal fun elapsedMs(fromMs: Long, nowMs: Long): Long {
        if (nowMs <= fromMs) return 0L
        val diff = nowMs - fromMs
        return if (diff < 0L) Long.MAX_VALUE else diff
    }
}
