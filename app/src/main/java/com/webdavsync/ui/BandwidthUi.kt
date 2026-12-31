package com.webdavsync.ui

import com.webdavsync.data.AppSettings
import com.webdavsync.data.FolderRule
import com.webdavsync.sync.Bandwidth

/**
 * Pure XFER-04 UI helpers (JVM unit-testable, no Android/Compose imports):
 * KiB/s field parsing/validation, form field snapshots and summaries.
 *
 * Settings fields accept whole numbers 0..MAX KiB/s (0 = unlimited).
 * Per-rule override fields are blank = inherit global, 0 = explicit unlimited,
 * or a whole number 1..MAX. Invalid input is rejected before saving and never
 * coerced silently by the UI; StateCodec/ConfigArchive have their own safe
 * persisted/import normalization rules documented in those files.
 *
 * Documented limitations (unchanged behavior):
 * - The Wi-Fi/metered profile is sampled once per rule run; a mid-run network
 *   handoff keeps the sampled profile until the next run.
 * - Corrupt persisted bandwidth settings fail open: invalid rule overrides
 *   drop to inherit and invalid global values normalize to 0 (unlimited) or
 *   MAX, never blocking sync. Re-enter a valid limit to restore the cap.
 * - Pause/cancel releases throttling for the current file (finishes at link
 *   speed to the next safe boundary); it never aborts an in-flight PUT
 *   mid-body. The current file may send/consume its remaining bytes.
 */
object BandwidthUi {
    const val MAX_KIBPS = Bandwidth.MAX_LIMIT_KIBPS
    const val UNITS_LABEL = "KiB/s"
    const val HELP_TEXT =
        "Limits pace file body transfers only (uploads/downloads). Control requests, metadata, " +
            "checksums and progress reporting are not throttled. Limits are shared across transfers " +
            "within each rule run; 0 means unlimited. The Wi-Fi/mobile profile is chosen once per " +
            "run, and pause/cancel finishes the current file at full speed before stopping."
    const val SCHEDULE_NOTE =
        "Bandwidth limits do not have a separate schedule or time window. Sync runs only when your " +
            "existing app/rule schedule and conditions allow, and limits apply to those transfers. " +
            "Corrupt saved bandwidth values fail open to unlimited/inherit until re-entered."
    const val OVERRIDE_HELP =
        "Leave a field blank to inherit the app-wide limit, or enter 0 for unlimited on this rule."
    const val UNIT_HINT = "Values are KiB/s (1024 bytes/second); 0 = unlimited."

    data class SettingsFields(
        val uploadText: String = "0",
        val downloadText: String = "0",
        val meteredUploadText: String = "0",
        val meteredDownloadText: String = "0",
    )

    data class RuleOverrideFields(
        val uploadText: String = "",
        val downloadText: String = "",
        val meteredUploadText: String = "",
        val meteredDownloadText: String = "",
    )

    data class SettingsValidation(
        val uploadKiBps: Int? = null,
        val downloadKiBps: Int? = null,
        val meteredUploadKiBps: Int? = null,
        val meteredDownloadKiBps: Int? = null,
        val uploadError: String? = null,
        val downloadError: String? = null,
        val meteredUploadError: String? = null,
        val meteredDownloadError: String? = null,
    ) {
        val valid: Boolean
            get() = uploadError == null && downloadError == null &&
                meteredUploadError == null && meteredDownloadError == null &&
                uploadKiBps != null && downloadKiBps != null &&
                meteredUploadKiBps != null && meteredDownloadKiBps != null
        val firstError: String? get() =
            uploadError ?: downloadError ?: meteredUploadError ?: meteredDownloadError
    }

    data class RuleOverrideValidation(
        val uploadKiBps: Int? = null,
        val downloadKiBps: Int? = null,
        val meteredUploadKiBps: Int? = null,
        val meteredDownloadKiBps: Int? = null,
        val uploadError: String? = null,
        val downloadError: String? = null,
        val meteredUploadError: String? = null,
        val meteredDownloadError: String? = null,
    ) {
        val valid: Boolean
            get() = uploadError == null && downloadError == null &&
                meteredUploadError == null && meteredDownloadError == null
        val firstError: String? get() =
            uploadError ?: downloadError ?: meteredUploadError ?: meteredDownloadError
    }

    fun settingsFields(settings: AppSettings): SettingsFields = SettingsFields(
        uploadText = settings.uploadLimitKiBps.toString(),
        downloadText = settings.downloadLimitKiBps.toString(),
        meteredUploadText = settings.meteredUploadLimitKiBps.toString(),
        meteredDownloadText = settings.meteredDownloadLimitKiBps.toString(),
    )

    fun ruleOverrideFields(rule: FolderRule?): RuleOverrideFields = RuleOverrideFields(
        uploadText = rule?.uploadLimitKiBps?.toString() ?: "",
        downloadText = rule?.downloadLimitKiBps?.toString() ?: "",
        meteredUploadText = rule?.meteredUploadLimitKiBps?.toString() ?: "",
        meteredDownloadText = rule?.meteredDownloadLimitKiBps?.toString() ?: "",
    )

