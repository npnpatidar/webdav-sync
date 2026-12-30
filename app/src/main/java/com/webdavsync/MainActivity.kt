package com.webdavsync

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.webdavsync.automation.AutomationDeepLinkEvent
import com.webdavsync.automation.AutomationIntentMapping
import com.webdavsync.automation.DeepLinkIntentResult
import com.webdavsync.ui.WebDavSyncApp
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {
    private val deepLinkEvents = MutableStateFlow<AutomationDeepLinkEvent?>(null)
    private var deepLinkSequence = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keep server URLs, usernames, logs and revealed secrets out of the
        // recents thumbnail and screenshots.
        window.setFlags(
            android.view.WindowManager.LayoutParams.FLAG_SECURE,
            android.view.WindowManager.LayoutParams.FLAG_SECURE,
        )
        enableEdgeToEdge()
        handleDeepLinkIntent(savedInstanceState == null, intent)
        setContent {
            WebDavSyncApp(deepLinkEvents = deepLinkEvents)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLinkIntent(restored = false, intent = intent)
    }

    /**
     * Pure-mapped Intent data -> pending deep-link event. Only webdavsync:
     * data is handled; launch intents without data are ignored. Malformed
     * links are passed as a safe Invalid event (no crash, no sensitive log).
     * The event is consumed by the app only after its root lock gate unlocks.
     */
    private fun handleDeepLinkIntent(restored: Boolean, intent: Intent?) {
        if (restored || intent == null) return
        val data = intent.dataString ?: return
        val result = AutomationIntentMapping.parseDeepLinkData(data)
        if (result is DeepLinkIntentResult.None) return
        deepLinkSequence += 1
        deepLinkEvents.value = AutomationDeepLinkEvent(deepLinkSequence, result)
    }
}
