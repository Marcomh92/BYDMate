package com.bydmate.app.ui.settings

import com.bydmate.app.split.LauncherAppEntry
import com.bydmate.app.split.SplitAppCatalog
import com.bydmate.app.split.SplitPair
import com.bydmate.app.split.SplitPreferences
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private class FakeSwitcherPrefs(initial: List<String> = emptyList()) : SplitPreferences {
    var switcher: List<String> = initial
        private set
    val persisted = mutableListOf<List<String>>()

    override fun getLastPair(): SplitPair? = null
    override fun saveLastPair(pair: SplitPair) = Unit
    override fun clearLastPair() = Unit
    override fun isFeatureEnabled(): Boolean = true
    override fun setFeatureEnabled(enabled: Boolean) = Unit
    override fun getSwitcherApps(): List<String> = switcher
    override fun setSwitcherApps(pkgs: List<String>) {
        switcher = pkgs
        persisted += pkgs
    }
}

// Plain mockk: the icons are never touched by the ViewModel (it only passes entries
// through), so no Robolectric runtime is needed to construct them.
private fun appEntry(pkg: String): LauncherAppEntry = LauncherAppEntry(pkg, pkg, mockk())

/**
 * [SplitSwitcherAppsViewModel] behavior: initial load, selection edits with immediate
 * persistence, reorder bounds, the retry guard and the load-failure state.
 *
 * Reorder skips uninstalled packages: `moveUp`/`moveDown` swap with the nearest
 * *installed* neighbour, so a stale entry interleaved between two live ones does not
 * absorb the move. The visible row this produces is derived in the test from the same
 * `mapNotNull` the screen uses, to pin the user-visible order, not just the raw list.
 *
 * The stale-selection hint itself is screen logic (selected minus installed, derived in
 * the composable): the ViewModel half pinned here is that a selected package missing from
 * the catalog survives the load, so the screen can still derive the hint.
 *
 * Gap: the hint rule itself (all-selected-gone → missing hint + Show all) lives inline in
 * `SettingsSplitSwitcherScreen` and has no unit-observable seam — asserting it needs a
 * Compose test host (`compose-ui-test`), which is not a declared test dependency.
 * Extracting the derivation to a pure function is a production change and out of scope.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SplitSwitcherAppsViewModelTest {

    private lateinit var catalog: SplitAppCatalog
    private lateinit var testDispatcher: TestDispatcher

    @Before fun setUp() {
        testDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(testDispatcher)
        catalog = mockk()
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
    }

    // ── Initial load ────────────────────────────────────────────────────────

    @Test fun `initial load publishes the persisted selection and the catalog apps`() = runTest(testDispatcher) {
        val apps = listOf(appEntry("pkg.a"), appEntry("pkg.b"))
        coEvery { catalog.loadLauncherApps() } returns apps
        val prefs = FakeSwitcherPrefs(listOf("pkg.b"))

        val vm = SplitSwitcherAppsViewModel(prefs, catalog)
        advanceUntilIdle()

        assertEquals(listOf("pkg.b"), vm.state.value.selectedPkgs)
        assertEquals(apps, vm.state.value.apps)
        assertFalse(vm.state.value.isLoading)
        assertFalse(vm.state.value.loadFailed)
    }

    @Test fun `a selected package missing from the catalog survives the load`() = runTest(testDispatcher) {
        coEvery { catalog.loadLauncherApps() } returns listOf(appEntry("pkg.a"))
        val prefs = FakeSwitcherPrefs(listOf("pkg.gone"))

        val vm = SplitSwitcherAppsViewModel(prefs, catalog)
        advanceUntilIdle()

        assertEquals("the screen derives its stale hint from this pair", listOf("pkg.gone"), vm.state.value.selectedPkgs)
        assertEquals(listOf("pkg.a"), vm.state.value.apps.map { it.pkg })
    }

    // ── Toggle ──────────────────────────────────────────────────────────────

    @Test fun `toggle adds an unselected app at the end and persists it`() = runTest(testDispatcher) {
        coEvery { catalog.loadLauncherApps() } returns emptyList()
        val prefs = FakeSwitcherPrefs(listOf("pkg.a"))
        val vm = SplitSwitcherAppsViewModel(prefs, catalog)
        advanceUntilIdle()

        vm.toggle("pkg.b")

        assertEquals(listOf("pkg.a", "pkg.b"), vm.state.value.selectedPkgs)
        assertEquals(listOf(listOf("pkg.a", "pkg.b")), prefs.persisted)
    }

    @Test fun `toggle removes a selected app and persists the removal`() = runTest(testDispatcher) {
        coEvery { catalog.loadLauncherApps() } returns emptyList()
        val prefs = FakeSwitcherPrefs(listOf("pkg.a", "pkg.b"))
        val vm = SplitSwitcherAppsViewModel(prefs, catalog)
        advanceUntilIdle()

        vm.toggle("pkg.a")

        assertEquals(listOf("pkg.b"), vm.state.value.selectedPkgs)
        assertEquals(listOf(listOf("pkg.b")), prefs.persisted)
    }

    // ── Reorder ─────────────────────────────────────────────────────────────

    private fun installed(vararg pkgs: String) = pkgs.map { appEntry(it) }

    @Test fun `moveUp swaps with the predecessor and persists`() = runTest(testDispatcher) {
        coEvery { catalog.loadLauncherApps() } returns installed("pkg.a", "pkg.b", "pkg.c")
        val prefs = FakeSwitcherPrefs(listOf("pkg.a", "pkg.b", "pkg.c"))
        val vm = SplitSwitcherAppsViewModel(prefs, catalog)
        advanceUntilIdle()

        vm.moveUp("pkg.c")

        assertEquals(listOf("pkg.a", "pkg.c", "pkg.b"), vm.state.value.selectedPkgs)
        assertEquals(listOf(listOf("pkg.a", "pkg.c", "pkg.b")), prefs.persisted)
    }

    @Test fun `moveUp on the first entry is a no-op without persisting`() = runTest(testDispatcher) {
        coEvery { catalog.loadLauncherApps() } returns installed("pkg.a", "pkg.b")
        val prefs = FakeSwitcherPrefs(listOf("pkg.a", "pkg.b"))
        val vm = SplitSwitcherAppsViewModel(prefs, catalog)
        advanceUntilIdle()

        vm.moveUp("pkg.a")

        assertEquals(listOf("pkg.a", "pkg.b"), vm.state.value.selectedPkgs)
        assertTrue(prefs.persisted.isEmpty())
    }

    @Test fun `moveDown swaps with the successor and persists`() = runTest(testDispatcher) {
        coEvery { catalog.loadLauncherApps() } returns installed("pkg.a", "pkg.b", "pkg.c")
        val prefs = FakeSwitcherPrefs(listOf("pkg.a", "pkg.b", "pkg.c"))
        val vm = SplitSwitcherAppsViewModel(prefs, catalog)
        advanceUntilIdle()

        vm.moveDown("pkg.a")

        assertEquals(listOf("pkg.b", "pkg.a", "pkg.c"), vm.state.value.selectedPkgs)
        assertEquals(listOf(listOf("pkg.b", "pkg.a", "pkg.c")), prefs.persisted)
    }

    @Test fun `moveDown on the last entry is a no-op without persisting`() = runTest(testDispatcher) {
        coEvery { catalog.loadLauncherApps() } returns installed("pkg.a", "pkg.b")
        val prefs = FakeSwitcherPrefs(listOf("pkg.a", "pkg.b"))
        val vm = SplitSwitcherAppsViewModel(prefs, catalog)
        advanceUntilIdle()

        vm.moveDown("pkg.b")

        assertEquals(listOf("pkg.a", "pkg.b"), vm.state.value.selectedPkgs)
        assertTrue(prefs.persisted.isEmpty())
    }

    @Test fun `moving an unknown package is a no-op without persisting`() = runTest(testDispatcher) {
        coEvery { catalog.loadLauncherApps() } returns installed("pkg.a")
        val prefs = FakeSwitcherPrefs(listOf("pkg.a"))
        val vm = SplitSwitcherAppsViewModel(prefs, catalog)
        advanceUntilIdle()

        vm.moveUp("pkg.ghost")
        vm.moveDown("pkg.ghost")

        assertEquals(listOf("pkg.a"), vm.state.value.selectedPkgs)
        assertTrue(prefs.persisted.isEmpty())
    }

    @Test fun `moveDown skips a stale entry and swaps with the nearest installed neighbour`() = runTest(testDispatcher) {
        coEvery { catalog.loadLauncherApps() } returns installed("pkg.a", "pkg.b")
        val prefs = FakeSwitcherPrefs(listOf("pkg.a", "pkg.gone", "pkg.b"))
        val vm = SplitSwitcherAppsViewModel(prefs, catalog)
        advanceUntilIdle()

        vm.moveDown("pkg.a")

        // Remove+insert past the stale entry: the stale package shifts in raw storage,
        // but the installed-relative order moves down by exactly one row.
        assertEquals(listOf("pkg.gone", "pkg.b", "pkg.a"), vm.state.value.selectedPkgs)
        assertEquals(
            "the visible picker row moves down by exactly one",
            listOf("pkg.b", "pkg.a"),
            vm.state.value.selectedPkgs.mapNotNull { pkg ->
                vm.state.value.apps.firstOrNull { it.pkg == pkg }
            }.map { it.pkg },
        )
        assertEquals(listOf(listOf("pkg.gone", "pkg.b", "pkg.a")), prefs.persisted)
    }

    @Test fun `moveUp skips a stale entry and swaps with the nearest installed neighbour`() = runTest(testDispatcher) {
        coEvery { catalog.loadLauncherApps() } returns installed("pkg.a", "pkg.b")
        val prefs = FakeSwitcherPrefs(listOf("pkg.a", "pkg.gone", "pkg.b"))
        val vm = SplitSwitcherAppsViewModel(prefs, catalog)
        advanceUntilIdle()

        vm.moveUp("pkg.b")

        // Remove+insert past the stale entry: the stale package shifts in raw storage,
        // but the installed-relative order moves up by exactly one row.
        assertEquals(listOf("pkg.b", "pkg.a", "pkg.gone"), vm.state.value.selectedPkgs)
        assertEquals(
            "the visible picker row moves up by exactly one",
            listOf("pkg.b", "pkg.a"),
            vm.state.value.selectedPkgs.mapNotNull { pkg ->
                vm.state.value.apps.firstOrNull { it.pkg == pkg }
            }.map { it.pkg },
        )
        assertEquals(listOf(listOf("pkg.b", "pkg.a", "pkg.gone")), prefs.persisted)
    }

    @Test fun `moving a stale package itself is a no-op without persisting`() = runTest(testDispatcher) {
        coEvery { catalog.loadLauncherApps() } returns installed("pkg.a", "pkg.b")
        val prefs = FakeSwitcherPrefs(listOf("pkg.a", "pkg.gone", "pkg.b"))
        val vm = SplitSwitcherAppsViewModel(prefs, catalog)
        advanceUntilIdle()

        vm.moveUp("pkg.gone")
        vm.moveDown("pkg.gone")

        assertEquals(listOf("pkg.a", "pkg.gone", "pkg.b"), vm.state.value.selectedPkgs)
        assertTrue(prefs.persisted.isEmpty())
    }

    // ── Show all ────────────────────────────────────────────────────────────

    @Test fun `showAll clears the selection and persists empty`() = runTest(testDispatcher) {
        coEvery { catalog.loadLauncherApps() } returns emptyList()
        val prefs = FakeSwitcherPrefs(listOf("pkg.a", "pkg.b"))
        val vm = SplitSwitcherAppsViewModel(prefs, catalog)
        advanceUntilIdle()

        vm.showAll()

        assertTrue(vm.state.value.selectedPkgs.isEmpty())
        assertEquals(listOf(emptyList<String>()), prefs.persisted)
    }

    // ── Failure and retry ───────────────────────────────────────────────────

    @Test fun `a load failure surfaces loadFailed with an empty app list`() = runTest(testDispatcher) {
        coEvery { catalog.loadLauncherApps() } throws RuntimeException("pm dead")
        val prefs = FakeSwitcherPrefs(listOf("pkg.a"))

        val vm = SplitSwitcherAppsViewModel(prefs, catalog)
        advanceUntilIdle()

        assertTrue(vm.state.value.loadFailed)
        assertFalse(vm.state.value.isLoading)
        assertTrue(vm.state.value.apps.isEmpty())
        assertEquals("the selection is independent of the load", listOf("pkg.a"), vm.state.value.selectedPkgs)
    }

    @Test fun `retry while a load is in flight starts no second load`() = runTest(testDispatcher) {
        val gate = CompletableDeferred<List<LauncherAppEntry>>()
        coEvery { catalog.loadLauncherApps() } coAnswers { gate.await() }
        val prefs = FakeSwitcherPrefs()
        val vm = SplitSwitcherAppsViewModel(prefs, catalog)
        advanceUntilIdle()
        assertTrue("precondition: the first load is still in flight", vm.state.value.isLoading)

        vm.retry()
        advanceUntilIdle()

        coVerify(exactly = 1) { catalog.loadLauncherApps() }
        gate.complete(listOf(appEntry("pkg.a")))
        advanceUntilIdle()
        assertEquals(listOf("pkg.a"), vm.state.value.apps.map { it.pkg })
        assertFalse(vm.state.value.isLoading)
    }

    @Test fun `retry after a failure reloads and clears loadFailed`() = runTest(testDispatcher) {
        coEvery { catalog.loadLauncherApps() } throws RuntimeException("pm dead")
        val prefs = FakeSwitcherPrefs()
        val vm = SplitSwitcherAppsViewModel(prefs, catalog)
        advanceUntilIdle()
        assertTrue("precondition: the first load failed", vm.state.value.loadFailed)

        coEvery { catalog.loadLauncherApps() } returns listOf(appEntry("pkg.a"))
        vm.retry()
        advanceUntilIdle()

        assertFalse(vm.state.value.loadFailed)
        assertFalse(vm.state.value.isLoading)
        assertEquals(listOf("pkg.a"), vm.state.value.apps.map { it.pkg })
        coVerify(exactly = 2) { catalog.loadLauncherApps() }
    }
}