    private fun parseRequired(text: String, label: String): Pair<Int?, String?> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            return null to "$label must be a whole number 0–$MAX_KIBPS KiB/s (0 = unlimited)."
        }
        if (!trimmed.matches(Regex("\\d+"))) {
            return null to "$label must be a whole number 0–$MAX_KIBPS KiB/s."
        }
        val value = trimmed.toIntOrNull()
            ?: return null to "$label must be at most $MAX_KIBPS KiB/s."
        Bandwidth.validateKiBps(value)?.let { return null to "$label: $it" }
        return value to null
    }

    private fun parseOptional(text: String, label: String): Pair<Int?, String?> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null to null
        if (!trimmed.matches(Regex("\\d+"))) {
            return null to "$label must be blank (inherit), 0 (unlimited) or a whole number up to $MAX_KIBPS KiB/s."
        }
        val value = trimmed.toIntOrNull()
            ?: return null to "$label must be at most $MAX_KIBPS KiB/s."
        Bandwidth.validateKiBps(value)?.let { return null to "$label: $it" }
        return value to null
    }

    fun validateSettings(
        uploadText: String,
        downloadText: String,
        meteredUploadText: String,
        meteredDownloadText: String,
    ): SettingsValidation {
        val (upload, uploadError) = parseRequired(uploadText, "Wi-Fi/unmetered upload limit")
        val (download, downloadError) = parseRequired(downloadText, "Wi-Fi/unmetered download limit")
        val (meteredUpload, meteredUploadError) =
            parseRequired(meteredUploadText, "Mobile/metered upload limit")
        val (meteredDownload, meteredDownloadError) =
            parseRequired(meteredDownloadText, "Mobile/metered download limit")
        return SettingsValidation(
            uploadKiBps = upload,
            downloadKiBps = download,
            meteredUploadKiBps = meteredUpload,
            meteredDownloadKiBps = meteredDownload,
            uploadError = uploadError,
            downloadError = downloadError,
            meteredUploadError = meteredUploadError,
            meteredDownloadError = meteredDownloadError,
        )
    }

    fun validateRuleOverrides(
        uploadText: String,
        downloadText: String,
        meteredUploadText: String,
        meteredDownloadText: String,
    ): RuleOverrideValidation {
        val (upload, uploadError) = parseOptional(uploadText, "Rule Wi-Fi/unmetered upload limit")
        val (download, downloadError) = parseOptional(downloadText, "Rule Wi-Fi/unmetered download limit")
        val (meteredUpload, meteredUploadError) =
            parseOptional(meteredUploadText, "Rule mobile/metered upload limit")
        val (meteredDownload, meteredDownloadError) =
            parseOptional(meteredDownloadText, "Rule mobile/metered download limit")
        return RuleOverrideValidation(
            uploadKiBps = upload,
            downloadKiBps = download,
            meteredUploadKiBps = meteredUpload,
            meteredDownloadKiBps = meteredDownload,
            uploadError = uploadError,
            downloadError = downloadError,
            meteredUploadError = meteredUploadError,
            meteredDownloadError = meteredDownloadError,
        )
    }

    /** Effective rule/profile summary for inspector/cards; notes rule overrides. */
    fun inspectorSummary(rule: FolderRule, settings: AppSettings): String {
        val base = Bandwidth.summary(rule, settings)
        return if (Bandwidth.hasRuleOverrides(rule)) "$base · rule overrides applied" else "$base · app-wide"
    }

    fun settingsSummary(settings: AppSettings): String = Bandwidth.settingsSummary(settings)

    fun chipSummary(rule: FolderRule, settings: AppSettings): String? =
        Bandwidth.chipSummary(rule, settings)

    /** Summary for edited rule override fields (null/blank = inherit global). */
    fun previewRuleSummary(settings: AppSettings, rule: RuleOverrideValidation): String =
        Bandwidth.summary(
            unmeteredUpload = rule.uploadKiBps ?: settings.uploadLimitKiBps,
            unmeteredDownload = rule.downloadKiBps ?: settings.downloadLimitKiBps,
            meteredUpload = rule.meteredUploadKiBps ?: settings.meteredUploadLimitKiBps,
            meteredDownload = rule.meteredDownloadKiBps ?: settings.meteredDownloadLimitKiBps,
        )

    fun placeholders(settings: AppSettings, rule: FolderRule? = null): List<String> = listOf(
        rule?.uploadLimitKiBps?.toString() ?: settings.uploadLimitKiBps.toString(),
        rule?.downloadLimitKiBps?.toString() ?: settings.downloadLimitKiBps.toString(),
        rule?.meteredUploadLimitKiBps?.toString() ?: settings.meteredUploadLimitKiBps.toString(),
        rule?.meteredDownloadLimitKiBps?.toString() ?: settings.meteredDownloadLimitKiBps.toString(),
    )
}
