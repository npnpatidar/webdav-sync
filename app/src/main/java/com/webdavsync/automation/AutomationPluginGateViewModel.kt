package com.webdavsync.automation

import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Activity-scoped gate state for [AutomationPluginActivity]. The ViewModel
 * survives rotation/configuration changes (so an unlocked editor stays open)
 * but is destroyed with the Activity and recreated empty after process death,
 * forcing fresh device-credential authentication instead of restoring
 * `alreadyUnlocked` from saved state.
 */
class AutomationPluginGateViewModel : ViewModel() {
    private val _session = MutableStateFlow(PluginGateSession())
    val session: StateFlow<PluginGateSession> = _session.asStateFlow()

    fun onAuthResult(success: Boolean) {
        _session.value = _session.value.afterAuthResult(success)
    }

    fun onAuthLaunchFailure() {
        _session.value = _session.value.afterLaunchFailure()
    }
}
