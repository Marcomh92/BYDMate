package com.bydmate.app.split

import android.content.Context
import android.graphics.Bitmap
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.vehicle.HelperClient
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import javax.inject.Provider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.robolectric.Shadows

// ─── Shared controller-over-fakes rig ───────────────────────────────────────
//
// One factory for the pill/switch-button controller tests
// (`SplitOverlayControllerSwitcherTest`, `SplitOverlayControllerSwitchButtonsGateTest`,
// `SplitOverlayControllerPaneScopedPickerTest`): the same catalog, the same reflective
// seams, and one mutable preference stub, so a fixture change is made once.
//
// The toggle is a `var` read through `answers` (not a constant `returns`): the
// preference is "read on every visibility sync" by contract, and several tests flip
// it mid-test to prove the read is live.

internal fun Any.readSplitField(name: String): Any? {
    val field = javaClass.getDeclaredField(name)
    field.isAccessible = true
    return field.get(this)
}

internal fun Any.writeSplitField(name: String, value: Any?) {
    val field = javaClass.getDeclaredField(name)
    field.isAccessible = true
    field.set(this, value)
}

/** Fresh catalog per call: nothing shares the icon mocks across tests. */
internal fun switcherCatalogApps(): List<LauncherAppEntry> {
    fun icon(): Bitmap = mockk {
        every { getWidth() } returns 48
        every { getHeight() } returns 48
    }
    return listOf(
        LauncherAppEntry("pkg.narrow", "Narrow", icon()),
        LauncherAppEntry("pkg.wide", "Wide", icon()),
        LauncherAppEntry("pkg.a", "A", icon()),
        LauncherAppEntry("pkg.b", "B", icon()),
    )
}

internal class SplitOverlayFixture {
    val sessionManager: SplitSessionManager = mockk(relaxed = true)
    val helperClient: HelperClient = mockk(relaxed = true)
    val splitPrefs: SplitPreferences = mockk()
    val appCatalog: SplitAppCatalog = mockk(relaxed = true)
    val events = MutableSharedFlow<SplitEvent>(extraBufferCapacity = 4)

    /** Flip mid-test to prove the preference is read live on every visibility sync. */
    var switchButtonsEnabled = true
    var switcherSelection: List<String> = emptyList()
    val pair = SplitPair("pkg.narrow", "pkg.wide", SplitSide.RIGHT)

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    fun controller(): SplitOverlayController {
        every { sessionManager.events } returns events
        every { splitPrefs.getSwitcherApps() } answers { switcherSelection }
        every { splitPrefs.getNarrowSide() } returns SplitSide.RIGHT
        // The persisted default is enabled: a relaxed mock would report false and no
        // switch-button assertion could hold.
        every { splitPrefs.getSwitchButtonsEnabled() } answers { switchButtonsEnabled }
        coEvery { appCatalog.loadLauncherApps() } returns switcherCatalogApps()
        return SplitOverlayController(ctx, Provider { sessionManager }, helperClient, splitPrefs, appCatalog)
    }

    private fun started(controller: SplitOverlayController): SplitOverlayController {
        controller.start(CoroutineScope(Dispatchers.Unconfined + SupervisorJob()))
        idle()
        return controller
    }

    fun startActive(
        narrowSide: SplitSide = SplitSide.RIGHT,
        nativePanes: Boolean = false,
        selection: List<String> = switcherSelection,
    ): SplitOverlayController {
        switcherSelection = selection
        every { sessionManager.state } returns MutableStateFlow(
            SplitSessionState.Active(
                pair.copy(narrowSide = narrowSide), narrowTaskId = 11, wideTaskId = 10,
                nativePanes = nativePanes,
            ),
        )
        return started(controller())
    }

    fun startOn(state: MutableStateFlow<SplitSessionState>): SplitOverlayController {
        every { sessionManager.state } returns state
        return started(controller())
    }

    fun idle() = Shadows.shadowOf(Looper.getMainLooper()).idle()
}

internal fun SplitOverlayController.injectSplitApps(apps: List<LauncherAppEntry>) {
    writeSplitField("launcherApps", apps)
    writeSplitField("appListReady", true)
}

@Suppress("UNCHECKED_CAST")
internal fun SplitPillView.splitSwitchWindowCount(): Int =
    (readSplitField("switchWindows") as Map<*, *>).size
