package com.bydmate.app.assistant.services

import android.content.Context
import android.content.Intent
import android.util.Log
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.SystemOutcome
import com.bydmate.app.assistant.ports.SystemPort
import com.bydmate.app.assistant.ports.SystemRequest
import com.bydmate.app.cluster.ClusterMode
import com.bydmate.app.cluster.ClusterVoiceControl
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.navdata.NavPackages
import com.bydmate.app.split.Pane
import com.bydmate.app.split.SplitPair
import com.bydmate.app.split.SplitPreferences
import com.bydmate.app.split.SplitSessionManager
import com.bydmate.app.split.SplitSessionState
import com.bydmate.app.split.SplitStartResult
import com.bydmate.app.ui.theme.ThemeMode
import com.bydmate.app.ui.theme.ThemeModeController
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * [SystemPort] over the head-unit functions: apps, the 1/3 + 2/3 split screen, the navigation
 * keys, screen backlight, theme, guard mode (sentry), Wi-Fi hotspot and cluster projection
 * (Section 4.7).
 *
 * Every function goes through [ActionDispatcher] or the same manager the v1 tools used
 * (`launch_app`, `split_screen`, `headunit_control`, and the dispatch-only `set_sentry`,
 * `set_hotspot`, `set_screen`, `set_cluster_projection`, `go_home`, `go_back`), so the
 * dispatcher's safety gates apply unchanged. Turning the guard mode off is dangerous: the
 * `system_control` tool sends it through the sensitive-action gate before this service runs.
 */
