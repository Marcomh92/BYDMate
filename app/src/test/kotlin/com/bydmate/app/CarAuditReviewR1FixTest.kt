package com.bydmate.app

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.res.Configuration
import android.database.Cursor
import android.database.MatrixCursor
import android.database.sqlite.SQLiteException
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.autoservice.AdbVerdictMonitor
import com.bydmate.app.data.car.DashboardBackgroundStore
import com.bydmate.app.data.headunit.HeadUnitMonitorRepository
import com.bydmate.app.data.headunit.HuMetricsParser
import com.bydmate.app.data.headunit.HuProcessInfo
import com.bydmate.app.data.headunit.HuProcessSort
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.vehicle.HelperBootstrap
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.diagnostics.LogRecorder
import com.bydmate.app.keypage.CarLanAddressSource
import com.bydmate.app.ui.settings.StatusMonitorViewModel
import com.bydmate.app.ui.theme.DayNightSource
import com.bydmate.app.ui.theme.ThemeMode
import com.bydmate.app.ui.theme.ThemeModeController
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.w3c.dom.Element
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.xml.parsers.DocumentBuilderFactory

/**
 * RED tests for accepted Codex Round 1 review findings:
 * C1..C11, C13..C14, C16..C23, C25..C32, C38.
 * (C12 is applied directly to CodexR1Batch2ThemeAndBgTest and CodexR2PolishTest.)
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
@Suppress("LargeClass", "TooManyFunctions")
class CarAuditReviewR1FixTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val activeScopes = mutableListOf<CoroutineScope>()
    private val startedControllers = mutableListOf<ThemeModeController>()
    private var savedUiMode: Int = 0

    private val sourceRoot: File by lazy {
        listOf(
            File("src/main/kotlin/com/bydmate/app"),
            File("app/src/main/kotlin/com/bydmate/app"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate app source root from user.dir=${System.getProperty("user.dir")}")
    }

    private val resRoot: File by lazy {
        listOf(
            File("src/main/res"),
            File("app/src/main/res"),
        ).firstOrNull { it.isDirectory }
            ?: error("Could not locate app res root from user.dir=${System.getProperty("user.dir")}")
    }

    @Before
    fun setUp() {
        savedUiMode = app.resources.configuration.uiMode
        clearLocalePrefs()
    }

    @After
    fun tearDown() {
        for (controller in startedControllers) {
            controller.stop()
        }
        startedControllers.clear()
        for (scope in activeScopes) {
            scope.cancel()
        }
        activeScopes.clear()
        setAppNightMode(savedUiMode)
        clearLocalePrefs()
    }

    // ── C1..C6: get_app_changelog edge cases & budget guards ────────────────

    // ── C8..C11: ThemeModeController lifecycle, fallback, warmup, coalescing ─

    @Test
    fun `C8 ThemeModeController previous scope completion never stops a newly started session`() =
        runBlocking {
            val firstQueryEntered = CountDownLatch(1)
            val releaseFirstQuery = CountDownLatch(1)
            val queryNumber = AtomicInteger(0)

            val provider = object : ContentProvider() {
                override fun onCreate(): Boolean = true
                override fun query(
                    uri: Uri,
                    projection: Array<out String>?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                    sortOrder: String?,
                ): Cursor {
                    if (queryNumber.incrementAndGet() == 1) {
                        firstQueryEntered.countDown()
                        releaseFirstQuery.await(5, TimeUnit.SECONDS)
                    }
                    return MatrixCursor(arrayOf("key", "value")).apply {
                        addRow(arrayOf("sys_screen_mode", "2"))
                        addRow(arrayOf("sys_day_or_night", "0"))
                    }
                }

                override fun getType(uri: Uri): String? = null
                override fun insert(uri: Uri, values: ContentValues?): Uri? = null
                override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
                override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
            }
            ShadowContentResolver.registerProviderInternal("carsettings", provider)

            val prefs = LocalePreferences(app)
            prefs.setThemeMode(ThemeMode.AUTO)
            setAppNightMode(Configuration.UI_MODE_NIGHT_NO)

            val controller = ThemeModeController(app, prefs, newHelperClientReturningNull())
                .also { startedControllers += it }
            val scope1 = newScope()
            controller.start(scope1)
            assertTrue("First carsettings query did not start in time", firstQueryEntered.await(2, TimeUnit.SECONDS))

            // Stop session 1 while its IO query is still blocking childJob1 completion, then start session 2.
            controller.stop()
            prefs.setThemeMode(ThemeMode.DARK)
            val scope2 = newScope()
            controller.start(scope2)

            // Let scope1's blocked query finish so childJob1 fires invokeOnCompletion.
            releaseFirstQuery.countDown()
            delay(250L)

            // Session 2 must still be alive and receive SharedPreferences updates.
            prefs.setThemeMode(ThemeMode.LIGHT)
            assertTrue(
                "Stale scope1 completion stopped active scope2 session (mode=${controller.mode.value})",
                waitUntil(1_500L) { controller.mode.value == ThemeMode.LIGHT && !controller.isDark.value },
            )
        }

    @Test
    fun `C9 ThemeModeController falls back to name column when key column query returns null cursor`() =
        runBlocking {
            val queriedProjections = CopyOnWriteArrayList<List<String>>()
            val provider = object : ContentProvider() {
                override fun onCreate(): Boolean = true
                override fun query(
                    uri: Uri,
                    projection: Array<out String>?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                    sortOrder: String?,
                ): Cursor? {
                    val cols = projection?.toList().orEmpty()
                    queriedProjections += cols
                    if ("key" in cols) return null // returns null WITHOUT throwing
                    return MatrixCursor(arrayOf("name", "value")).apply {
                        addRow(arrayOf("sys_screen_mode", "1"))
                    }
                }

                override fun getType(uri: Uri): String? = null
                override fun insert(uri: Uri, values: ContentValues?): Uri? = null
                override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
                override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
            }
            ShadowContentResolver.registerProviderInternal("carsettings", provider)

            LocalePreferences(app).setThemeMode(ThemeMode.AUTO)
            setAppNightMode(Configuration.UI_MODE_NIGHT_YES)

            val controller = ThemeModeController(app, LocalePreferences(app), newHelperClientReturningNull())
                .also { startedControllers += it }
            controller.start(newScope())

            assertTrue(
                "Expected fallback to 'name' after null 'key' cursor -> CAR_SETTINGS_FIXED Day (isDark=false), diag=${ThemeModeController.diagnosticsLine()}",
                waitUntil(2_000L) {
                    !controller.isDark.value && controller.decision.value.source == DayNightSource.CAR_SETTINGS_FIXED
                },
            )
            assertTrue(
                "Expected both 'key' and fallback 'name' queries, got $queriedProjections",
                queriedProjections.any { "key" in it } && queriedProjections.any { "name" in it },
            )
        }

    @Test
    fun `C10 ThemeModeController cold start in DARK warms up carsettings so switching to AUTO never flickers`() =
        runBlocking {
            val provider = FakeCarSettingsProvider(screenMode = "2", dayOrNight = "0")
            ShadowContentResolver.registerProviderInternal("carsettings", provider)

            val prefs = LocalePreferences(app)
            prefs.setThemeMode(ThemeMode.DARK)
            setAppNightMode(Configuration.UI_MODE_NIGHT_NO)

            val controller = ThemeModeController(app, prefs, newHelperClientReturningNull())
                .also { startedControllers += it }
            val scope = newScope()
            controller.start(scope)

            // Give cold-start warmup a chance to populate carScreenMode before manual -> AUTO switch.
            waitUntil(400L) { provider.queryCount.get() >= 1 }

            val observedDark = CopyOnWriteArrayList<Boolean>()
            val collector = scope.launch(Dispatchers.Unconfined) {
                controller.isDark.collect { observedDark += it }
            }
            controller.setMode(ThemeMode.AUTO)
            observedDark += controller.isDark.value
            delay(200L)
            collector.cancel()

            assertTrue(
                "Switching DARK -> AUTO flickered to light ($observedDark, decision=${controller.decision.value})",
                observedDark.all { it },
            )
        }

    @Test
    fun `C11 ThemeModeController setMode AUTO from DARK issues at most one coalesced carsettings refresh`() =
        runBlocking {
            val provider = FakeCarSettingsProvider(screenMode = "2", dayOrNight = "0")
            ShadowContentResolver.registerProviderInternal("carsettings", provider)

            val prefs = LocalePreferences(app)
            prefs.setThemeMode(ThemeMode.DARK)
            setAppNightMode(Configuration.UI_MODE_NIGHT_NO)

            val controller = ThemeModeController(app, prefs, newHelperClientReturningNull())
                .also { startedControllers += it }
            controller.start(newScope())
            delay(300L)

            val queriesBefore = provider.queryCount.get()
            controller.setMode(ThemeMode.AUTO)
            delay(300L)
            val delta = provider.queryCount.get() - queriesBefore

            assertTrue(
                "setMode(AUTO) from DARK must issue at most 1 coalesced carsettings query, issued $delta",
                delta <= 1,
            )
        }

    // ── C16: HuMetricsParser.prepareProcessList PID/exact-name priority ─────

    @Test
    fun `C16 HuMetricsParser prepareProcessList never marks child subprocess as self and matches truncated cmdline by pid`() {
        val childOnly = listOf(
            HuProcessInfo(
                pid = 555,
                name = "com.bydmate.app:remote",
                cpuPercent = 3.5,
                rssMb = 120,
                displayLabel = "com.bydmate.app:remote",
            ),
        )
        val case1 = HuMetricsParser.prepareProcessList(
            processes = childOnly,
            appPackageName = "com.bydmate.app",
            appDisplayLabel = "BYDMate",
            appPssMb = 583,
            appPid = 100,
            sortBy = HuProcessSort.CPU,
        )
        val childResult = case1.single { it.pid == 555 }
        assertFalse("Child process :remote must not be marked isSelfApp", childResult.isSelfApp)
        val embeddedSelf = case1.singleOrNull { it.pid == 100 }
        assertNotNull("Missing main process pid=100 must be embedded when only child is present", embeddedSelf)
        assertTrue("Embedded main process must have isSelfApp=true", embeddedSelf!!.isSelfApp)
        assertEquals(583, embeddedSelf.rssMb)

        val truncatedSelf = listOf(
            HuProcessInfo(
                pid = 100,
                name = "com.bydmate.ap",
                cpuPercent = 7.1,
                rssMb = 410,
                displayLabel = "com.bydmate.ap",
            ),
        )
        val case2 = HuMetricsParser.prepareProcessList(
            processes = truncatedSelf,
            appPackageName = "com.bydmate.app",
            appDisplayLabel = "BYDMate",
            appPssMb = 583,
            appPid = 100,
            sortBy = HuProcessSort.CPU,
        )
        assertEquals("Truncated main process matching appPid must not be duplicated", 1, case2.size)
        assertTrue("Existing entry matching appPid must be marked isSelfApp=true", case2.single().isSelfApp)
    }

    // ── C26: LogRecorder deletes orphaned header-only file on exec throw ────

    @Test
    fun `C26 LogRecorder deletes orphaned header-only file when logcat exec throws`() = runBlocking {
        LogRecorder.candidateDirs(app).forEach { dir ->
            dir.listFiles().orEmpty()
                .filter { it.name.startsWith("bydmate_logs_") }
                .forEach { it.delete() }
        }
        val recorder = LogRecorder(appContext = app) {
            throw IOException("exec failed")
        }
        var createdFile: File? = null
        val result = recorder.start { target ->
            createdFile = target
            target.writeText("header\n")
        }

        assertTrue("Expected StartResult.Failed when exec throws, got $result", result is LogRecorder.StartResult.Failed)
        val target = createdFile
        assertNotNull("headerWriter should have been invoked", target)
        assertFalse("Orphaned header-only log file must be deleted on exec error: ${target!!.absolutePath}", target.exists())
        val leftovers = target.parentFile?.listFiles().orEmpty().filter { it.name.startsWith("bydmate_logs_") }
        assertEquals("No bydmate_logs_* files should remain after failed start", emptyList<File>(), leftovers)
    }

    // ── C25: StatusMonitorViewModel cancels/ignores stale log scan ──────────

    @Test
    fun `C25 StatusMonitorViewModel refreshLatestRecordedLog discards stale scan behind newer request`() =
        runBlocking {
            val testDispatcher = UnconfinedTestDispatcher()
            Dispatchers.setMain(testDispatcher)
            val tmpDir = Files.createTempDirectory("c25-log-scan").toFile()
            val oldFile = File(tmpDir, "bydmate_logs_20261101_000000.txt").apply { writeText("old payload") }
            val newFile = File(tmpDir, "bydmate_logs_20261210_000000.txt").apply { writeText("new payload") }
            val firstStarted = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val callCount = AtomicInteger(0)

            mockkObject(LogRecorder.Companion)
            try {
                every { LogRecorder.candidateDirs(any()) } returns listOf(tmpDir)
                every { LogRecorder.findLatestLogFile(any()) } answers {
                    if (callCount.incrementAndGet() == 1) {
                        firstStarted.countDown()
                        releaseFirst.await(5, TimeUnit.SECONDS)
                        oldFile
                    } else {
                        newFile
                    }
                }

                val vm = createStatusMonitorVm()
                vm.refreshLatestRecordedLog()
                assertTrue("First log scan did not start in time", firstStarted.await(2, TimeUnit.SECONDS))

                vm.refreshLatestRecordedLog()
                assertTrue(
                    "Second scan did not publish ${newFile.name}",
                    waitUntil(2_000L) { vm.latestRecordedLog.value?.name == newFile.name },
                )

                releaseFirst.countDown()
                delay(200L)

                assertEquals(
                    "Stale log scan must not overwrite newer refreshLatestRecordedLog result",
                    newFile.name,
                    vm.latestRecordedLog.value?.name,
                )
            } finally {
                releaseFirst.countDown()
                unmockkObject(LogRecorder.Companion)
                Dispatchers.resetMain()
                tmpDir.deleteRecursively()
            }
        }

    // ── C13, C14, C17..C23, C27..C32, C38: UI & localization contracts ──────

    @Test
    fun `C13 SettingsStatusMonitor tableNestedScroll checks consumed y before swallowing available y`() {
        val src = stripComments(readAppSource("ui/settings/SettingsStatusMonitor.kt"))
        val procSection = sliceBetween(src, "private fun HuTopProcessesTable(", "private fun HuProcessRow(")
        val nestedBody = sliceBetween(procSection, "val tableNestedScroll", "Surface(")
        val postScroll = sliceBetween(nestedBody, "override fun onPostScroll", "override suspend fun onPostFling")
        val postFling = nestedBody.substringAfter("override suspend fun onPostFling")

        assertTrue(
            "tableNestedScroll.onPostScroll must inspect consumed.y so boundary scrolls pass to parent",
            postScroll.contains("consumed.y"),
        )
        assertTrue(
            "tableNestedScroll.onPostFling must inspect consumed.y so boundary flings pass to parent",
            postFling.contains("consumed.y"),
        )
    }

    @Test
    fun `C14 HeadUnitMonitorCard temp tile sets subtitle to null when cpuTempC is null`() {
        val src = stripComments(readAppSource("ui/settings/SettingsStatusMonitor.kt"))
        val huSection = sliceBetween(src, "private fun HeadUnitMonitorCard(", "private fun HuTopProcessesTable(")
        val tempTile = sliceBetween(huSection, "settings_hu_temp_label", "settings_hu_storage_label")

        assertFalse(
            "Temp HuMetricTile must not unconditionally pass subtitle = thermalLabel",
            Regex("""subtitle\s*=\s*thermalLabel\s*,""").containsMatchIn(tempTile),
        )
        assertTrue(
            "Temp HuMetricTile subtitle must gate thermalLabel on snapshot.cpuTempC != null",
            tempTile.contains("cpuTempC") && Regex("""subtitle\s*=[\s\S]*?null""").containsMatchIn(tempTile),
        )
    }

    @Test
    fun `C17 C18 C19 HuTopProcessesTable scrolls to top on sort, drops index key, narrows cols, and scales height`() {
        val src = stripComments(readAppSource("ui/settings/SettingsStatusMonitor.kt"))
        val constants = parseDpOrIntConstants(src)
        val procSection = sliceBetween(src, "private fun HuTopProcessesTable(", "private fun HuProcessRow(")
        val rowSection = sliceBetween(src, "private fun HuProcessRow(", "private fun thermalStatusLabel(")

        // C17: listState + LaunchedEffect(sort) + stable key without index
        assertTrue("HuTopProcessesTable must use rememberLazyListState()", procSection.contains("rememberLazyListState("))
        assertTrue(
            "HuTopProcessesTable must reset scroll to 0 on sort change via LaunchedEffect(sort)",
            Regex("""LaunchedEffect\s*\(\s*sort\s*\)[\s\S]*?scrollToItem\s*\(\s*0\s*\)""").containsMatchIn(procSection),
        )
        assertTrue(
            "HuTopProcessesTable LazyColumn must wire state =",
            Regex("""LazyColumn\s*\([\s\S]*?state\s*=""").containsMatchIn(procSection),
        )
        val keyMatch = Regex("""key\s*=\s*\{([^}]*)\}""").find(procSection)
        assertNotNull("HuTopProcessesTable must define a LazyColumn key", keyMatch)
        val keyExpr = keyMatch!!.groupValues[1].substringAfter("->")
        assertFalse(
            "LazyColumn key must not include positional index: $keyExpr",
            keyExpr.contains("index"),
        )

        // C18: numeric CPU/RAM column widths <= 78.dp in both header and row
        val widths = extractWidthDps(procSection, constants) + extractWidthDps(rowSection, constants)
        assertTrue("Expected at least 4 numeric column .width() calls, found $widths", widths.size >= 4)
        assertTrue(
            "CPU/RAM column widths must be <= 78.dp for narrow panes, found $widths",
            widths.all { it <= 78 },
        )

        // C19: fontScale / LocalDensity scaling on list height
        assertTrue(
            "HuTopProcessesTable must scale list height using fontScale / LocalDensity",
            procSection.contains("fontScale") || procSection.contains("LocalDensity"),
        )
    }

    @Test
    fun `C20 C21 C22 ServiceTrafficLightCard adds onClickLabel, adaptive BoxWithConstraints, and !adbChecking guard`() {
        val src = stripComments(readAppSource("ui/settings/SettingsStatusMonitor.kt"))
        val trafficSection = sliceBetween(src, "private fun ServiceTrafficLightCard(", "private fun TrafficCard(")
        val trafficCard = sliceBetween(src, "private fun TrafficCard(", "private fun HeadUnitMonitorCard(")

        // C20: onClickLabel on clickable TrafficCard
        assertTrue(
            "TrafficCard clickable modifier must pass onClickLabel",
            Regex("""clickable\s*\([\s\S]*?onClickLabel\s*=""").containsMatchIn(trafficCard),
        )

        // C21: BoxWithConstraints adapting chunked(2) vs chunked(3)
        assertTrue(
            "ServiceTrafficLightCard must adapt columns (chunked(2) vs chunked(3)) inside BoxWithConstraints",
            trafficSection.contains("BoxWithConstraints") &&
                trafficSection.contains("chunked(2)") &&
                trafficSection.contains("chunked(3)"),
        )

        // C22: adbOk = !adbChecking && adbVerdict == AdbVerdict.OK
        assertTrue(
            "ServiceTrafficLightCard must require !adbChecking in adbOk",
            Regex(
                """val\s+adbOk\s*=\s*(?:!adbChecking\s*&&\s*adbVerdict\s*==\s*AdbVerdict\.OK|adbVerdict\s*==\s*AdbVerdict\.OK\s*&&\s*!adbChecking)""",
            ).containsMatchIn(trafficSection),
        )
    }

    @Test
    fun `C23 all 7 locales qualify settings_hu_storage_free_of percentage as used`() {
        val usedKeywords = listOf("занято", "занята", "used", "usado", "zajęte", "已用")
        val missing = mutableListOf<String>()
        for (dirName in ALL_LOCALE_DIRS) {
            val stringsFile = File(resRoot, "$dirName/strings.xml")
            assertTrue("Missing $dirName/strings.xml", stringsFile.isFile)
            val strings = parseStringsXml(stringsFile)
            val value = strings["settings_hu_storage_free_of"].orEmpty()
            if (usedKeywords.none { kw -> value.contains(kw, ignoreCase = true) }) {
                missing += "$dirName: '$value'"
            }
        }
        assertEquals(
            "settings_hu_storage_free_of must clarify percentage is used:\n${missing.joinToString("\n")}",
            emptyList<String>(),
            missing,
        )
    }

    @Test
    fun `C27 WelcomeScreen AdbStep is vertically scrollable while keeping nav buttons accessible`() {
        val src = stripComments(readAppSource("ui/welcome/WelcomeScreen.kt"))
        val adbStepLayout = sliceBetween(src, "private fun AdbStep(", "if (helpOpen)")
        assertTrue(
            "AdbStep layout must use verticalScroll so short landscape windows never clip content",
            adbStepLayout.contains("verticalScroll("),
        )
        assertTrue(
            "AdbStep must keep welcome_back_button and welcome_next_button reachable",
            adbStepLayout.contains("welcome_back_button") && adbStepLayout.contains("welcome_next_button"),
        )
    }

    @Test
    fun `C28 AppNavigationRail falls back to verticalScroll on short heights under 360 dp`() {
        val src = stripComments(readAppSource("ui/navigation/AppNavigation.kt"))
        val railBody = sliceBetween(src, "private fun AppNavigationRail(", "private fun NavTabIconBox(")
        assertTrue(
            "AppNavigationRail must support verticalScroll fallback for short heights",
            railBody.contains("verticalScroll"),
        )
        assertTrue(
            "AppNavigationRail must guard short heights (< 360.dp) with BoxWithConstraints or 360 threshold",
            railBody.contains("360") || railBody.contains("BoxWithConstraints"),
        )
    }

    @Test
    fun `C29 C30 SettingsScreen clears search on BackHandler and sets singlePaneDetailOpen on 2-pane select`() {
        val src = stripComments(readAppSource("ui/settings/SettingsScreen.kt"))
        val screenBody = sliceBetween(src, "fun SettingsScreen(", "private fun SettingsTopBar(")

        // C29: BackHandler clearing searchQuery when searchQuery.isNotBlank()
        assertTrue(
            "SettingsScreen must register BackHandler(enabled = searchQuery.isNotBlank()) { searchQuery = \"\" }",
            Regex("""BackHandler\s*\(\s*enabled\s*=\s*searchQuery\.isNotBlank\(\)\s*\)\s*\{[\s\S]*?searchQuery\s*=\s*""""")
                .containsMatchIn(screenBody),
        )

        // C30: 2-pane SettingsRail onSelect also sets singlePaneDetailOpen = true
        val twoPaneBlock = sliceBetween(screenBody, "if (isTwoPane) {", "} else if (searchQuery.isNotBlank())")
        val twoPaneOnSelect = sliceBetween(twoPaneBlock, "onSelect = {", "onOpenDonate =")
        assertTrue(
            "2-pane SettingsRail onSelect must set singlePaneDetailOpen = true for orientation changes",
            twoPaneOnSelect.contains("singlePaneDetailOpen = true"),
        )
    }

    @Test
    fun `C31 TripsScreen reduces row start padding to 28 dp or less for narrow Hybrid widths`() {
        val src = stripComments(readAppSource("ui/trips/TripsScreen.kt"))
        val headersAndRows = sliceBetween(src, "private fun ColumnHeaders(", "private fun HybridTripCells(")
        val startPaddings = Regex("""padding\s*\([^)]*start\s*=\s*(\d+)\.dp""")
            .findAll(headersAndRows)
            .map { it.groupValues[1].toInt() }
            .toList()
        assertTrue("Expected row start paddings in ColumnHeaders/TripRow", startPaddings.isNotEmpty())
        assertTrue(
            "TripsScreen ColumnHeaders/TripRow start padding must be <= 28.dp, found $startPaddings",
            startPaddings.all { it <= 28 },
        )
    }

    @Test
    fun `C32 TechPanelScreen TechRow allows 2 lines on label and keeps single-line ellipsis on value`() {
        val src = stripComments(readAppSource("ui/tech/TechPanelScreen.kt"))
        val techRowBody = sliceBetween(src, "internal fun TechRow(", "internal fun PairRow(")
        val labelBlock = techRowBody.substringAfter("Text(").substringBefore("Text(")
        val valueBlock = techRowBody.substringAfterLast("Text(")

        assertTrue(
            "TechRow label Text must allow maxLines = 2, got: $labelBlock",
            Regex("""maxLines\s*=\s*2\b""").containsMatchIn(labelBlock),
        )
        assertTrue(
            "TechRow value Text must keep maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis, got: $valueBlock",
            Regex("""maxLines\s*=\s*1\b""").containsMatchIn(valueBlock) &&
                Regex("""softWrap\s*=\s*false\b""").containsMatchIn(valueBlock) &&
                valueBlock.contains("TextOverflow.Ellipsis"),
        )
    }

    @Test
    fun `C38 DashboardScreen StatCard does not hardcode fillMaxHeight internally`() {
        val dashSrc = stripComments(readAppSource("ui/dashboard/DashboardScreen.kt"))
        val statCardBody = sliceBetween(dashSrc, "internal fun StatCard(", "private fun PlaceholderText(")
        assertFalse(
            "StatCard must not hardcode fillMaxHeight() inside its own Card/Column",
            statCardBody.contains("fillMaxHeight()"),
        )
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    private fun clearLocalePrefs() {
        app.getSharedPreferences(LocalePreferences.FILE, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun setAppNightMode(uiMode: Int) {
        val config = Configuration(app.resources.configuration)
        config.uiMode = uiMode
        @Suppress("DEPRECATION")
        app.resources.updateConfiguration(config, app.resources.displayMetrics)
    }

    private fun newScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default).also { activeScopes += it }

    private suspend fun waitUntil(timeoutMs: Long = 3_500L, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            delay(25L)
        }
        return condition()
    }

    private fun newHelperClientReturningNull(): HelperClient =
        mockk<HelperClient>(relaxed = true).also {
            coEvery { it.readBatch(any()) } returns null
        }

    private fun createStatusMonitorVm(): StatusMonitorViewModel = StatusMonitorViewModel(
        appContext = app,
        huMonitorRepository = mockk<HeadUnitMonitorRepository>(relaxed = true),
        lanAddressSource = CarLanAddressSource { "127.0.0.1" },
        localePreferences = LocalePreferences(app),
        backgroundStore = mockk<DashboardBackgroundStore>(relaxed = true),
        ruleDao = mockk<RuleDao>(relaxed = true),
        vehicleKindMonitor = mockk<VehicleKindMonitor>(relaxed = true),
        adbVerdictMonitor = mockk<AdbVerdictMonitor>(relaxed = true),
        helperClient = mockk<HelperClient>(relaxed = true),
        helperBootstrap = mockk<HelperBootstrap>(relaxed = true),
    )

    private fun parseDpOrIntConstants(source: String): Map<String, Int> {
        val map = mutableMapOf<String, Int>()
        Regex("""(?:const\s+)?val\s+([A-Za-z0-9_]+)\s*=\s*(\d+)(?:\.dp)?""").findAll(source).forEach { m ->
            map[m.groupValues[1]] = m.groupValues[2].toInt()
        }
        return map
    }

    private fun extractWidthDps(section: String, constants: Map<String, Int>): List<Int> {
        val result = mutableListOf<Int>()
        Regex("""\.width\s*\(\s*([A-Za-z0-9_]+)(?:\.dp)?\s*\)""").findAll(section).forEach { m ->
            val token = m.groupValues[1]
            val value = token.toIntOrNull() ?: constants[token]
            if (value != null) result += value
        }
        return result
    }

    private fun readAppSource(relativePath: String): String {
        val file = File(sourceRoot, relativePath)
        assertTrue("Expected source file does not exist: ${file.path}", file.isFile)
        return file.readText()
    }

    private fun sliceBetween(source: String, startMarker: String, endMarker: String): String {
        assertTrue("Missing start marker '$startMarker'", source.contains(startMarker))
        val afterStart = source.substringAfter(startMarker)
        assertTrue("Missing end marker '$endMarker' after '$startMarker'", afterStart.contains(endMarker))
        return afterStart.substringBefore(endMarker)
    }

    private fun parseStringsXml(file: File): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, String>(nodes.length)
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            val name = el.getAttribute("name")
            if (name.isNotBlank()) {
                map[name] = el.textContent ?: ""
            }
        }
        return map
    }

    private fun stripComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            i = when {
                source.startsWith("//", i) -> {
                    val nl = source.indexOf('\n', i + 2)
                    if (nl == -1) source.length else nl
                }
                source.startsWith("/*", i) -> skipBlockComment(source, i, out)
                source.startsWith("\"\"\"", i) -> {
                    val close = source.indexOf("\"\"\"", i + 3)
                    val end = if (close == -1) source.length else close + 3
                    out.append(source, i, end)
                    end
                }
                source[i] == '"' || source[i] == '\'' -> copyQuotedLiteral(source, i, source[i], out)
                else -> {
                    out.append(source[i])
                    i + 1
                }
            }
        }
        return out.toString()
    }

    private fun skipBlockComment(source: String, startIndex: Int, out: StringBuilder): Int {
        var i = startIndex + 2
        var depth = 1
        while (i < source.length && depth > 0) {
            when {
                source.startsWith("/*", i) -> {
                    depth++
                    i += 2
                }
                source.startsWith("*/", i) -> {
                    depth--
                    i += 2
                }
                else -> {
                    if (source[i] == '\n') out.append('\n')
                    i++
                }
            }
        }
        return i
    }

    private fun copyQuotedLiteral(
        source: String,
        startIndex: Int,
        quote: Char,
        out: StringBuilder,
    ): Int {
        out.append(quote)
        var i = startIndex + 1
        while (i < source.length) {
            val c = source[i]
            out.append(c)
            if (c == '\\' && i + 1 < source.length) {
                out.append(source[i + 1])
                i += 2
            } else {
                i++
                if (c == quote) break
            }
        }
        return i
    }

    private class FakeCarSettingsProvider(
        @Volatile var screenMode: String = "1",
        @Volatile var dayOrNight: String = "0",
    ) : ContentProvider() {
        val queryCount = AtomicInteger(0)

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            queryCount.incrementAndGet()
            val usesName = projection?.any { it == "name" } == true || selection?.contains("name") == true
            if (usesName) throw SQLiteException("no such column: name")
            return MatrixCursor(arrayOf("key", "value")).apply {
                addRow(arrayOf("sys_screen_mode", screenMode))
                addRow(arrayOf("sys_day_or_night", dayOrNight))
            }
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }

    private companion object {
        val ALL_LOCALE_DIRS = listOf(
            "values",
            "values-be",
            "values-en",
            "values-es",
            "values-pl",
            "values-pt",
            "values-zh",
        )
    }
}
