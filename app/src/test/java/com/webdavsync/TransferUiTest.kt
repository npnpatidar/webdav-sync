package com.webdavsync

import com.webdavsync.data.AppSettings
import com.webdavsync.data.AppState
import com.webdavsync.data.SyncLogEntry
import com.webdavsync.sync.ActiveTransfer
import com.webdavsync.sync.ActiveTransferSnapshot
import com.webdavsync.sync.LogRedactionLevel
import com.webdavsync.sync.SyncPhase
import com.webdavsync.sync.SyncProgressSnapshot
import com.webdavsync.sync.TransferControl
import com.webdavsync.sync.TransferSource
import com.webdavsync.ui.FormPreservation
import com.webdavsync.ui.SecurityUi
import com.webdavsync.ui.TransferUi
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferUiTest {

    @After
    fun clearActiveTransfer() {
        ActiveTransfer.clear()
    }

    @Test
    fun formatsBytesSpeedAndEta() {
        assertEquals("—", TransferUi.formatBytes(-1))
        assertEquals("0 B", TransferUi.formatBytes(0))
        assertEquals("1023 B", TransferUi.formatBytes(1023))
        assertEquals("1.0 KiB", TransferUi.formatBytes(1024))
        assertEquals("1.5 KiB", TransferUi.formatBytes(1536))
        assertEquals("100 KiB", TransferUi.formatBytes(100 * 1024))
        assertEquals("1.0 MiB", TransferUi.formatBytes(1024L * 1024L))
        assertNull(TransferUi.formatSpeed(0))
        assertNull(TransferUi.formatSpeed(-5))
        assertEquals("1.5 KiB/s", TransferUi.formatSpeed(1536))
        assertNull(TransferUi.formatEta(null))
        assertNull(TransferUi.formatEta(-1))
        assertEquals("0s", TransferUi.formatEta(0))
        assertEquals("5s", TransferUi.formatEta(5))
        assertEquals("1m", TransferUi.formatEta(60))
        assertEquals("1m 30s", TransferUi.formatEta(90))
        assertEquals("1h", TransferUi.formatEta(3600))
        assertEquals("1h 1m", TransferUi.formatEta(3660))
        assertEquals("1d 1h", TransferUi.formatEta(90_000))
    }

    @Test
    fun progressBarPrefersBytesThenFilesAndNeverDividesByZero() {
        val bytes = TransferUi.progressBar(
            SyncProgressSnapshot(
                bytesTransferred = 250L,
                bytesTotal = 1000L,
                filesCompleted = 1,
                filesTotal = 4,
            ),
        )
        assertTrue(bytes.determinate)
        assertEquals(250L, bytes.current)
        assertEquals(1000L, bytes.max)
        assertEquals(25, bytes.percent)

        val clamped = TransferUi.progressBar(
            SyncProgressSnapshot(bytesTransferred = 2000L, bytesTotal = 1000L),
        )
        assertEquals(1000L, clamped.current)
        assertEquals(100, clamped.percent)

        val files = TransferUi.progressBar(
            SyncProgressSnapshot(bytesTransferred = 0L, bytesTotal = 0L, filesCompleted = 2, filesTotal = 4),
        )
        assertTrue(files.determinate)
        assertEquals(2L, files.current)
        assertEquals(4L, files.max)
        assertEquals(50, files.percent)

        val unknown = TransferUi.progressBar(
            SyncProgressSnapshot(bytesTotal = null, filesTotal = null),
        )
        assertFalse(unknown.determinate)
        assertNull(unknown.percent)

        val zero = TransferUi.progressBar(
            SyncProgressSnapshot(bytesTotal = 0L, filesTotal = 0),
        )
        assertFalse(zero.determinate)
        assertNull(zero.percent)
    }

    @Test
    fun labelsCoverPhasesAndSources() {
        assertEquals("Scanning", TransferUi.phaseLabel(SyncPhase.SCANNING))
        assertEquals("Uploading", TransferUi.phaseLabel(SyncPhase.UPLOADING))
        assertEquals("Downloading", TransferUi.phaseLabel(SyncPhase.DOWNLOADING))
        assertEquals("Deleting", TransferUi.phaseLabel(SyncPhase.DELETING))
        assertEquals("Resolving conflicts", TransferUi.phaseLabel(SyncPhase.CONFLICT))
        assertEquals("Paused", TransferUi.phaseLabel(SyncPhase.PAUSED))
        assertEquals("Cancelled", TransferUi.phaseLabel(SyncPhase.CANCELLED))
        assertEquals("Finished", TransferUi.phaseLabel(SyncPhase.DONE))
        assertEquals("Manual sync", TransferUi.sourceLabel(TransferSource.MANUAL))
        assertEquals("Scheduled sync", TransferUi.sourceLabel(TransferSource.PERIODIC))
        assertEquals("Retry", TransferUi.sourceLabel(TransferSource.RETRY))
    }

    @Test
    fun cardModelShowsProgressQueueErrorsAndActions() {
        val control = TransferControl()
        val snapshot = SyncProgressSnapshot(
            phase = SyncPhase.UPLOADING,
            ruleId = "r1",
            ruleName = "Photos",
            currentRelativePath = "trip/img.jpg",
            currentRuleIndex = 2,
            rulesTotal = 5,
            queuedRules = 3,
            filesCompleted = 4,
            filesTotal = 10,
            bytesTransferred = 1536L,
            bytesTotal = 4096L,
            speedBytesPerSec = 512L,
            etaSeconds = 5L,
            errors = 2,
            updatedAtMs = 1000L,
        )
        val active = ActiveTransferSnapshot(
            progress = snapshot,
            source = TransferSource.MANUAL,
            startedAtMs = 123L,
            control = control,
        )
        val model = TransferUi.cardModel(active, lastLogMessage = "ERROR upload failed")
        assertTrue(model.visible)
        assertEquals("Photos", model.title)
        assertEquals("Uploading", model.phaseLabel)
        assertEquals("Uploading trip/img.jpg", model.statusText)
        assertEquals("trip/img.jpg", model.currentPath)
        assertEquals("Rule 2/5 · 3 queued", model.queueLabel)
        assertEquals("Manual sync", model.sourceLabel)
        assertEquals("4/10 files", model.filesLabel)
        assertEquals("1.5 KiB / 4.0 KiB", model.bytesLabel)
        assertEquals("37%", model.percentLabel) // floor(1536/4096*100)
        assertEquals("512 B/s", model.speedLabel)
        assertEquals("ETA 5s", model.etaLabel)
        assertEquals("2 errors", model.errorsLabel)
        assertTrue(model.errorDetails.any { it.contains("2 errors") })
        assertTrue(model.errorDetails.any { it.contains("ERROR upload failed") })
        assertTrue(model.canPause)
        assertFalse(model.canResume)
        assertTrue(model.canCancel)
        assertFalse(model.paused)
        assertEquals(123L, model.startedAtMs)
        assertSame(control, active.control)
    }

    @Test
    fun pausedCardOffersResumeAndCancelAndFlagsNewRunWhenControlGone() {
        val pausedProgress = SyncProgressSnapshot(
            phase = SyncPhase.PAUSED,
            ruleName = "Docs",
            filesCompleted = 1,
            filesTotal = 4,
            bytesTransferred = 100L,
            bytesTotal = 400L,
        )
        val retained = ActiveTransferSnapshot(
            progress = pausedProgress,
            source = TransferSource.PERIODIC,
            paused = true,
            startedAtMs = 1L,
            control = null,
        )
        val model = TransferUi.cardModel(retained)
        assertTrue(model.visible)
        assertEquals("Paused", model.phaseLabel)
        assertTrue(model.paused)
        assertTrue(model.canResume)
        assertFalse(model.canPause)
        assertTrue(model.canCancel)
        assertTrue(model.resumeStartsNewRun)
        assertNull(model.speedLabel)
        assertNull(model.etaLabel)

        val stillOwned = TransferUi.cardModel(retained.copy(control = TransferControl()))
        assertFalse(stillOwned.resumeStartsNewRun)

        val pausing = TransferUi.cardModel(
            retained.copy(
                paused = true,
                progress = pausedProgress.copy(phase = SyncPhase.UPLOADING),
                control = TransferControl(),
            ),
        )
        assertEquals("Pausing…", pausing.phaseLabel)
        assertEquals("Pausing after the current file…", pausing.statusText)
        assertTrue(pausing.canResume)
    }

    @Test
    fun hiddenStatesNeverShowStaleCards() {
        assertFalse(TransferUi.cardModel(null).visible)
        val done = ActiveTransferSnapshot(progress = SyncProgressSnapshot(phase = SyncPhase.DONE))
        val cancelled = ActiveTransferSnapshot(progress = SyncProgressSnapshot(phase = SyncPhase.CANCELLED))
        val idle = ActiveTransferSnapshot(progress = SyncProgressSnapshot(phase = SyncPhase.IDLE))
        val flaggedCancelled = ActiveTransferSnapshot(
            progress = SyncProgressSnapshot(phase = SyncPhase.UPLOADING),
            cancelled = true,
        )
        assertFalse(TransferUi.cardModel(done).visible)
        assertFalse(TransferUi.cardModel(cancelled).visible)
        assertFalse(TransferUi.cardModel(idle).visible)
        assertFalse(TransferUi.cardModel(flaggedCancelled).visible)
    }

    @Test
    fun redactionHidesPathsAndRuleNamesAccordingToContext() {
        val snapshot = SyncProgressSnapshot(
            phase = SyncPhase.UPLOADING,
            ruleName = "Private Rule",
            currentRelativePath = "secret/photo.jpg",
            bytesTransferred = 1L,
            bytesTotal = 10L,
        )
        val active = ActiveTransferSnapshot(
            progress = snapshot,
            source = TransferSource.MANUAL,
            control = TransferControl(),
        )
        val pathsContext = SecurityUi.RedactionUiContext(
            level = LogRedactionLevel.PATHS,
            knownSecrets = emptyList(),
            ruleNames = listOf("Private Rule"),
            profileNames = emptyList(),
            filePaths = listOf("secret/photo.jpg"),
            sensitiveValues = emptyList(),
        )
        val pathsModel = TransferUi.cardModel(
            active,
            redactionContext = pathsContext,
            lastLogMessage = "Uploaded secret/photo.jpg",
        )
        assertNotNull(pathsModel.currentPath)
        assertFalse(pathsModel.currentPath!!.contains("secret/photo.jpg"))
        assertFalse(pathsModel.statusText.contains("secret/photo.jpg"))
        assertTrue(pathsModel.errorDetails.none { it.contains("secret/photo.jpg") })

        val strictContext = SecurityUi.RedactionUiContext(
            level = LogRedactionLevel.STRICT,
            knownSecrets = emptyList(),
            ruleNames = listOf("Private Rule"),
            profileNames = emptyList(),
            filePaths = listOf("secret/photo.jpg"),
            sensitiveValues = emptyList(),
        )
        val strictModel = TransferUi.cardModel(active, redactionContext = strictContext)
        assertFalse(strictModel.title.contains("Private Rule"))
        assertFalse(strictModel.statusText.contains("Private Rule"))
    }

    @Test
    fun activeTransferHubPublishesObservesAndClears() {
        ActiveTransfer.clear()
        assertNull(ActiveTransfer.current())
        assertNull(ActiveTransfer.state.value)

        val control = TransferControl()
        val progress = SyncProgressSnapshot(phase = SyncPhase.UPLOADING, bytesTransferred = 5L, bytesTotal = 10L)
        ActiveTransfer.publish(
            progress = progress,
            source = TransferSource.MANUAL,
            paused = false,
            cancelled = false,
            startedAtMs = 42L,
            control = control,
        )
        val published = ActiveTransfer.current()
        assertNotNull(published)
        assertEquals(progress, published!!.progress)
        assertEquals(TransferSource.MANUAL, published.source)
        assertEquals(42L, published.startedAtMs)
        assertSame(control, published.control)
        assertEquals(published, ActiveTransfer.state.value)

        ActiveTransfer.clearIfControl(TransferControl())
        assertNotNull("unrelated control must not clear", ActiveTransfer.current())
        ActiveTransfer.clearIfControl(control)
        assertNull(ActiveTransfer.current())

        ActiveTransfer.publish(progress, TransferSource.RETRY, paused = true, startedAtMs = 7L)
        assertEquals(TransferSource.RETRY, ActiveTransfer.current()?.source)
        assertTrue(ActiveTransfer.current()?.paused == true)
        ActiveTransfer.clear()
        assertNull(ActiveTransfer.state.value)
    }

    @Test
    fun settingsFormPreservationIncludesNotificationPrivacyToggle() {
        val enabled = AppSettings(hideNotificationContent = true)
        val disabled = AppSettings(hideNotificationContent = false)
        assertFalse(AppSettings().hideNotificationContent)

        val canonical = FormPreservation.settingsFormState(enabled)
        assertTrue(canonical.hideNotificationContent)
        assertFalse(FormPreservation.isSettingsFormDirty(canonical, enabled))
        assertTrue(FormPreservation.isSettingsFormDirty(canonical, disabled))
        assertTrue(
            FormPreservation.isSettingsFormDirty(
                canonical.copy(hideNotificationContent = false),
                enabled,
            ),
        )

        val preserved = FormPreservation.preserveSettings(
            existing = disabled,
            scheduleHours = disabled.scheduleHours,
            networkMode = disabled.networkMode,
            chargingOnly = disabled.chargingOnly,
            minBatteryPercent = disabled.minBatteryPercent,
            themeMode = disabled.themeMode,
            hideNotificationContent = true,
        )
        assertTrue(preserved.hideNotificationContent)
        val preservedDefault = FormPreservation.preserveSettings(
            existing = enabled,
            scheduleHours = enabled.scheduleHours,
            networkMode = enabled.networkMode,
            chargingOnly = enabled.chargingOnly,
            minBatteryPercent = enabled.minBatteryPercent,
            themeMode = enabled.themeMode,
        )
        assertTrue("unspecified hideNotificationContent keeps existing", preservedDefault.hideNotificationContent)
        // Pure helper state does not leak into settings fields unexpectedly.
        assertFalse(FormPreservation.settingsFormState(disabled).hideNotificationContent)
        val state = AppState(settings = enabled)
        val log = SyncLogEntry("id", 1L, "t", "m", true)
        assertTrue(state.copy(logs = listOf(log)).logs.isNotEmpty())
    }

    @Test
    fun formatBytesPromotesUnitWhenRoundingWouldReach1024() {
        assertEquals("1023 KiB", TransferUi.formatBytes(1023L * 1024L))
        assertEquals("1.0 MiB", TransferUi.formatBytes(1048575L))
        assertEquals("1.0 MiB", TransferUi.formatBytes(1048576L))
        assertEquals("1.0 GiB", TransferUi.formatBytes(1024L * 1024L * 1024L - 1L))
        assertEquals("1.0 GiB", TransferUi.formatBytes(1024L * 1024L * 1024L))
    }

    @Test
    fun pausedCardNeverShowsForTerminalDoneOrCancelledSnapshots() {
        val doneWithStalePause = ActiveTransferSnapshot(
            progress = SyncProgressSnapshot(phase = SyncPhase.DONE, ruleName = "Docs"),
            paused = true,
            control = null,
        )
        val doneModel = TransferUi.cardModel(doneWithStalePause)
        assertFalse(doneModel.visible)
        assertFalse(doneModel.paused)
        assertFalse(doneModel.canResume)
        assertFalse(doneModel.canPause)
        assertFalse(doneModel.canCancel)

        val cancelledWithPause = doneWithStalePause.copy(
            progress = doneWithStalePause.progress.copy(phase = SyncPhase.CANCELLED),
            paused = true,
        )
        assertFalse(TransferUi.cardModel(cancelledWithPause).visible)
        val flaggedCancelled = doneWithStalePause.copy(
            progress = doneWithStalePause.progress.copy(phase = SyncPhase.PAUSED),
            cancelled = true,
        )
        assertFalse(TransferUi.cardModel(flaggedCancelled).visible)
    }

    @Test
    fun activeTransferHubPublishIsOwnerScoped() {
        ActiveTransfer.clear()
        val first = TransferControl()
        val second = TransferControl()
        val firstProgress = SyncProgressSnapshot(phase = SyncPhase.UPLOADING, bytesTransferred = 1L, bytesTotal = 2L)
        val secondProgress = SyncProgressSnapshot(phase = SyncPhase.UPLOADING, bytesTransferred = 1L, bytesTotal = 5L)
        assertTrue(ActiveTransfer.publishOwned(first, firstProgress, TransferSource.MANUAL))
        assertSame(first, ActiveTransfer.current()?.control)
        assertFalse(ActiveTransfer.publishOwned(second, secondProgress, TransferSource.PERIODIC))
        assertSame(first, ActiveTransfer.current()?.control)
        ActiveTransfer.clearIfControl(second)
        assertNotNull(ActiveTransfer.current())
        ActiveTransfer.clearIfControl(first)
        assertNull(ActiveTransfer.current())

        // Retained paused snapshot publishes with control=null; a newer run may
        // overwrite it, after which the old owner's paused publish is rejected.
        assertTrue(ActiveTransfer.publishOwned(first, firstProgress, TransferSource.PERIODIC))
        val paused = ActiveTransferSnapshot(
            progress = firstProgress.copy(phase = SyncPhase.PAUSED),
            source = TransferSource.PERIODIC,
            paused = true,
        )
        assertTrue(ActiveTransfer.publishRetainedPaused(first, paused))
        assertNull(ActiveTransfer.current()?.control)
        assertTrue(ActiveTransfer.current()?.paused == true)
        assertTrue(ActiveTransfer.publishOwned(second, secondProgress, TransferSource.RETRY))
        assertSame(second, ActiveTransfer.current()?.control)
        assertFalse(ActiveTransfer.publishRetainedPaused(first, paused))
        assertSame(second, ActiveTransfer.current()?.control)
        assertFalse(ActiveTransfer.publishOwned(first, firstProgress, TransferSource.MANUAL))
        assertSame(second, ActiveTransfer.current()?.control)
        ActiveTransfer.clearIfControl(second)
        assertNull(ActiveTransfer.current())
    }

    @Test
    fun externalSettingsChangeRebasesFormWithoutLoops() {
        val old = AppSettings(scheduleHours = 4, minBatteryPercent = 20)
        val imported = AppSettings(scheduleHours = 12, hideNotificationContent = true, minBatteryPercent = 50)

        // Own-save emission matches the rebased baseline: no rebase loop.
        val ownSave = FormPreservation.reconcileExternalSettingsChange(
            persistedSettings = old,
            lastSeenPersistedSettings = imported,
            formBaseline = old,
            formDirty = false,
        )
        assertFalse(ownSave.rebase)
        assertFalse(ownSave.discardedEdits)

        // Unchanged lastSeen does nothing.
        assertFalse(
            FormPreservation.reconcileExternalSettingsChange(
                persistedSettings = imported,
                lastSeenPersistedSettings = imported,
                formBaseline = old,
                formDirty = true,
            ).rebase,
        )

        // External import change while clean rebases without discarded edits.
        val cleanExternal = FormPreservation.reconcileExternalSettingsChange(
            persistedSettings = imported,
            lastSeenPersistedSettings = old,
            formBaseline = old,
            formDirty = false,
        )
        assertTrue(cleanExternal.rebase)
        assertFalse(cleanExternal.discardedEdits)

        // External change while dirty rebases and reports discarded edits.
        val dirtyExternal = FormPreservation.reconcileExternalSettingsChange(
            persistedSettings = imported,
            lastSeenPersistedSettings = old,
            formBaseline = old,
            formDirty = true,
        )
        assertTrue(dirtyExternal.rebase)
        assertTrue(dirtyExternal.discardedEdits)

        // After rebasing, baseline == persisted and dirty == false => stable.
        val afterRebase = FormPreservation.reconcileExternalSettingsChange(
            persistedSettings = imported,
            lastSeenPersistedSettings = imported,
            formBaseline = imported,
            formDirty = false,
        )
        assertFalse(afterRebase.rebase)
    }

    @Test
    fun redactionContextCacheRetainsDuringLogAndSyncedUpdatesButDropsOnCoreChange() {
        val profile = com.webdavsync.data.ServerProfile(
            id = "p1",
            name = "Home",
            baseUrl = "https://dav.example.com/remote.php/dav/files/alice",
            username = "alice",
            encryptedPassword = "cipher-secret",
        )
        val log1 = SyncLogEntry("l1", 1L, "Sync", "Uploaded secret/photo.jpg", true)
        val log2 = SyncLogEntry("l2", 2L, "Sync", "Uploaded secret/other.jpg", true)
        val baseState = AppState(profiles = listOf(profile), logs = listOf(log1))
        val snapshot1 = SecurityUi.redactionSnapshot(baseState)
        val context1 = SecurityUi.redactionContext(snapshot1)
        var cache = SecurityUi.RedactionContextCacheState().updated(snapshot1, context1)
        assertNotNull(cache.usableContextFor(snapshot1))

        // Logs/synced updates keep using the previous ready context while rebuilding.
        val logsUpdated = SecurityUi.redactionSnapshot(baseState.copy(logs = listOf(log2)))
        assertNotNull(cache.usableContextFor(logsUpdated))
        val syncedUpdated = SecurityUi.redactionSnapshot(baseState.copy(syncedFiles = emptyList()))
        assertNotNull(cache.usableContextFor(syncedUpdated))

        // Redaction level change drops cached context immediately (never weaker/stale).
        val strictSnapshot = SecurityUi.redactionSnapshot(
            baseState.copy(settings = AppSettings(logRedactionLevel = LogRedactionLevel.STRICT.name)),
        )
        assertNull(cache.usableContextFor(strictSnapshot))

        // Profile/rule dictionary change drops cached context until rebuilt.
        val renamed = SecurityUi.redactionSnapshot(
            baseState.copy(profiles = listOf(profile.copy(name = "Renamed"))),
        )
        assertNull(cache.usableContextFor(renamed))
        val context2 = SecurityUi.redactionContext(renamed)
        cache = cache.updated(renamed, context2)
        assertNotNull(cache.usableContextFor(renamed))
    }
}