@Singleton
@Suppress("TooManyFunctions") // one small function per head-unit action of the Appendix A enum
class SystemService @Inject constructor(
    private val actionDispatcher: ActionDispatcher,
    private val clusterVoiceControl: ClusterVoiceControl,
    private val themeController: ThemeModeController,
    private val splitPreferences: SplitPreferences,
    private val splitSessionManager: SplitSessionManager,
    private val apps: InstalledAppResolver,
) : SystemPort {

    override suspend fun perform(request: SystemRequest): SystemOutcome =
        when (val action = request.action.trim().lowercase(Locale.ROOT)) {
            ACTION_OPEN_APP -> openApp(request.target)
            ACTION_SPLIT_SCREEN -> splitScreen(request.target)
            ACTION_HOME -> dispatchPlain(KIND_GO_HOME, "Home")
            ACTION_BACK -> dispatchPlain(KIND_GO_BACK, "Back")
            ACTION_SCREEN -> screen(request.value)
            ACTION_THEME -> theme(request.value)
            ACTION_SENTRY -> setSentry(request.value)
            ACTION_HOTSPOT -> setHotspot(request.value)
            ACTION_CLUSTER -> setCluster(request.value)
            else -> SystemOutcome.Failure(PortFailure.UNSUPPORTED)
        }

    private suspend fun dispatchPlain(kind: String, displayName: String): SystemOutcome {
        val result = actionDispatcher.dispatch(
            ActionDef(command = "", displayName = displayName, kind = kind),
            data = null,
        )
        return outcomeOf(result)
    }

    private suspend fun openApp(rawTarget: String?): SystemOutcome {
        val target = rawTarget?.trim().orEmpty()
        if (target.isEmpty()) return SystemOutcome.Failure(PortFailure.FAILED)
        return when (val resolution = apps.resolve(target)) {
            is AppResolution.NotFound -> SystemOutcome.Failure(PortFailure.NOT_FOUND)
            is AppResolution.Ambiguous -> ambiguousApps(resolution.candidates)
            is AppResolution.Found -> {
                val result = actionDispatcher.dispatch(
                    ActionDef(
                        command = "",
                        displayName = "Launch ${resolution.app.label}",
                        kind = KIND_APP_LAUNCH,
                        payload = JSONObject().put("packageName", resolution.app.packageName).toString(),
                    ),
                    data = null,
                )
                if (result.success) SystemOutcome.Done(resolution.app.label) else outcomeOf(result)
            }
        }
    }

    /**
     * `split_screen`: without a target it restores the last saved app pair. With a target (an app
     * name) the app joins the split: an active session swaps the wide (2/3) pane to it, otherwise
     * it is paired with the other app of the saved pair (the target takes the wide pane unless it
     * already is the saved narrow app).
     */
    private suspend fun splitScreen(rawTarget: String?): SystemOutcome {
        if (!splitPreferences.isFeatureEnabled()) return SystemOutcome.Failure(PortFailure.UNSUPPORTED)
        val target = rawTarget?.trim().orEmpty()
        if (target.isEmpty()) {
            val result = splitSessionManager.startLastPair()
                ?: return SystemOutcome.Failure(PortFailure.NOT_FOUND)
            return splitOutcome(result, "split screen")
        }
        return when (val resolution = apps.resolve(target)) {
            is AppResolution.NotFound -> SystemOutcome.Failure(PortFailure.NOT_FOUND)
            is AppResolution.Ambiguous -> ambiguousApps(resolution.candidates)
            is AppResolution.Found -> splitWithApp(resolution.app)
        }
    }

    /**
     * [SystemOutcome] cannot express "several apps match", so the candidate labels travel in a
     * [SystemOutcome.Done] detail behind [AMBIGUOUS_APPS_PREFIX] (`ambiguous_apps:<label>|<label>`).
     * `SystemControlTool` recognises the prefix and reports `ambiguous` instead of done; nothing
     * else reads that detail as a success.
     */
    private fun ambiguousApps(candidates: List<String>): SystemOutcome =
        SystemOutcome.Done(AMBIGUOUS_APPS_PREFIX + candidates.joinToString(CANDIDATE_SEPARATOR))

    private suspend fun splitWithApp(app: InstalledApp): SystemOutcome {
        val active = splitSessionManager.state.value as? SplitSessionState.Active
        if (active != null) {
            val pair = active.pair
            if (pair.narrowPkg == app.packageName || pair.widePkg == app.packageName) {
                return SystemOutcome.Done("${app.label} is already in split screen")
            }
            return splitOutcome(splitSessionManager.changeApp(Pane.WIDE, app.packageName), app.label)
        }
        val saved = splitPreferences.getLastPair() ?: return SystemOutcome.Failure(PortFailure.NOT_FOUND)
        val pair = if (saved.narrowPkg == app.packageName) {
            if (saved.widePkg == app.packageName) return SystemOutcome.Failure(PortFailure.FAILED)
            saved
        } else {
            SplitPair(narrowPkg = saved.narrowPkg, widePkg = app.packageName, narrowSide = saved.narrowSide)
        }
        return splitOutcome(splitSessionManager.start(pair), app.label)
    }

    private fun splitOutcome(result: SplitStartResult, detail: String): SystemOutcome = when (result) {
        SplitStartResult.OK -> SystemOutcome.Done(detail)
        SplitStartResult.FREEFORM_UNAVAILABLE, SplitStartResult.DISABLED -> SystemOutcome.Failure(PortFailure.UNSUPPORTED)
        SplitStartResult.LAUNCH_FAILED -> SystemOutcome.Failure(PortFailure.FAILED)
    }

    /**
     * Screen backlight: `off` (or `0`) turns the screen off after the moving/unknown-speed check
     * of #275; `on` turns it back on. The head unit has no brightness command, so a brightness
     * number turns the screen on and the detail says so instead of pretending it was applied.
     */
    private suspend fun screen(rawValue: String?): SystemOutcome {
        return when (val value = rawValue?.trim()?.lowercase(Locale.ROOT).orEmpty()) {
            VALUE_ON -> setScreen(on = true, note = null)
            VALUE_OFF, "0" -> setScreen(on = false, note = null)
            else -> brightness(value)
        }
    }

    private suspend fun brightness(value: String): SystemOutcome {
        val level = value.toIntOrNull() ?: return SystemOutcome.Failure(PortFailure.FAILED)
        return when {
            level == 0 -> setScreen(on = false, note = null)
            level in 1..100 -> setScreen(on = true, note = BRIGHTNESS_NOTE)
            else -> SystemOutcome.Failure(PortFailure.FAILED)
        }
    }

    @Suppress("TooGenericExceptionCaught") // a failing speed read fails closed instead of crashing the call
    private suspend fun setScreen(on: Boolean, note: String?): SystemOutcome {
        if (!on) {
            val speed = try {
                actionDispatcher.readFreshSpeed()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "screen-off speed read failed: ${error.javaClass.simpleName}")
                null
            }
            // Fail closed: turning the screen off at unknown or non-zero speed is refused.
            // PERMISSION_DENIED is the tool's `blocked` status (screen stays on, reason told).
            if (speed == null || speed < 0 || speed > 0) return SystemOutcome.Failure(PortFailure.PERMISSION_DENIED)
        }
        val result = actionDispatcher.dispatch(
            ActionDef(
                command = "screen",
                displayName = if (on) RuleDisplayLabels.SCREEN_ON else RuleDisplayLabels.SCREEN_OFF,
                kind = "screen",
                payload = if (on) "1" else "0",
            ),
            data = null,
        )
        return when {
            !result.success -> outcomeOf(result)
            note != null -> SystemOutcome.Done(note)
            else -> SystemOutcome.Done(if (on) "screen on" else "screen off")
        }
    }

    private fun theme(rawValue: String?): SystemOutcome {
        val parsed = when (rawValue?.trim()?.lowercase(Locale.ROOT).orEmpty()) {
            "day", ThemeMode.LIGHT.key -> ThemeMode.LIGHT
            "night", ThemeMode.DARK.key -> ThemeMode.DARK
            ThemeMode.AUTO.key -> ThemeMode.AUTO
            else -> return SystemOutcome.Failure(PortFailure.FAILED)
        }
        themeController.setMode(parsed)
        return SystemOutcome.Done("theme: ${parsed.key}")
    }

    private suspend fun setSentry(rawValue: String?): SystemOutcome {
        val on = parseSwitch(rawValue) ?: return SystemOutcome.Failure(PortFailure.FAILED)
        val result = actionDispatcher.dispatch(
            ActionDef(
                command = "sentry",
                displayName = if (on) RuleDisplayLabels.SENTRY_ON else RuleDisplayLabels.SENTRY_OFF,
                kind = "sentry",
                payload = if (on) "1" else "0",
            ),
            data = null,
        )
        return outcomeOf(result)
    }

    private suspend fun setHotspot(rawValue: String?): SystemOutcome {
        val on = parseSwitch(rawValue) ?: return SystemOutcome.Failure(PortFailure.FAILED)
        val result = actionDispatcher.dispatch(
            ActionDef(
                command = "hotspot",
                displayName = if (on) RuleDisplayLabels.HOTSPOT_ON else RuleDisplayLabels.HOTSPOT_OFF,
                kind = "hotspot",
                payload = if (on) "1" else "0",
            ),
            data = null,
        )
        return outcomeOf(result)
    }

    /**
     * Cluster projection through the same [ActionDispatcher] path as the `cluster_projection`
     * automation action; an unreadable state counts as OFF so turning it on still actuates once.
     */
    private suspend fun setCluster(rawValue: String?): SystemOutcome {
        val on = parseSwitch(rawValue) ?: return SystemOutcome.Failure(PortFailure.FAILED)
        val want = if (on) ClusterMode.FULLSCREEN else ClusterMode.OFF
        val before = readClusterProjection()
        val label = readClusterLabel()
        if (before == want) {
            return SystemOutcome.Done(if (on) "$label is already on the cluster" else "projection is not on the cluster")
        }
        val result = actionDispatcher.dispatch(
            ActionDef(
                command = "cluster_projection",
                displayName = RuleDisplayLabels.CLUSTER_PROJECTION,
                kind = "cluster_projection",
                payload = if (on) "1" else "0",
            ),
            data = null,
        )
        return when {
            result.success -> SystemOutcome.Done(label)
            // A daemon restart is a "try again in a minute", not a broken request.
            on && result.daemonRestarting -> SystemOutcome.Failure(PortFailure.UNAVAILABLE)
            else -> SystemOutcome.Failure(PortFailure.FAILED)
        }
    }

    /** Current cluster projection mode; an unreadable state reads as OFF so turning it on still actuates once. */
    @Suppress("TooGenericExceptionCaught") // an unreadable cluster state reads as OFF instead of failing the call
    private suspend fun readClusterProjection(): ClusterMode = try {
        clusterVoiceControl.projectionMode()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w(TAG, "cluster state read failed: ${error.javaClass.simpleName}")
        ClusterMode.OFF
    }

    /** Label of the app projected on the cluster; unknown falls back to [DEFAULT_CLUSTER_APP]. */
    @Suppress("TooGenericExceptionCaught") // an unreadable cluster label falls back to the default app name
    private suspend fun readClusterLabel(): String = try {
        clusterVoiceControl.projectedAppLabel()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w(TAG, "cluster app label read failed: ${error.javaClass.simpleName}")
        null
    } ?: DEFAULT_CLUSTER_APP

    private fun parseSwitch(rawValue: String?): Boolean? =
        when (rawValue?.trim()?.lowercase(Locale.ROOT)) {
            VALUE_ON, "true" -> true
            VALUE_OFF, "false" -> false
            else -> null
        }

    private fun outcomeOf(result: DispatchResult): SystemOutcome =
        if (result.success) SystemOutcome.Done(null) else SystemOutcome.Failure(failureOf(result))

    private fun failureOf(result: DispatchResult): PortFailure = when (result.errorCode) {
        // Same classification as the vehicle service: a missing feature or an allowlist miss is
        // "not available on this car", not a transient failure.
        ERROR_NOT_SUPPORTED, ERROR_NOT_EQUIPPED -> PortFailure.UNSUPPORTED
        ERROR_HELPER_UNREACHABLE -> PortFailure.UNAVAILABLE
        // Any other code (e.g. not_confirmed: the car's own prompt went unanswered) is a plain failure.
        else -> PortFailure.FAILED
    }

    private companion object {
        const val TAG = "SystemService"
        const val ACTION_OPEN_APP = "open_app"
        const val ACTION_SPLIT_SCREEN = "split_screen"
        const val ACTION_HOME = "home"
        const val ACTION_BACK = "back"
        const val ACTION_SCREEN = "screen"
        const val ACTION_THEME = "theme"
        const val ACTION_SENTRY = "sentry"
        const val ACTION_HOTSPOT = "hotspot"
        const val ACTION_CLUSTER = "cluster"
        const val KIND_GO_HOME = "go_home"
        const val KIND_GO_BACK = "go_back"
        const val KIND_APP_LAUNCH = "app_launch"
        const val VALUE_ON = "on"
        const val VALUE_OFF = "off"
        const val BRIGHTNESS_NOTE = "brightness levels are not supported; the screen is on"
        const val DEFAULT_CLUSTER_APP = "Navigator"
        const val ERROR_NOT_SUPPORTED = "not_supported"
        const val ERROR_NOT_EQUIPPED = "not_equipped"
        const val ERROR_HELPER_UNREACHABLE = "helper_unreachable"

        /** Sentinel detail prefix for several matching apps; mirrored in `SystemControlTool`. */
        const val AMBIGUOUS_APPS_PREFIX = "ambiguous_apps:"
        const val CANDIDATE_SEPARATOR = "|"
    }
}

