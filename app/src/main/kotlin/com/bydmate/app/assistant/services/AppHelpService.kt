package com.bydmate.app.assistant.services

import android.content.Context
import android.provider.Settings as AndroidSettings
import android.util.Log
import com.bydmate.app.BuildConfig
import com.bydmate.app.assistant.ports.AppHelpOutcome
import com.bydmate.app.assistant.ports.AppHelpPort
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.cluster.SteeringWheelKeyService
import com.bydmate.app.data.autoservice.AdbVerdict
import com.bydmate.app.data.autoservice.AdbVerdictMonitor
import com.bydmate.app.data.docs.ChangelogGroupKind
import com.bydmate.app.data.docs.ChangelogRelease
import com.bydmate.app.data.docs.DocLanguage
import com.bydmate.app.data.docs.InAppDocsRepository
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.media.MediaSessionListenerService
import com.bydmate.app.service.BootReceiver
import com.bydmate.app.service.TrackingService
import com.bydmate.app.ui.widget.WidgetPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

private const val MAX_HELP_HITS = 3
private const val CHANGELOG_SINGLE_BUDGET = 1_550
private const val MAX_CHANGELOG_VERSION_CHARS = 48
private const val MAX_CHANGELOG_DATE_CHARS = 24

/**
 * [AppHelpPort] over the offline BYDMate documentation and the app's own readiness state
 * (Section 4.7 `app_help`; DPP-002/003 unchanged).
 *
 * The topic routes the lookup:
 * - `status` reads the strictly read-only app readiness snapshot the v1 `get_app_status` returned
 *   (services, ADB helper, autostart, widget, accessibility, notification access) — it never
 *   starts services or repairs permissions;
 * - `changelog` (also `what's new`) renders the latest release compactly within the v1 budget;
 * - anything else is a full-text search over the offline user guide in the voice language.
 *
 * Answers are the v1 tool result JSON documents carried as text; a missing or unreadable source
 * fails with [PortFailure.UNAVAILABLE].
 */
@Singleton
class AppHelpService @Inject constructor(
    private val inAppDocs: InAppDocsRepository,
    private val adbVerdictMonitor: AdbVerdictMonitor,
    private val helperClient: HelperClient,
    @ApplicationContext private val context: Context,
) : AppHelpPort {

    override suspend fun help(topic: String): AppHelpOutcome {
        val normalized = topic.trim()
        if (normalized.isEmpty()) return AppHelpOutcome.Failure(PortFailure.FAILED)
        return when (normalized.lowercase(Locale.ROOT)) {
            TOPIC_STATUS -> statusAnswer()
            TOPIC_CHANGELOG, TOPIC_WHATS_NEW, TOPIC_WHATS_NEW_PLAIN -> changelogAnswer()
            else -> helpAnswer(normalized)
        }
    }

    /** Full-text search over the offline guide; no hits is an answer with an empty list. */
    private suspend fun helpAnswer(query: String): AppHelpOutcome {
        val docLang = DocLanguage.forAppLanguage(currentVoiceLanguage(context, TAG).code)
        val hits = runCatchingCancellable { inAppDocs.searchHelp(query, docLang, MAX_HELP_HITS) }.getOrElse {
            Log.w(TAG, "help search failed: ${it.javaClass.simpleName}")
            return AppHelpOutcome.Failure(PortFailure.UNAVAILABLE)
        }
        val hitsJson = JSONArray(
            hits.map { hit ->
                JSONObject()
                    .put("section_id", hit.sectionId)
                    .put("title", hit.sectionTitle)
                    .put("snippet", hit.snippet)
            },
        )
        val answer = JSONObject().put("lang", docLang.code).put("hits", hitsJson)
        return AppHelpOutcome.Answer(answer.toString())
    }

    /** Latest release of the offline changelog, compacted to the single-release character budget. */
    private suspend fun changelogAnswer(): AppHelpOutcome {
        val docLang = DocLanguage.forAppLanguage(currentVoiceLanguage(context, TAG).code)
        val doc = runCatchingCancellable { inAppDocs.loadChangelog(docLang) }.getOrNull()
            ?: return AppHelpOutcome.Failure(PortFailure.UNAVAILABLE)
        if (doc.releases.isEmpty()) return AppHelpOutcome.Failure(PortFailure.UNAVAILABLE)
        val selected = ChangelogRendering.latestReleases(doc.releases, count = 1)
        if (selected.isEmpty()) return AppHelpOutcome.Failure(PortFailure.UNAVAILABLE)
        val rendered = ChangelogRendering.renderWithinBudget(
            currentAppVersion = BuildConfig.VERSION_NAME,
            langCode = docLang.code,
            releases = selected,
            budgetChars = CHANGELOG_SINGLE_BUDGET,
        )
        return AppHelpOutcome.Answer(rendered)
    }

    /** Readiness snapshot, identical to the v1 `get_app_status` result without the head-unit load. */
    private suspend fun statusAnswer(): AppHelpOutcome {
        val trackingRunning = runCatchingCancellable { TrackingService.isRunning.value }.getOrDefault(false)
        val adbReady = when (adbVerdictMonitor.verdict.value) {
            AdbVerdict.OK -> true
            null -> runCatchingCancellable { helperClient.isAlive() }.getOrDefault(false)
            else -> false
        }
        val autostart = runCatchingCancellable {
            context.getSharedPreferences(BootReceiver.PREFS_NAME, Context.MODE_PRIVATE)
                .getLong(BootReceiver.KEY_LAST_BOOT_TS, 0L) > 0L
        }.getOrDefault(false)
        val widgetReady = runCatchingCancellable {
            WidgetPreferences(context).isEnabled() && AndroidSettings.canDrawOverlays(context)
        }.getOrDefault(false)
        val services = JSONObject()
            .put("tracking", trackingRunning)
            .put(
                "vehicle_data",
                trackingRunning && runCatchingCancellable { TrackingService.vehicleDataConnected.value }.getOrDefault(false),
            )
            .put("adb", adbReady)
            .put("autostart", autostart)
            .put("widget", widgetReady)
            .put("a11y", runCatchingCancellable { SteeringWheelKeyService.isConnected }.getOrDefault(false))
            .put("notifications", runCatchingCancellable { MediaSessionListenerService.isConnected }.getOrDefault(false))
        return AppHelpOutcome.Answer(JSONObject().put("services", services).toString())
    }

    @Suppress("TooGenericExceptionCaught") // keeps the failure in the Result so every call maps it to a typed outcome
    private inline fun <T> runCatchingCancellable(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        Result.failure(error)
    }

    private companion object {
        const val TAG = "AppHelpService"
        const val TOPIC_STATUS = "status"
        const val TOPIC_CHANGELOG = "changelog"
        const val TOPIC_WHATS_NEW = "what's new"
        const val TOPIC_WHATS_NEW_PLAIN = "whats new"
    }
}

