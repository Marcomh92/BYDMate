package com.bydmate.app.ui.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.R
import com.bydmate.app.agent.cards.AssistantCard
import com.bydmate.app.agent.cards.testCardSurfaceArbiter
import com.bydmate.app.data.automation.ConfirmOverlayManager
import com.bydmate.app.agent.choice.ChoiceClock
import com.bydmate.app.agent.choice.ChoicePresenter
import com.bydmate.app.agent.choice.ChoiceSelectionBridge
import com.bydmate.app.agent.choice.ChoiceSession
import com.bydmate.app.agent.choice.ChoiceSessionManager
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSettings

/**
 * Window-contract pins for the card overlay: flags/type/format/gravity, docking, the overlay
 * theme + countdown-ring wiring, RU+EN strings, and the no-new-permissions invariant.
 *
 * The window attributes are asserted behaviorally off the real attached LayoutParams; the
 * compose/theme wiring is pinned by source scan (the same guard style as ThemeColorGuardTest and
 * ChoiceOverlayRingTest — there is no compose-test dependency on the classpath).
 * The window handle's params are read via reflection (private WindowHandle shape); that name must
 * move together with CardOverlayManager renames — a pragmatic compromise with no production hook.
 *
 * Adversary notes (T3 glue: happy path + failure path of each contract):
 * - the window must be focusable-never (FLAG_NOT_FOCUSABLE) yet touchable (no FLAG_NOT_TOUCHABLE,
 *   or the ✕/actions could never be tapped), modal-never (taps outside reach Maps), and pinned to
 *   the screen (LAYOUT_IN_SCREEN), with no focus/watcher extras sneaking in (INV-306 mirror).
 * - TYPE_APPLICATION_OVERLAY + TRANSLUCENT + TOP|START are the exact overlay recipe; any drift
 *   breaks placement or blending on the DiLink head unit.
 * - x/y must dock the card at the pill x below the dialog — a drift here floats the card over
 *   navigation.
 * - the manager must wrap content in BYDMateOverlayTheme(applyFontScale = true) and use theme
 *   tokens only (PAT-008); the ✕ must be the shared CountdownCloseButton keyed by card id with
 *   the card TTL, closing through closeCard and dispatching through dispatchAction.
 * - every card_* string used in code must resolve at runtime and ship in both RU and EN with
 *   the waiver, identical key sets, distinct translations, and matching format placeholders.
 * - raw-Color policing is owned by ThemeColorGuardTest (it auto-discovers every file under
 *   ui/), so this file pins only U4 wiring, not token usage.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CardOverlayFlagsTest {

    private lateinit var app: Context
    private lateinit var sessions: ChoiceSessionManager
    private lateinit var manager: CardOverlayManager

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        ShadowSettings.setCanDrawOverlays(true)
        sessions = ChoiceSessionManager(FakeChoicePresenter(), ChoiceClock { 0L }, ChoiceSelectionBridge(ChoiceClock { 0L }))
        manager = CardOverlayManager(app, testCardSurfaceArbiter())
        val metrics = app.resources.displayMetrics
        manager.onAnchor(OverlayGeometry(x = 24, pillBottomY = 60, dialogBottomY = 100, screenHeightPx = metrics.heightPixels))
        assertTrue(manager.show(weatherCard()))
    }

    @After
    fun tearDown() {
        ConfirmOverlayManager.clearSurfaceListeners()
        manager.hide("flags-1")
        ShadowLooper.idleMainLooper(1, TimeUnit.HOURS)
    }

    @Test fun `window carries the non-focusable touch-modal layout-in-screen contract`() {
        // The framework may OR in surface bits (e.g. FLAG_HARDWARE_ACCELERATED) at attach time,
        // so pin the required contract bits by containment rather than exact equality.
        val flags = windowParams().flags

        assertTrue(
            "the card must never take key focus from navigation",
            flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0,
        )
        assertTrue(
            "taps outside the card must reach Maps",
            flags and WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL != 0,
        )
        assertTrue(
            "the card must pin to the screen coordinates",
            flags and WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN != 0,
        )
    }

    @Test fun `window type is the application overlay`() {
        assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, windowParams().type)
    }

    @Test fun `pixel format is translucent`() {
        assertEquals(PixelFormat.TRANSLUCENT, windowParams().format)
    }

    @Test fun `gravity pins the window top-start`() {
        assertEquals(Gravity.TOP or Gravity.START, windowParams().gravity)
    }

    @Test fun `window is touchable and never watches outside touches`() {
        val flags = windowParams().flags

        assertEquals("the card buttons must stay tappable", 0, flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        assertEquals(
            "no outside-touch watcher (INV-306 mirror)",
            0,
            flags and WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
        )
    }

    @Test fun `card window docks at the pill x below the dialog`() {
        val metrics = app.resources.displayMetrics
        val geometry = OverlayGeometry(x = 24, pillBottomY = 60, dialogBottomY = 100, screenHeightPx = metrics.heightPixels)
        val expected = computeCardLayout(geometry, metrics.widthPixels, metrics.density)
            ?: error("the docked geometry must have room for the card")
        val params = windowParams()

        assertEquals(expected.x, params.x)
        assertEquals(expected.y, params.y)
        assertEquals("the window width must follow the pure-layout oracle", expected.width, params.width)
    }

    @Test fun `content is wrapped in the overlay theme with font scale applied`() {
        val source = mainSource("ui/overlay/CardOverlayManager.kt")

        assertTrue(
            "card content must render inside BYDMateOverlayTheme(applyFontScale = true)",
            """BYDMateOverlayTheme\s*\(\s*context\s*=\s*context\s*,\s*applyFontScale\s*=\s*true\s*\)"""
                .toRegex().containsMatchIn(source),
        )
    }

    @Test fun `close control is the shared countdown ring keyed by the card`() {
        val content = mainSource("ui/overlay/CardOverlayContent.kt")
        val managerSource = mainSource("ui/overlay/CardOverlayManager.kt")

        assertTrue(
            "the close control must be the shared countdown ring",
            """CountdownCloseButton\s*\(""".toRegex().containsMatchIn(content),
        )
        assertTrue(
            "the ring key must be the card id so a replacement restarts it",
            """ringKey\s*=\s*card\.cardId""".toRegex().containsMatchIn(content),
        )
        assertTrue(
            "the ring countdown must be the card TTL",
            """ttlMs\s*=\s*card\.ttlMs""".toRegex().containsMatchIn(content),
        )
        assertTrue(
            "the ring tap must run the manager close path",
            """onClick\s*=\s*onClose""".toRegex().containsMatchIn(content),
        )
        assertTrue(
            "the manager close path must dismiss the current card",
            """onClose\s*=\s*\{\s*closeCard\(surface\?\.card\?\.cardId\)\s*\}""".toRegex().containsMatchIn(managerSource),
        )
        assertTrue(
            "card actions must dispatch through the manager entry",
            """onAction\s*=\s*::dispatchAction""".toRegex().containsMatchIn(managerSource),
        )
    }

    @Test fun `every card string used in code resolves to non-blank text at runtime`() {
        for (key in cardKeysFromSources()) {
            val id = app.resources.getIdentifier(key, "string", app.packageName)

            assertTrue("$key is missing from resources", id != 0)
            assertTrue("$key resolves blank", app.getString(id).isNotBlank())
        }
    }

    @Test fun `card strings ship in RU and EN with the translation waiver`() {
        val ru = resSource("values/strings.xml")
        val en = resSource("values-en/strings.xml")
        val coded = cardKeysFromSources()

        assertEquals(
            "every coded card_* key must ship a resource and vice versa",
            coded,
            cardKeysFromXml(ru),
        )
        assertEquals("RU and EN must ship the same card_* key set", cardKeysFromXml(ru), cardKeysFromXml(en))
        for (key in coded) {
            assertTrue("RU $key must carry the waiver", WAIVER_REGEX(key).containsMatchIn(ru))
            assertTrue("EN $key must carry the waiver", WAIVER_REGEX(key).containsMatchIn(en))
            if (withoutPlaceholders(stringValue(ru, key)).any { it.isLetter() }) {
                assertTrue("RU and EN $key must be distinct translations", stringValue(ru, key) != stringValue(en, key))
            }
            assertEquals(
                "$key format placeholders must match across locales",
                placeholders(stringValue(ru, key)),
                placeholders(stringValue(en, key)),
            )
        }
    }

    // Raw Color-token policing is owned by ThemeColorGuardTest, which auto-discovers every
    // file under ui/ — no duplicate token scan here by design.

    @Test fun `presenter port is bound to the overlay manager`() {
        val source = mainSource("di/CardPresenterModule.kt")

        assertTrue(
            "CardPresenter must be bound from the CardOverlayManager implementation",
            """abstract\s+fun\s+\w+\s*\(\s*\w+\s*:\s*CardOverlayManager\s*\)\s*:\s*CardPresenter"""
                .toRegex().containsMatchIn(source),
        )
    }

    @Test fun `manifest declares the overlay permission exactly once`() {
        // SYSTEM_ALERT_WINDOW predates U4 (the choice overlay already needed it); this pins the
        // existing invariant the card overlay relies on rather than a line U4 added.
        val manifest = manifestSource()

        assertTrue(
            "TYPE_APPLICATION_OVERLAY needs SYSTEM_ALERT_WINDOW",
            manifest.contains("android.permission.SYSTEM_ALERT_WINDOW"),
        )
        assertEquals(
            "the overlay permission must be declared exactly once",
            1,
            "SYSTEM_ALERT_WINDOW".toRegex().findAll(manifest).count(),
        )
    }

    @Test fun `overlay layer requests no runtime permissions`() {
        val overlayDir = overlaySourceDir()
        val offenders = overlayDir.listFiles { file -> file.name.endsWith(".kt") }.orEmpty()
            .filter { file ->
                val text = file.readText()
                text.contains("requestPermissions") ||
                    text.contains("RequestPermission") ||
                    text.contains("registerForActivityResult")
            }

        assertTrue("no runtime permission requests in ui/overlay: $offenders", offenders.isEmpty())
    }

    private fun weatherCard() = AssistantCard.Weather(
        cardId = "flags-1",
        location = "Москва",
        tempC = 21,
        feelsC = null,
        summary = "Ясно",
        windMs = null,
        humidityPct = null,
        days = emptyList(),
        actions = emptyList(),
    )

    private fun windowParams(): WindowManager.LayoutParams {
        val handle = CardOverlayManager::class.java.getDeclaredField("window").apply { isAccessible = true }.get(manager)
            ?: error("expected an attached card window")
        return handle.javaClass.getDeclaredField("params").apply { isAccessible = true }.get(handle)
            as WindowManager.LayoutParams
    }

    private fun mainSource(relative: String): String {
        val root = listOf(
            File("app/src/main/kotlin/com/bydmate/app"),
            File("src/main/kotlin/com/bydmate/app"),
        ).firstOrNull { it.isDirectory } ?: error("Cannot locate app source root from user.dir=${System.getProperty("user.dir")}")
        val file = root.resolve(relative)
        check(file.isFile) { "missing source file: ${file.path}" }
        return file.readText()
    }

    private fun resSource(relative: String): String {
        val root = listOf(
            File("app/src/main/res"),
            File("src/main/res"),
        ).firstOrNull { it.isDirectory } ?: error("Cannot locate app res root from user.dir=${System.getProperty("user.dir")}")
        val file = root.resolve(relative)
        check(file.isFile) { "missing res file: ${file.path}" }
        return file.readText()
    }

    private fun manifestSource(): String {
        val root = listOf(
            File("app/src/main/AndroidManifest.xml"),
            File("src/main/AndroidManifest.xml"),
        ).firstOrNull { it.isFile } ?: error("Cannot locate AndroidManifest.xml from user.dir=${System.getProperty("user.dir")}")
        return root.readText()
    }

    private fun overlaySourceDir(): File {
        val root = listOf(
            File("app/src/main/kotlin/com/bydmate/app/ui/overlay"),
            File("src/main/kotlin/com/bydmate/app/ui/overlay"),
        ).firstOrNull { it.isDirectory } ?: error("Cannot locate overlay sources from user.dir=${System.getProperty("user.dir")}")
        return root
    }

    private fun stringValue(xml: String, key: String): String =
        "<string name=\"$key\"[^>]*>([^<]*)</string>".toRegex().find(xml)?.groupValues?.get(1).orEmpty()

    private fun cardKeysFromSources(): Set<String> {
        val refs = """R\.string\.(card_\w+)""".toRegex()
        // Every production site that resolves a card_* string for a card or its feedback:
        // the overlay renderer, the voice feedback toasts, the contact phone-type label
        // mapping (U3: card_contact_phone_*), and the place-word producers. A new producer
        // must join this list — the coded-vs-XML equality below then forces its strings to
        // ship in RU+EN (scanning all of main would instead phantom-match commented-out refs).
        val producers = listOf(
            "ui/overlay/CardOverlayContent.kt",
            "voice/VoiceController.kt",
            "agent/contacts/ContactResults.kt",
            "agent/poi/PoiDisplayWords.kt",
            "agent/place/PlaceDetailsToolContributor.kt",
        )
        return producers.flatMap { relative -> refs.findAll(mainSource(relative)) }
            .map { it.groupValues[1] }
            .toSet()
    }

    private fun cardKeysFromXml(xml: String): Set<String> =
        """<string name="(card_\w+)"""".toRegex().findAll(xml).map { it.groupValues[1] }.toSet()

    private fun placeholders(text: String): List<String> =
        """%(\d+\$)?[ds]""".toRegex().findAll(text).map { it.value }.sorted().toList()

    private fun withoutPlaceholders(text: String): String =
        """%(\d+\$)?[ds]""".toRegex().replace(text, "")

    private class FakeChoicePresenter : ChoicePresenter {
        override fun isAvailable(): Boolean = true
        override fun show(session: ChoiceSession): Boolean = true
        override fun hide(choiceId: String) = Unit
    }

    private companion object {
        fun WAIVER_REGEX(key: String) = "name=\"$key\"[^>]*tools:ignore=\"MissingTranslation\"".toRegex()
    }
}

// Logic Verified: required window flags/type/format/gravity by containment + forbidden-flag
// absence + oracle-checked docking x/y/width; overlay theme wrapper + shared ring keyed by card
// id with card TTL + close/dispatch wiring (whitespace-tolerant); runtime resolvability of every
// coded card_* string; resource/code key-set equality; RU+EN presence + waiver + per-key distinct
// translations + placeholder parity; CardPresenter→CardOverlayManager binding signature;
// SYSTEM_ALERT_WINDOW declared exactly once (pre-existing invariant); no runtime permission
// requests from ui/overlay. Token policing owned by ThemeColorGuardTest (no duplicate scan).
// Bugs Documented: none (no production defect found while writing these tests).
// Fakes Updated: none shared (local FakeChoicePresenter + fake ChoiceClock; no shared doubles).
// Review Status: reviewer round 1 findings applied.