/** One launchable app: the launcher label the driver sees and its package name. */
data class InstalledApp(val label: String, val packageName: String)

/** Outcome of resolving a spoken app name against the installed launcher apps. */
sealed interface AppResolution {
    data class Found(val app: InstalledApp) : AppResolution
    data class NotFound(val name: String) : AppResolution
    data class Ambiguous(val candidates: List<String>) : AppResolution
}

/**
 * Resolves a spoken app name (or alias) to one installed launcher app, ported from the v1
 * `launch_app` / `split_screen` / `app_launch` resolution: aliases for stock head-unit apps fire
 * only when one of their candidate packages is installed; otherwise the launcher labels match
 * exactly first and by substring second.
 */
@Singleton
class InstalledAppResolver @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    suspend fun resolve(name: String): AppResolution {
        val apps = launcherApps() ?: return AppResolution.NotFound(name)
        val needle = name.trim().lowercase(Locale.ROOT)
        val candidates = if (needle == NAVIGATOR_ALIAS) chosenNavigatorPackages() else APP_ALIASES[needle]
        val aliasMatch = candidates?.firstNotNullOfOrNull { pkg -> apps.firstOrNull { it.packageName == pkg } }
        if (aliasMatch != null) return AppResolution.Found(aliasMatch)
        val exact = apps.filter { it.label.lowercase(Locale.ROOT) == needle }
        val matches = exact.ifEmpty { apps.filter { it.label.lowercase(Locale.ROOT).contains(needle) } }
        return when {
            matches.isEmpty() -> AppResolution.NotFound(name)
            matches.size > 1 -> AppResolution.Ambiguous(matches.take(MAX_CANDIDATES).map { it.label })
            else -> AppResolution.Found(matches.single())
        }
    }

    @Suppress("TooGenericExceptionCaught") // a failing package manager lookup resolves to "not found"
    private suspend fun launcherApps(): List<InstalledApp>? = try {
        val packageManager = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        packageManager.queryIntentActivities(intent, 0).map {
            InstalledApp(it.loadLabel(packageManager).toString(), it.activityInfo.packageName)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w(TAG, "launcher app list failed: ${error.javaClass.simpleName}")
        null
    }

    /** The app chosen as the route navigator, in [RouteNavigatorUris.launchPackages] priority order. */
    @Suppress("TooGenericExceptionCaught") // an unreadable preference falls back to the default navigator list
    private fun chosenNavigatorPackages(): List<String> = RouteNavigatorUris.launchPackages(
        try {
            context.getSharedPreferences(RouteNavigatorUris.PREFS_NAME, Context.MODE_PRIVATE)
                .getString(RouteNavigatorUris.KEY_ROUTE_NAVIGATOR, null)
        } catch (error: Exception) {
            // An unreadable preference falls back to the default navigator list.
            Log.w(TAG, "navigator preference read failed: ${error.javaClass.simpleName}")
            null
        },
    )

    private companion object {
        const val TAG = "InstalledAppResolver"
        const val MAX_CANDIDATES = 5
        const val NAVIGATOR_ALIAS = "\u043d\u0430\u0432\u0438\u0433\u0430\u0442\u043e\u0440"
        val YANDEX_MAPS_PACKAGES: List<String> = NavPackages.YANDEX_MAPS.toList()

        // Spoken aliases for stock head-unit apps whose launcher labels are Chinese or English and
        // unreachable by label match. Values are candidate packages in priority order; an alias
        // fires only when one of them is installed on this car. Persisted as unicode escapes for
        // the no-Cyrillic source rule; these are input keywords, never UI copy.
        val APP_ALIASES: Map<String, List<String>> = mapOf(
            "\u044f\u043d\u0434\u0435\u043a\u0441 \u043d\u0430\u0432\u0438\u0433\u0430\u0442\u043e\u0440" to
                listOf("ru.yandex.yandexnavi"),
            "\u044f\u043d\u0434\u0435\u043a\u0441 \u043a\u0430\u0440\u0442\u044b" to YANDEX_MAPS_PACKAGES,
            "\u043a\u0430\u0440\u0442\u044b" to YANDEX_MAPS_PACKAGES,
            "\u043c\u0443\u0437\u044b\u043a\u0430" to listOf("ru.yandex.music"),
            "\u044f\u043d\u0434\u0435\u043a\u0441 \u043c\u0443\u0437\u044b\u043a\u0430" to listOf("ru.yandex.music"),
            "\u043a\u0430\u043c\u0435\u0440\u0430" to listOf("com.byd.avc"),
            "\u043a\u0430\u043c\u0435\u0440\u044b" to listOf("com.byd.avc"),
            "\u0432\u0438\u0434\u0435\u043e\u0440\u0435\u0433\u0438\u0441\u0442\u0440\u0430\u0442\u043e\u0440" to
                listOf("com.byd.cdr"),
            "\u0440\u0435\u0433\u0438\u0441\u0442\u0440\u0430\u0442\u043e\u0440" to listOf("com.byd.cdr"),
            "\u0431\u0440\u0430\u0443\u0437\u0435\u0440" to listOf("com.android.chrome"),
            "\u0445\u0440\u043e\u043c" to listOf("com.android.chrome"),
            "\u044e\u0442\u0443\u0431" to listOf("anddea.youtube", "com.google.android.youtube"),
            "\u043d\u0430\u0441\u0442\u0440\u043e\u0439\u043a\u0438 \u043c\u0430\u0448\u0438\u043d\u044b" to
                listOf("com.byd.carsettings"),
            "\u043d\u0430\u0441\u0442\u0440\u043e\u0439\u043a\u0438 \u0430\u0432\u0442\u043e\u043c\u043e\u0431\u0438\u043b\u044f" to
                listOf("com.byd.carsettings"),
            "\u0444\u0430\u0439\u043b\u044b" to listOf("com.byd.filemanager"),
            "\u0444\u0430\u0439\u043b\u043e\u0432\u044b\u0439 \u043c\u0435\u043d\u0435\u0434\u0436\u0435\u0440" to
                listOf("com.byd.filemanager"),
            "\u0440\u0435\u0436\u0438\u043c\u044b \u0432\u043e\u0436\u0434\u0435\u043d\u0438\u044f" to
                listOf("com.byd.drivemode"),
            "\u0440\u0435\u0436\u0438\u043c \u0432\u043e\u0436\u0434\u0435\u043d\u0438\u044f" to listOf("com.byd.drivemode"),
            "\u0447\u0430\u0441\u043e\u0432\u043e\u0439" to listOf("com.byd.sentrymode"),
            "\u043e\u0445\u0440\u0430\u043d\u0430" to listOf("com.byd.sentrymode"),
            "\u043e\u0445\u0440\u0430\u043d\u043d\u044b\u0439 \u0440\u0435\u0436\u0438\u043c" to listOf("com.byd.sentrymode"),
            "\u0430\u0431\u0440\u043f" to listOf("com.iternio.abrpapp"),
            "\u043c\u0430\u0440\u0448\u0440\u0443\u0442\u043d\u044b\u0439 \u043f\u043b\u0430\u043d\u0438\u0440\u043e\u0432\u0449\u0438\u043a" to
                listOf("com.iternio.abrpapp"),
            "\u043c\u0435\u0434\u0438\u0430\u0446\u0435\u043d\u0442\u0440" to listOf("com.byd.mediacenter"),
            "\u043c\u0435\u0434\u0438\u0430 \u0446\u0435\u043d\u0442\u0440" to listOf("com.byd.mediacenter"),
            "\u043f\u043b\u0435\u0435\u0440" to listOf("com.byd.mediacenter"),
            "\u0442\u0435\u043b\u0435\u0444\u043e\u043d" to listOf("com.byd.bluetoothcall"),
            "\u0437\u0432\u043e\u043d\u043a\u0438" to listOf("com.byd.bluetoothcall"),
        )
    }
}