/**
 * Compact changelog rendering, ported from the v1 `get_app_changelog` builder: items per group and
 * per-item lengths shrink tier by tier until the document fits the character budget, ending with a
 * version/date header list so the answer never exceeds the budget it promises.
 */
private object ChangelogRendering {

    private val SINGLE_TIERS = listOf(
        6 to 140,
        5 to 120,
        4 to 100,
        3 to 90,
        2 to 80,
        1 to 70,
        1 to 40,
    )

    fun latestReleases(releases: List<ChangelogRelease>, count: Int): List<ChangelogRelease> =
        releases.filterNot { it.version.trim().equals(UNRELEASED, ignoreCase = true) }.take(count)

    fun renderWithinBudget(
        currentAppVersion: String,
        langCode: String,
        releases: List<ChangelogRelease>,
        budgetChars: Int,
    ): String {
        for ((maxItems, maxItemChars) in SINGLE_TIERS) {
            val rendered = render(currentAppVersion, langCode, releases, maxItems, maxItemChars)
            if (rendered.length <= budgetChars) return rendered
        }
        return renderHeadersOnly(currentAppVersion, langCode, releases, budgetChars)
    }

    private fun render(
        currentAppVersion: String,
        langCode: String,
        releases: List<ChangelogRelease>,
        maxItemsPerGroup: Int,
        maxItemChars: Int,
    ): String {
        val arr = JSONArray()
        for (release in releases) {
            val added = collectItems(release, setOf(ChangelogGroupKind.ADDED), maxItemsPerGroup, maxItemChars)
            val fixed = collectItems(release, setOf(ChangelogGroupKind.FIXED), maxItemsPerGroup, maxItemChars)
            val changed = collectItems(
                release,
                setOf(ChangelogGroupKind.CHANGED, ChangelogGroupKind.OTHER),
                maxItemsPerGroup,
                maxItemChars,
            )
            val node = JSONObject()
                .put("version", release.version)
                .put("date", release.date)
            if (added.isNotEmpty()) node.put("added", JSONArray(added))
            if (fixed.isNotEmpty()) node.put("fixed", JSONArray(fixed))
            if (changed.isNotEmpty()) node.put("changed", JSONArray(changed))
            arr.put(node)
        }
        return JSONObject()
            .put("current_version", currentAppVersion)
            .put("lang", langCode)
            .put("releases", arr)
            .toString()
    }

    private fun renderHeadersOnly(
        currentAppVersion: String,
        langCode: String,
        releases: List<ChangelogRelease>,
        budgetChars: Int,
    ): String {
        val buildJson: (String, List<ChangelogRelease>, Int, Int) -> String = { appVersion, list, maxVersion, maxDate ->
            val arr = JSONArray(
                list.map { release ->
                    JSONObject()
                        .put("version", truncate(release.version, maxVersion))
                        .put("date", truncate(release.date, maxDate))
                },
            )
            JSONObject()
                .put("current_version", appVersion)
                .put("lang", langCode)
                .put("releases", arr)
                .toString()
        }
        val full = buildJson(currentAppVersion, releases, Int.MAX_VALUE, Int.MAX_VALUE)
        if (full.length <= budgetChars) return full
        val safeAppVersion = truncate(currentAppVersion, MAX_CHANGELOG_VERSION_CHARS)
        for (limit in releases.size downTo 0) {
            val candidate = buildJson(
                safeAppVersion,
                releases.take(limit),
                MAX_CHANGELOG_VERSION_CHARS,
                MAX_CHANGELOG_DATE_CHARS,
            )
            if (candidate.length <= budgetChars) return candidate
        }
        return JSONObject()
            .put("current_version", truncate(safeAppVersion, 16))
            .put("lang", langCode)
            .put("releases", JSONArray())
            .toString()
    }

    private fun collectItems(
        release: ChangelogRelease,
        kinds: Set<ChangelogGroupKind>,
        maxItems: Int,
        maxItemChars: Int,
    ): List<String> = release.groups
        .asSequence()
        .filter { it.kind in kinds }
        .flatMap { it.items.asSequence() }
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .take(maxItems)
        .map { item -> truncate(item, maxItemChars) }
        .toList()

    private fun truncate(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        var cut = (maxChars - 1).coerceAtLeast(0)
        if (cut > 0 && Character.isHighSurrogate(text[cut - 1])) cut--
        return text.substring(0, cut).trimEnd() + "\u2026"
    }

    private const val UNRELEASED = "Unreleased"
}
