package com.bydmate.app.agent

import android.content.Context
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.data.automation.NavigationMode
import com.bydmate.app.data.automation.NavigationOutcome
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.domain.battery.BatteryStateRepository
import com.bydmate.app.domain.calculator.RangeCalculator
import com.bydmate.app.voice.VoiceGate
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentToolsHomeWorkTest {

    private val gate = mockk<VoiceGate>(relaxed = true)
    private val battery = mockk<BatteryStateRepository>(relaxed = true)
    private val range = mockk<RangeCalculator>(relaxed = true)
    private val tripDao = mockk<TripDao>(relaxed = true)
    private val chargeDao = mockk<ChargeDao>(relaxed = true)
    private val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        .also { io.mockk.every { it.willOpenPinned(any()) } returns null }
    private val ruleDao = mockk<RuleDao>(relaxed = true)
    private val engine = mockk<AutomationEngine>(relaxed = true)
    private val places = mockk<PlaceRepository>(relaxed = true)
    private val weather = mockk<WeatherClient>(relaxed = true)
    private val exa = mockk<ExaSearchClient>(relaxed = true)
    private val openRouterClient = mockk<OpenRouterClient>(relaxed = true)
    private val settingsRepository = mockk<SettingsRepository>(relaxed = true)
    private val context = mockk<Context>(relaxed = true)

    private val tools = agentTools(
        gate = gate,
        batteryStateRepository = battery,
        rangeCalculator = range,
        tripDao = tripDao,
        chargeDao = chargeDao,
        actionDispatcher = dispatcher,
        ruleDao = ruleDao,
        automationEngine = engine,
        placeRepository = places,
        weatherClient = weather,
        exaSearchClient = exa,
        openRouterClient = openRouterClient,
        settingsRepository = settingsRepository,
        context = context,
    ).also {
        it.nowMs = { 1_000_000_000_000L }
        it.naviForegroundCheck = { true }
        it.naviVerifyAttempts = 1
        it.naviVerifyIntervalMs = 1L
    }

    private fun call(name: String, args: String) = AgentToolCall("1", name, args)

    @Test fun `домой prefers BYDMate place over navigator shortcut`() = runTest {
        coEvery { places.getAllSnapshot() } returns listOf(
            PlaceEntity(name = "Дом", lat = 55.7, lon = 37.6, radiusM = 100))
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(true)

        val out = JSONObject(tools.execute(call("navigate_to", """{"destination":"домой"}""")))

        assertTrue(out.getBoolean("ok"))
        assertEquals("route", out.getString("mode"))
        coVerify { dispatcher.dispatch(match {
            it.kind == "navigate" && JSONObject(it.payload!!).getDouble("lat") == 55.7
        }, null) }
    }

    @Test fun `домой falls back to navigator home shortcut when no place`() = runTest {
        coEvery { places.getAllSnapshot() } returns emptyList()
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(true)

        val out = JSONObject(tools.execute(call("navigate_to", """{"destination":"Дом"}""")))

        assertTrue(out.getBoolean("ok"))
        assertEquals("route", out.getString("mode"))
        coVerify { dispatcher.dispatch(match {
            it.kind == "navigate" && JSONObject(it.payload!!).getString("shortcut") == "home"
        }, null) }
    }

    @Test fun `на работу uses work shortcut`() = runTest {
        coEvery { places.getAllSnapshot() } returns emptyList()
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(true)

        tools.execute(call("navigate_to", """{"destination":"на работу"}"""))

        coVerify { dispatcher.dispatch(match {
            JSONObject(it.payload!!).getString("shortcut") == "work"
        }, null) }
    }

    @Test fun `домой with nothing anywhere returns actionable error`() = runTest {
        coEvery { places.getAllSnapshot() } returns emptyList()
        coEvery { dispatcher.dispatch(any(), any()) } returns
            DispatchResult(false, "Нет приложения для обработки")

        val out = JSONObject(tools.execute(call("navigate_to", """{"destination":"домой"}""")))

        // U1: a dispatcher refusal with a reason (and no error code) collapses to the generic
        // English failure; the raw reason never reaches the model-facing JSON.
        assertTrue(out.has("error"))
        assertEquals("failed to open Navigator", out.getString("error"))
    }

    @Test fun `ordinary destination does not trigger home logic`() = runTest {
        coEvery { places.getAllSnapshot() } returns emptyList()
        coEvery { weather.geocode("Тверь") } returns Result.success(
            WeatherClient.GeoPoint(lat = 56.86, lon = 35.9, name = "Тверь"))
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(true)

        tools.execute(call("navigate_to", """{"destination":"Тверь"}"""))

        coVerify { dispatcher.dispatch(match {
            val p = JSONObject(it.payload!!)
            p.has("lat") && !p.has("shortcut")
        }, null) }
    }

    @Test fun `routeHomeWork matches localized Casa and Trabajo places`() = runTest {
        coEvery { places.getAllSnapshot() } returns listOf(
            PlaceEntity(name = "Casa", lat = 40.4168, lon = -3.7038, radiusM = 100),
        )
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(true)

        val homeRoute = tools.routeHomeWork("home", go = true, language = com.bydmate.app.voice.VoiceLanguage.ES)
        assertTrue(homeRoute.viaPlace)
        assertNull(homeRoute.error)
        coVerify { dispatcher.dispatch(match {
            val p = JSONObject(it.payload!!)
            it.kind == "navigate" && p.getDouble("lat") == 40.4168 && p.getDouble("lon") == -3.7038
        }, null) }

        coEvery { places.getAllSnapshot() } returns listOf(
            PlaceEntity(name = "Trabajo", lat = 40.4531, lon = -3.6883, radiusM = 100),
        )
        val workRoute = tools.routeHomeWork("work", go = false, language = com.bydmate.app.voice.VoiceLanguage.ES)
        assertTrue(workRoute.viaPlace)
        assertNull(workRoute.error)
    }

    @Test fun `routeHomeWork for English prefers Home over Casa and ignores unrelated foreign alias`() = runTest {
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(true)
        coEvery { places.getAllSnapshot() } returns listOf(
            PlaceEntity(name = "Casa", lat = 40.4168, lon = -3.7038, radiusM = 100),
            PlaceEntity(name = "Home", lat = 51.5074, lon = -0.1278, radiusM = 100),
        )
        val enHome = tools.routeHomeWork("home", go = true, language = com.bydmate.app.voice.VoiceLanguage.EN)
        assertTrue(enHome.viaPlace)
        coVerify { dispatcher.dispatch(match {
            val p = JSONObject(it.payload!!)
            it.kind == "navigate" && p.getDouble("lat") == 51.5074 && p.getDouble("lon") == -0.1278
        }, null) }

        coEvery { places.getAllSnapshot() } returns listOf(
            PlaceEntity(name = "Casa", lat = 40.4168, lon = -3.7038, radiusM = 100),
        )
        val enFallback = tools.routeHomeWork("home", go = true, language = com.bydmate.app.voice.VoiceLanguage.EN)
        assertEquals(false, enFallback.viaPlace)
    }

    // U1 §2: a Navigator shortcut refusal that carries a reason (no machine code) must NOT be
    // reported as a missing address, and the raw reason never reaches the model-facing error.
    @Test fun `routeHomeWork shortcut refusal with reason is not address missing`() = runTest {
        coEvery { places.getAllSnapshot() } returns emptyList()
        coEvery { dispatcher.dispatch(any(), any()) } returns
            DispatchResult(false, "Activity not found: home shortcut")

        val route = tools.routeHomeWork("home", go = true, language = VoiceLanguage.RU)

        assertEquals(false, route.viaPlace)
        assertEquals(false, route.addressMissing)
        assertEquals("failed to open Navigator", route.error)
    }

    // U1 §2: a coded refusal surfaces the mapped fixed English error, still not address-missing.
    @Test fun `routeHomeWork coded refusal maps to fixed english error`() = runTest {
        coEvery { places.getAllSnapshot() } returns emptyList()
        coEvery { dispatcher.dispatch(any(), any()) } returns
            DispatchResult(false, "blocked", errorCode = "speed_limit")

        val route = tools.routeHomeWork("home", go = true, language = VoiceLanguage.RU)

        assertEquals(false, route.addressMissing)
        assertEquals("blocked by speed limit", route.error)
    }

    // U1 §2: a refusal with no reason at all is the missing-address case, in English.
    @Test fun `routeHomeWork refusal without reason is address missing in english`() = runTest {
        coEvery { places.getAllSnapshot() } returns emptyList()
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(false, null)

        val route = tools.routeHomeWork("home", go = true, language = VoiceLanguage.RU)

        assertEquals(true, route.addressMissing)
        assertEquals(
            "address not found: add a Place \"Дом\" in BYDMate or save the point \"Дом\" in Navigator",
            route.error,
        )
    }

    // U1 §2: a successful shortcut returns ok/mode=route/target and no error.
    @Test fun `routeHomeWork successful shortcut returns route target without error`() = runTest {
        coEvery { places.getAllSnapshot() } returns emptyList()
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(true)

        val route = tools.routeHomeWork("home", go = true, language = VoiceLanguage.RU)

        assertNull(route.error)
        assertEquals(false, route.viaPlace)
        val json = JSONObject(route.json)
        assertEquals(true, json.getBoolean("ok"))
        assertEquals("route", json.getString("mode"))
        assertEquals("Дом", json.getString("target"))
    }

    // --- U3 §4: dispatchNavigate commit gate against the injected NavigationStateStore ---

    private fun outcome(
        mode: NavigationMode,
        destination: String?,
        lat: Double? = null,
        lon: Double? = null,
        provider: String = "google",
    ) = NavigationOutcome(
        providerId = provider,
        mode = mode,
        destination = destination,
        destinationLat = lat,
        destinationLon = lon,
    )

    private fun sentinel() = NavigationStateStore.Route(
        providerId = "yandex",
        destination = "Старое",
        waypoints = listOf("A", "B"),
        startedAtMs = 5L,
        destinationLat = 1.0,
        destinationLon = 2.0,
    )

    @Test fun `verified ROUTE outcome replaces the tracked route with place name and coordinates`() = runTest {
        val store = NavigationStateStore()
        tools.injectNavigationStateStore(store)
        store.set(sentinel())
        coEvery { places.getAllSnapshot() } returns listOf(
            PlaceEntity(name = "Дом", lat = 55.7, lon = 37.6, radiusM = 100))
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(
            true, navigation = outcome(NavigationMode.ROUTE, "55.7,37.6", 55.7, 37.6))

        val out = JSONObject(tools.execute(call("navigate_to", """{"destination":"домой"}""")))

        assertTrue(out.getBoolean("ok"))
        // The hint (the saved Place name) wins over the outcome's coordinate destination text,
        // and the previous stops are gone: a fresh route replaces, never appends.
        assertEquals(
            NavigationStateStore.Route("google", "Дом", emptyList(), 1_000_000_000_000L, 55.7, 37.6),
            store.current(),
        )
    }

    @Test fun `verified SEARCH outcome clears the tracked route`() = runTest {
        val store = NavigationStateStore()
        tools.injectNavigationStateStore(store)
        store.set(sentinel())
        coEvery { places.getAllSnapshot() } returns emptyList()
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(
            true, navigation = outcome(NavigationMode.SEARCH, "home", provider = "yandex"))

        tools.execute(call("navigate_to", """{"destination":"домой"}"""))

        assertNull(store.current())
    }

    @Test fun `verified SHOW outcome leaves the tracked route unchanged`() = runTest {
        val store = NavigationStateStore()
        tools.injectNavigationStateStore(store)
        val preset = sentinel()
        store.set(preset)
        coEvery { places.getAllSnapshot() } returns listOf(
            PlaceEntity(name = "Дом", lat = 55.7, lon = 37.6, radiusM = 100))
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(
            true, navigation = outcome(NavigationMode.SHOW, "55.7,37.6", 55.7, 37.6))

        tools.execute(call("navigate_to", """{"destination":"домой"}"""))

        assertEquals(preset, store.current())
    }

    @Test fun `failed dispatch writes no route`() = runTest {
        val store = NavigationStateStore()
        tools.injectNavigationStateStore(store)
        val preset = sentinel()
        store.set(preset)
        coEvery { places.getAllSnapshot() } returns emptyList()
        coEvery { dispatcher.dispatch(any(), any()) } returns
            DispatchResult(false, "x", navigation = outcome(NavigationMode.ROUTE, "home"))

        tools.execute(call("navigate_to", """{"destination":"домой"}"""))

        assertEquals(preset, store.current())
    }

    @Test fun `unverified dispatch writes no route even though the dispatcher succeeded`() = runTest {
        val store = NavigationStateStore()
        tools.injectNavigationStateStore(store)
        val preset = sentinel()
        store.set(preset)
        tools.naviForegroundCheck = { false }
        coEvery { places.getAllSnapshot() } returns listOf(
            PlaceEntity(name = "Дом", lat = 55.7, lon = 37.6, radiusM = 100))
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(
            true, navigation = outcome(NavigationMode.ROUTE, "55.7,37.6", 55.7, 37.6))

        tools.execute(call("navigate_to", """{"destination":"домой"}"""))

        assertEquals(preset, store.current())
    }

    @Test fun `successful dispatch without a navigation outcome writes no route`() = runTest {
        val store = NavigationStateStore()
        tools.injectNavigationStateStore(store)
        val preset = sentinel()
        store.set(preset)
        coEvery { places.getAllSnapshot() } returns listOf(
            PlaceEntity(name = "Дом", lat = 55.7, lon = 37.6, radiusM = 100))
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(true)

        tools.execute(call("navigate_to", """{"destination":"домой"}"""))

        assertEquals(preset, store.current())
    }

    @Test fun `label-only shortcut stores the localized place name with null coordinates`() = runTest {
        val store = NavigationStateStore()
        tools.injectNavigationStateStore(store)
        coEvery { places.getAllSnapshot() } returns emptyList()
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(
            true, navigation = outcome(NavigationMode.ROUTE, "home", provider = "yandex"))

        tools.routeHomeWork("home", go = true, language = VoiceLanguage.RU)

        assertEquals(
            NavigationStateStore.Route("yandex", "Дом", emptyList(), 1_000_000_000_000L, null, null),
            store.current(),
        )
    }

    @Test fun `non-finite outcome coordinates are dropped but the route is still recorded`() = runTest {
        val store = NavigationStateStore()
        tools.injectNavigationStateStore(store)
        coEvery { places.getAllSnapshot() } returns listOf(
            PlaceEntity(name = "Дом", lat = 55.7, lon = 37.6, radiusM = 100))
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(
            true, navigation = outcome(NavigationMode.ROUTE, "55.7,37.6", Double.NaN, 37.6))

        tools.execute(call("navigate_to", """{"destination":"домой"}"""))

        val recorded = store.current()
        assertEquals("Дом", recorded?.destination)
        assertNull(recorded?.destinationLat)
        assertNull(recorded?.destinationLon)
    }

    // L1.3: the label-only commit is localized too — an English Home/Work shortcut stores
    // "Home"/"Work" (the preferred place name), not the internal Russian target label.
    @Test fun `english label-only shortcuts store the english place names`() = runTest {
        tools.naviForegroundCheck = { true }
        coEvery { places.getAllSnapshot() } returns emptyList()
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(
            true, navigation = outcome(NavigationMode.ROUTE, "home", provider = "yandex"))

        val enHomeStore = NavigationStateStore()
        tools.injectNavigationStateStore(enHomeStore)
        tools.routeHomeWork("home", go = true, language = VoiceLanguage.EN)
        assertEquals(
            NavigationStateStore.Route("yandex", "Home", emptyList(), 1_000_000_000_000L, null, null),
            enHomeStore.current(),
        )

        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(
            true, navigation = outcome(NavigationMode.ROUTE, "work", provider = "yandex"))
        val enWorkStore = NavigationStateStore()
        tools.injectNavigationStateStore(enWorkStore)
        tools.routeHomeWork("work", go = true, language = VoiceLanguage.EN)
        assertEquals(
            NavigationStateStore.Route("yandex", "Work", emptyList(), 1_000_000_000_000L, null, null),
            enWorkStore.current(),
        )
    }

    // L1.3: the Работа path mirrors Дом — a saved Работа place commits its name+coordinates.
    @Test fun `saved Работа place commits the tracked route`() = runTest {
        tools.naviForegroundCheck = { true }
        val store = NavigationStateStore()
        tools.injectNavigationStateStore(store)
        coEvery { places.getAllSnapshot() } returns listOf(
            PlaceEntity(name = "Работа", lat = 55.8, lon = 37.7, radiusM = 100))
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(
            true, navigation = outcome(NavigationMode.ROUTE, "55.8,37.7", 55.8, 37.7))

        val out = JSONObject(tools.execute(call("navigate_to", """{"destination":"на работу"}""")))

        assertTrue(out.getBoolean("ok"))
        assertEquals(
            NavigationStateStore.Route("google", "Работа", emptyList(), 1_000_000_000_000L, 55.8, 37.7),
            store.current(),
        )
    }

    // L1.3/U1 §2: when the BYDMate Place carried the route and the dispatch failed, the
    // HomeWorkRoute still reports viaPlace=true with the mapped English error — and the
    // previously tracked route is left untouched (no commit on failure).
    @Test fun `viaPlace failure preserves the route verdict and writes nothing`() = runTest {
        tools.naviForegroundCheck = { true }
        val store = NavigationStateStore()
        tools.injectNavigationStateStore(store)
        val preset = sentinel()
        store.set(preset)
        coEvery { places.getAllSnapshot() } returns listOf(
            PlaceEntity(name = "Дом", lat = 55.7, lon = 37.6, radiusM = 100))
        coEvery { dispatcher.dispatch(any(), any()) } returns
            DispatchResult(false, "raw refusal", errorCode = "speed_limit")

        val route = tools.routeHomeWork("home", go = true, language = VoiceLanguage.RU)

        assertTrue(route.viaPlace)
        assertEquals("Дом", route.placeName)
        assertEquals("blocked by speed limit", route.error)
        assertEquals("blocked by speed limit", JSONObject(route.json).getString("error"))
        assertEquals(preset, store.current())
    }
}
