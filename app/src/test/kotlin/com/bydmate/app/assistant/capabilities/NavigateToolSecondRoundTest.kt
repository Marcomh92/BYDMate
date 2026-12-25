package com.bydmate.app.assistant.capabilities

import com.bydmate.app.assistant.capabilities.calendar.phoneEvent
import com.bydmate.app.assistant.capabilities.navigation.NavigateTool
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContentOrigin
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.fakes.FakePorts
import com.bydmate.app.assistant.fakes.FakeSharedPreferences
import com.bydmate.app.assistant.fakes.ScopeFixture
import com.bydmate.app.assistant.fakes.validatedArgs
import com.bydmate.app.assistant.ports.LinkCalendarCache
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** Second take-over round, F3: an address copied in the form the model saw is still phone text. */
class NavigateToolSecondRoundTest {

    private val settings =
        AssistantSettings(FakeSharedPreferences().seed(VoiceLanguage.PREF_KEY, VoiceLanguage.EN.code))

    private suspend fun originOf(location: String, to: String): ContentOrigin {
        val cache = mockk<LinkCalendarCache>()
        every { cache.events } returns MutableStateFlow(listOf(phoneEvent(beginMs = 1_000L, location = location)))
        val ports = FakePorts()
        val tool = NavigateTool(
            ports.routeLauncher,
            ports.memory,
            ports.savedPlaces,
            ports.contacts,
            settings,
            calendarCache = cache,
        )
        val args = JSONObject().put("to", to).toString()
        tool.execute(validatedArgs(tool, args), ScopeFixture().context())
        return ports.routeLauncher.launches.single().contentOrigin
    }

    @Test
    fun `F3 the shortened form of a long location marks the route as phone text`() = runTest {
        val location = "Tandartspraktijk Molenwijk, Kerkstraat 12, Haarlem"
        val shown = ContextSanitizer.name(location)
        assertNotEquals("the model must not see the full text", location, shown)

        assertEquals(ContentOrigin.THIRD_PARTY, originOf(location, shown))
    }

    @Test
    fun `F3 leaving out the postcode or the venue name still matches`() = runTest {
        assertEquals(
            ContentOrigin.THIRD_PARTY,
            originOf("Kerkstraat 12, 2011 AB Haarlem", "Kerkstraat 12 Haarlem"),
        )
        assertEquals(
            ContentOrigin.THIRD_PARTY,
            originOf("Bakkerij Jansen, Grote Markt, Haarlem", "Grote Markt, Haarlem"),
        )
    }

    @Test
    fun `F3 one word without a number stays the drivers own destination`() = runTest {
        assertEquals(ContentOrigin.CAR, originOf("Thuis", "Thuis"))
    }
}
