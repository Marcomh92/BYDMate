package com.bydmate.app.voice

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.R
import com.bydmate.app.agent.AgentToolCall
import com.bydmate.app.agent.cards.CardActionExecutor
import com.bydmate.app.agent.nav.GoogleMapsNavigationProvider
import com.bydmate.app.agent.nav.GoogleMapsPackageResolver
import com.bydmate.app.agent.nav.LegacyNavigationProvider
import com.bydmate.app.agent.nav.NavigationCapabilities
import com.bydmate.app.agent.nav.NavigationCommand
import com.bydmate.app.agent.nav.NavigationProvider
import com.bydmate.app.agent.nav.NavigationProviderResolver
import com.bydmate.app.agent.nav.NavigationResult
import com.bydmate.app.agent.nav.NavigationStateStore
import com.bydmate.app.agent.nav.NavigationToolContributor
import com.bydmate.app.agent.nav.NavigationUriLauncher
import com.bydmate.app.agent.place.OpeningHoursDisplay
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.util.AppStrings
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Localization contract of [CardActionFeedback] (BUG-010) against the real bundled strings.
 *
 * Card toasts never show the tool JSON's Russian `message`/`manual` in non-RU locales: every
 * machine tag the nav stack can emit must resolve to a localized `nav_feedback_*` resource, and
 * unknown tags must resolve to null so [VoiceController] falls back to the raw tool message.
 *
 * Adversary notes (T2: tag vocabulary coverage + locale behavior):
 * - the drift guard derives the vocabulary from production instead of trusting a hand-written
 *   list: contributor MESSAGES keys come from the production map via reflection, static failure
 *   reasons and provider tags are harvested by executing the real contributor and both real
 *   providers across every branch. A new tag without a feedback entry fails the resolution loop
 *   instead of leaking Russian into EN toasts; the RU/EN wording tables are pinned to the
 *   derived set by key equality, so a table that forgets a tag fails too.
 * - RU and EN tables pin every resolved sentence: a mistranslation or a missing EN entry that
 *   falls back to Russian fails here.
 * - tag lookup is exact-match (case-sensitive): an uppercased tag must NOT resolve, otherwise a
 *   future case drift would silently map to the wrong sentence.
 * - the card hours row composes [OpeningHoursDisplay.localize] with `card_place_hours`, the
 *   same composition `CardOverlayContent.PlaceBody` renders (no Compose harness exists, so the
 *   exact user-visible row text is pinned at the resource layer plus a source scan that
 *   PlaceBody still calls the shared localizer).
 * Consciously skipped: VoiceController precedence (owned by CardActionWiringTest with stubs);
 * other locales (zh/pt/es/pl/be fall back per MissingTranslation waiver, out of scope).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CardActionFeedbackTest {

    private val app: Context = ApplicationProvider.getApplicationContext()
    private val locale = LocalePreferences(app)
    private val strings = AppStrings(app)

    @After
    fun restoreLanguage() {
        locale.setLanguage("ru")
    }

    @Test
    fun `every tag the nav stack can emit resolves to a feedback resource`() = runTest {
        val derived =
            contributorMessageTags() + harvestContributorStaticTags() + harvestProviderTags()
        val (prefixed, exact) = derived.partition { it.startsWith("waypoints_dropped_") }

        for (tag in exact) {
            assertNotNull("nav tag without feedback mapping: $tag", CardActionFeedback.feedbackRes(tag))
        }
        assertTrue(
            "expected a live waypoints_dropped_N tag from the provider harvest, got: $derived",
            prefixed.isNotEmpty() &&
                prefixed.all { it.removePrefix("waypoints_dropped_").all(Char::isDigit) },
        )
        for (tag in prefixed) {
            assertNotNull(
                "dropped-count tag without feedback mapping: $tag",
                CardActionFeedback.feedbackRes(tag),
            )
        }
        assertEquals(
            "RU wording table drifted from the production tag vocabulary",
            exact.toSet(),
            RU_FEEDBACK.keys,
        )
        assertEquals(
            "EN wording table drifted from the production tag vocabulary",
            exact.toSet(),
            EN_FEEDBACK.keys,
        )
    }

    @Test
    fun `every place-call tag resolves to a feedback resource`() {
        // Production-derived vocabulary (CardActionExecutor TAG_CALL_* constants), so a renamed
        // or newly added tag fails here instead of falling through to a null Toast.
        val derived = executorCallTags()
        for (tag in derived) {
            assertNotNull("call tag without feedback mapping: $tag", CardActionFeedback.feedbackRes(tag))
        }
        assertEquals(
            "RU call wording table drifted from the production tag vocabulary",
            derived,
            CALL_RU_FEEDBACK.keys,
        )
        assertEquals(
            "EN call wording table drifted from the production tag vocabulary",
            derived,
            CALL_EN_FEEDBACK.keys,
        )
    }

    @Test
    fun `russian call feedback matches the bundled strings`() {
        locale.setLanguage("ru")

        for ((tag, expected) in CALL_RU_FEEDBACK) {
            assertEquals(tag, expected, strings.get(resOf(tag)))
        }
    }

    @Test
    fun `english call feedback matches the bundled strings`() {
        locale.setLanguage("en")

        for ((tag, expected) in CALL_EN_FEEDBACK) {
            assertEquals(tag, expected, strings.get(resOf(tag)))
        }
    }

    @Test
    fun `place phone and call action labels ship in russian and english`() {
        locale.setLanguage("ru")
        assertEquals("Телефон: +79161234562", strings.get(R.string.card_place_phone, "+79161234562"))
        assertEquals("Позвонить", strings.get(R.string.card_action_call))

        locale.setLanguage("en")
        assertEquals("Phone: +79161234562", strings.get(R.string.card_place_phone, "+79161234562"))
        assertEquals("Call", strings.get(R.string.card_action_call))
    }

    @Test
    fun `unknown tags resolve to null for the raw-message fallback`() {
        assertNull(CardActionFeedback.feedbackRes("future_tag_xyz"))
        assertNull(CardActionFeedback.feedbackRes(""))
        assertNull(
            "lookup must stay exact-match, not case-folded",
            CardActionFeedback.feedbackRes("GUIDANCE_STARTED"),
        )
    }

    @Test
    fun `russian feedback matches the bundled strings`() {
        locale.setLanguage("ru")

        for ((tag, expected) in RU_FEEDBACK) {
            assertEquals(tag, expected, strings.get(resOf(tag)))
        }
        assertEquals(
            "Часть остановок не поместилась в ссылку и не добавлена.",
            strings.get(CardActionFeedback.feedbackRes("waypoints_dropped_5")!!),
        )
    }

    @Test
    fun `english feedback matches the bundled strings`() {
        locale.setLanguage("en")

        for ((tag, expected) in EN_FEEDBACK) {
            assertEquals(tag, expected, strings.get(resOf(tag)))
        }
        assertEquals(
            "Some stops did not fit in the link and were not added.",
            strings.get(CardActionFeedback.feedbackRes("waypoints_dropped_5")!!),
        )
    }

    @Test
    fun `card hours row composes the localized status in russian`() {
        locale.setLanguage("ru")
        val closed = strings.get(R.string.card_place_closed)
        val always = strings.get(R.string.card_place_open_24_7)

        assertEquals(
            "Сегодня: закрыто",
            strings.get(R.string.card_place_hours, OpeningHoursDisplay.localize("закрыто", closed, always)),
        )
        assertEquals(
            "Сегодня: круглосуточно",
            strings.get(
                R.string.card_place_hours,
                OpeningHoursDisplay.localize("круглосуточно", closed, always),
            ),
        )
        assertEquals(
            "Сегодня: 09:00–18:00",
            strings.get(
                R.string.card_place_hours,
                OpeningHoursDisplay.localize("09:00–18:00", closed, always),
            ),
        )
        assertEquals(
            "Сегодня: 09:00–12:00, закрыто",
            strings.get(
                R.string.card_place_hours,
                OpeningHoursDisplay.localize("09:00–12:00, закрыто", closed, always),
            ),
        )
    }

    @Test
    fun `card hours row composes the localized status in english`() {
        locale.setLanguage("en")
        val closed = strings.get(R.string.card_place_closed)
        val always = strings.get(R.string.card_place_open_24_7)

        assertEquals("closed", closed)
        assertEquals("open 24/7", always)
        assertEquals(
            "Today: closed",
            strings.get(R.string.card_place_hours, OpeningHoursDisplay.localize("закрыто", closed, always)),
        )
        assertEquals(
            "Today: open 24/7",
            strings.get(
                R.string.card_place_hours,
                OpeningHoursDisplay.localize("круглосуточно", closed, always),
            ),
        )
        assertEquals(
            "Today: 09:00–18:00",
            strings.get(
                R.string.card_place_hours,
                OpeningHoursDisplay.localize("09:00–18:00", closed, always),
            ),
        )
        assertEquals(
            "Today: 09:00–12:00, closed",
            strings.get(
                R.string.card_place_hours,
                OpeningHoursDisplay.localize("09:00–12:00, закрыто", closed, always),
            ),
        )
    }

    @Test
    fun `choice detail prefix localizes in both languages`() {
        locale.setLanguage("ru")
        assertEquals(
            "сегодня закрыто",
            strings.get(R.string.place_choice_today_hours, "закрыто"),
        )

        locale.setLanguage("en")
        assertEquals(
            "today closed",
            strings.get(R.string.place_choice_today_hours, "closed"),
        )
    }

    @Test
    fun `card overlay place body still routes hours through the shared localizer`() {
        val source = mainSource("ui/overlay/CardOverlayContent.kt")

        assertTrue(
            "PlaceBody must keep calling OpeningHoursDisplay.localize for the hours row",
            source.contains("OpeningHoursDisplay.localize("),
        )
        assertTrue(
            "PlaceBody must keep passing the localized closed label",
            source.contains("R.string.card_place_closed"),
        )
        assertTrue(
            "PlaceBody must keep passing the localized open-24/7 label",
            source.contains("R.string.card_place_open_24_7"),
        )
        assertTrue(
            "PlaceBody must keep wrapping the localized hours in card_place_hours",
            source.contains("R.string.card_place_hours"),
        )
        assertTrue(
            "PlaceBody must render the phone line only for a non-blank card phone",
            source.contains("card.phone?.takeIf { it.isNotBlank() }"),
        )
        assertTrue(
            "PlaceBody must keep rendering the phone with card_place_phone",
            source.contains("R.string.card_place_phone"),
        )
        assertTrue(
            "CardActionButton must keep labelling Call with card_action_call",
            source.contains("is CardAction.Call -> stringResource(R.string.card_action_call)"),
        )
    }

    @Test
    fun `busy and generic card action copy is pinned in both languages`() {
        locale.setLanguage("ru")
        assertEquals("Действие уже выполняется", strings.get(R.string.card_action_busy))
        assertEquals("Готово", strings.get(R.string.card_action_done))
        assertEquals("Не удалось выполнить действие", strings.get(R.string.card_action_failed))

        locale.setLanguage("en")
        assertEquals("Action already in progress", strings.get(R.string.card_action_busy))
        assertEquals("Done", strings.get(R.string.card_action_done))
        assertEquals("Action failed", strings.get(R.string.card_action_failed))
    }

    private fun resOf(tag: String): Int =
        CardActionFeedback.feedbackRes(tag)
            ?: throw AssertionError("tag without feedback mapping: $tag")

    /**
     * Reads the production MESSAGES map (private companion) so the drift guard enumerates the
     * contributor's tag vocabulary instead of trusting a hand-written list.
     */
    /**
     * Reads the production `TAG_CALL_*` constants ([CardActionExecutor] companion; const vals sit
     * on the owner class, plain vals on the companion instance) so the call-tag drift guard
     * enumerates the executor's real vocabulary instead of a hand-written list.
     */
    @Suppress("SwallowedException") // reflection probe: a field that cannot be read is simply not a tag
    private fun executorCallTags(): Set<String> {
        val owner = CardActionExecutor::class.java
        val companionField = owner.declaredFields
            .firstOrNull { it.type.simpleName.endsWith("Companion") }
            ?.apply { isAccessible = true }
        val companion = companionField?.get(null)
        val fields = owner.declaredFields.toList() +
            companion?.javaClass?.declaredFields?.toList().orEmpty()
        val values = fields
            .filter { it.name.startsWith("TAG_CALL_") || it.name.startsWith("TAG_CONTACT_") }
            .mapNotNull { field ->
                field.isAccessible = true
                val raw = try {
                    field.get(if (field.declaringClass === owner) null else companion)
                } catch (e: RuntimeException) {
                    null
                }
                raw as? String
            }
            .toSet()
        assertTrue(
            "expected TAG_CALL_* constants on CardActionExecutor, fields=" +
                fields.filter { it.name.startsWith("TAG_CALL_") }.map { it.name },
            values.isNotEmpty(),
        )
        return values
    }

    private fun contributorMessageTags(): Set<String> {
        val candidates = NavigationToolContributor::class.java.declaredFields.toList() +
            (companionInstance()?.javaClass?.declaredFields?.toList().orEmpty())
        val messagesField = candidates
            .firstOrNull { it.name == "MESSAGES" }
            ?: error(
                "NavigationToolContributor.MESSAGES not found among " +
                    candidates.map { it.declaringClass.simpleName + "." + it.name },
            )
        messagesField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val messages = messagesField.get(companionInstance()) as? Map<String, String>
            ?: error("NavigationToolContributor.MESSAGES is not a string map")
        return messages.keys.toSet()
    }

    private fun companionInstance(): Any? {
        val companionField = NavigationToolContributor::class.java.declaredFields
            .firstOrNull { it.type.simpleName.endsWith("Companion") }
            ?: return null
        companionField.isAccessible = true
        return companionField.get(null)
    }

    /**
     * Executes the real contributor down every static early-failure branch and harvests the
     * `reason` each one reports, so a new static branch fails the drift guard automatically.
     */
    private suspend fun harvestContributorStaticTags(): Set<String> {
        val tags = mutableSetOf<String>()
        val provider = HarvestNavProvider()
        val resolver = mockk<NavigationProviderResolver>()
        every { resolver.resolve() } returns provider
        val state = NavigationStateStore()
        val contributor = NavigationToolContributor(resolver, state)

        fun reasonOf(raw: String?) {
            tags += JSONObject(raw!!).getString("reason")
        }

        reasonOf(
            contributor.execute(
                AgentToolCall("s", "navigation_start", "{}"),
                JSONObject().put("destination", "   "),
            ),
        )
        reasonOf(
            contributor.execute(
                AgentToolCall("s", "navigation_add_stop", "{}"),
                JSONObject().put("destination", "АЗС"),
            ),
        )
        state.set(
            NavigationStateStore.Route("test", "Казань", listOf("1", "2", "3", "4", "5"), System.currentTimeMillis()),
        )
        reasonOf(
            contributor.execute(
                AgentToolCall("s", "navigation_add_stop", "{}"),
                JSONObject().put("destination", "АЗС"),
            ),
        )
        provider.id = "other"
        state.set(
            NavigationStateStore.Route("test", "Казань", emptyList(), System.currentTimeMillis()),
        )
        reasonOf(
            contributor.execute(
                AgentToolCall("s", "navigation_add_stop", "{}"),
                JSONObject().put("destination", "АЗС"),
            ),
        )
        provider.id = "test"
        provider.canAddStop = false
        reasonOf(
            contributor.execute(
                AgentToolCall("s", "navigation_add_stop", "{}"),
                JSONObject().put("destination", "АЗС"),
            ),
        )
        return tags
    }

    /**
     * Executes both real providers across every outcome branch and harvests the machine tags
     * (reason/detail plus Degraded manual hints), so a new provider tag fails the drift guard.
     */
    private suspend fun harvestProviderTags(): Set<String> {
        val tags = mutableSetOf<String>()
        fun collect(result: NavigationResult) {
            when (result) {
                is NavigationResult.Ok -> tags += result.detail
                is NavigationResult.Unsupported -> tags += result.reason
                is NavigationResult.Degraded -> {
                    tags += result.reason
                    tags += result.manualHint
                }
                is NavigationResult.Failed -> tags += result.reason
            }
        }

        val packages = mockk<GoogleMapsPackageResolver>()
        every { packages.installedPackages() } returns listOf("com.google.android.apps.maps")
        val google = GoogleMapsNavigationProvider(
            NavigationUriLauncher { _, _ -> true },
            NavigationStateStore(),
            packages,
        )
        collect(google.execute(NavigationCommand.Start("Дом")))
        collect(google.execute(NavigationCommand.AddStop(null, "Дом", listOf("АЗС"))))
        collect(google.execute(NavigationCommand.Clear))
        collect(
            google.execute(
                NavigationCommand.Start("Дом", List(9) { "Остановка номер $it ${"длинный адрес ".repeat(20)}" }),
            ),
        )
        collect(google.execute(NavigationCommand.Start("x".repeat(3000))))

        val noPackages = mockk<GoogleMapsPackageResolver>()
        every { noPackages.installedPackages() } returns emptyList()
        collect(
            GoogleMapsNavigationProvider(
                NavigationUriLauncher { _, _ -> true },
                NavigationStateStore(),
                noPackages,
            ).execute(NavigationCommand.Start("Дом")),
        )
        collect(
            GoogleMapsNavigationProvider(
                NavigationUriLauncher { _, _ -> false },
                NavigationStateStore(),
                packages,
            ).execute(NavigationCommand.Start("Дом")),
        )

        val legacy = LegacyNavigationProvider(
            NavigationUriLauncher { _, _ -> true },
            "yandex",
            NavigationStateStore(),
        )
        collect(legacy.execute(NavigationCommand.AddStop(null, "Дом", listOf("АЗС"))))
        collect(legacy.execute(NavigationCommand.Clear))
        collect(legacy.execute(NavigationCommand.Start("55.75,37.61")))
        collect(legacy.execute(NavigationCommand.Start("Красная площадь")))
        collect(
            LegacyNavigationProvider(
                NavigationUriLauncher { _, _ -> false },
                "yandex",
                NavigationStateStore(),
            ).execute(NavigationCommand.Start("55.75,37.61")),
        )
        return tags
    }

    private fun mainSource(relative: String): String {
        val root = listOf(
            File("app/src/main/kotlin/com/bydmate/app"),
            File("src/main/kotlin/com/bydmate/app"),
        ).firstOrNull { it.isDirectory }
            ?: error("Cannot locate app source root from user.dir=${System.getProperty("user.dir")}")
        val file = root.resolve(relative)
        check(file.isFile) { "missing source file: ${file.path}" }
        return file.readText()
    }

    private class HarvestNavProvider(
        override var id: String = "test",
        override var capabilities: NavigationCapabilities = NavigationCapabilities(
            canStart = true,
            canAddStop = true,
            canManageRoute = true,
            canObserveGuidance = true,
        ),
    ) : NavigationProvider {
        var canAddStop: Boolean = true
            set(value) {
                field = value
                capabilities = capabilities.copy(canAddStop = value)
            }

        override suspend fun execute(command: NavigationCommand): NavigationResult =
            NavigationResult.Ok("guidance_started")
    }

    private companion object {

        val CALL_RU_FEEDBACK: Map<String, String> = mapOf(
            "call_started" to "Звоню.",
            "call_dial_opened" to "Открыл экран набора — нажми зелёную кнопку.",
            "call_permission_denied" to "Нет разрешения на звонки — разреши и повтори.",
            "call_failed" to "Не смог позвонить — попробуй ещё раз.",
            "call_no_phone" to "У этого места нет проверенного номера.",
            "call_expired" to "Номер устарел — найди место заново.",
            "contact_call_no_phone" to "У этого контакта нет номера.",
            "contact_call_expired" to "Карточка контакта устарела — попроси найти контакт заново.",
        )

        val CALL_EN_FEEDBACK: Map<String, String> = mapOf(
            "call_started" to "Calling.",
            "call_dial_opened" to "Dialer opened — tap the green button.",
            "call_permission_denied" to "No call permission — grant it and try again.",
            "call_failed" to "Could not place the call — try again.",
            "call_no_phone" to "No verified phone number for this place.",
            "call_expired" to "This number expired — look up the place again.",
            "contact_call_no_phone" to "This contact has no number.",
            "contact_call_expired" to "This contact card expired — ask for the contact again.",
        )

        val RU_FEEDBACK: Map<String, String> = mapOf(
            "guidance_started" to "Навигация запущена.",
            "guidance_started_with_stops" to "Навигация запущена, остановки в маршруте.",
            "route_reissued_guidance_restarted" to
                "Маршрут перестроен с новой остановкой, навигация перезапущена.",
            "stops_dropped_add_them_in_maps" to "Оставшиеся остановки добавьте в Google Maps вручную.",
            "google_maps_has_no_clear_intent" to
                "Этот навигатор не останавливает навигацию по команде — нажмите «Стоп» в нём.",
            "navigator_has_no_clear_intent" to
                "Этот навигатор не останавливает навигацию по команде — нажмите «Стоп» в нём.",
            "search_only_not_started" to "Открыт поиск в навигаторе, маршрут не запущен.",
            "tap_the_start_button" to "Нажмите кнопку «Поехали» в навигаторе.",
            "navigator_has_no_waypoints" to "Этот навигатор не поддерживает остановки в маршруте.",
            "no_waypoints_support" to "Этот навигатор не поддерживает остановки в маршруте.",
            "google_maps_not_installed" to "Навигатор не установлен.",
            "google_maps_launch_failed" to "Не удалось открыть Google Maps.",
            "navigator_not_installed" to "Навигатор не установлен.",
            "route_url_too_long" to "Слишком длинный маршрут для ссылки.",
            "missing_destination" to "Не указано место.",
            "no_active_route" to "Маршрут не запущен — сначала назови конечную точку.",
            "too_many_stops" to "Больше 5 остановок не добавлю.",
            "provider_changed" to
                "Навигатор сменился после запуска маршрута — перезапусти маршрут, чтобы добавить остановку.",
        )

        val EN_FEEDBACK: Map<String, String> = mapOf(
            "guidance_started" to "Navigation started.",
            "guidance_started_with_stops" to "Navigation started, stops are on the route.",
            "route_reissued_guidance_restarted" to
                "Route rebuilt with the new stop; navigation restarted.",
            "stops_dropped_add_them_in_maps" to "Add the remaining stops manually in Google Maps.",
            "google_maps_has_no_clear_intent" to
                "This navigator cannot stop navigation by command — tap Stop in it.",
            "navigator_has_no_clear_intent" to
                "This navigator cannot stop navigation by command — tap Stop in it.",
            "search_only_not_started" to "Search opened in the navigator; no route started.",
            "tap_the_start_button" to "Tap Go in the navigator.",
            "navigator_has_no_waypoints" to "This navigator does not support stops on the route.",
            "no_waypoints_support" to "This navigator does not support stops on the route.",
            "google_maps_not_installed" to "Navigator is not installed.",
            "google_maps_launch_failed" to "Could not open Google Maps.",
            "navigator_not_installed" to "Navigator is not installed.",
            "route_url_too_long" to "Route link is too long.",
            "missing_destination" to "No destination specified.",
            "no_active_route" to "Route not started — name the final destination first.",
            "too_many_stops" to "I can add at most 5 stops.",
            "provider_changed" to
                "The navigator changed after the route started — restart the route to add a stop.",
        )
    }
}

// Logic Verified: production-derived tag vocabulary resolves (MESSAGES reflection + static and
// provider branch harvest); wording tables pinned to the derived set; unknown/empty/case-drift
// tags return null; RU + EN sentences pinned per tag incl. waypoints_dropped_* prefix;
// card hours row composition in RU/EN incl. mixed lines; PlaceBody localizer wiring source-scan;
// busy/done/failed copy in RU/EN; choice today-prefix in RU/EN.
// Bugs Documented: none (no production defect found while writing these tests).
// Fakes Updated: none (real AppStrings + LocalePreferences + real nav providers/contributor;
// mockk only for the package resolver and provider resolver seams).
// Review Status: reviewer round 1 findings addressed.
