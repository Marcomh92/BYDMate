package com.bydmate.app.assistant.services

import com.bydmate.app.agent.WeatherClient
import com.bydmate.app.agent.nav.APPOINTMENT_ROUTE_LABEL
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.ports.PortFailure
import com.bydmate.app.assistant.ports.WeatherOutcome
import com.bydmate.app.assistant.ports.WeatherRequest
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** Second take-over round, F5: a stop's weather goes by its routing text, never a neutral label. */
class WeatherSecondRoundTest {

    private val client = mockk<WeatherClient> {
        coEvery { forecast(any(), any(), any()) } returns
            Result.success("""{"now":{"temp_c":7.5,"text":"overcast"},"days":[]}""")
        coEvery { geocode(any(), any()) } returns Result.success(WeatherClient.GeoPoint(52.09, 5.12, "Utrecht"))
    }
    private val settings = mockk<AssistantSettings> { every { voiceLanguage() } returns VoiceLanguage.EN }
    private val places = mockk<PlaceRepository> { coEvery { getAllSnapshot() } returns emptyList() }
    private val service = WeatherService(
        WeatherSources(client, mockk(), mockk(), mockk(), mockk(), places, settings),
    )

    @Test
    fun `F5 the routing text is geocoded instead of the label`() = runTest {
        service.report(
            WeatherRequest(where = "destination", locationName = "Kantoor", routingText = "Stationsplein 1, Utrecht"),
        )

        coVerify(exactly = 1) { client.geocode("Stationsplein 1, Utrecht", any()) }
        coVerify(exactly = 0) { client.geocode("Kantoor", any()) }
    }

    @Test
    fun `F5 a neutral label without routing text is not found and not geocoded`() = runTest {
        val outcome = service.report(
            WeatherRequest(where = "destination", locationName = APPOINTMENT_ROUTE_LABEL),
        )

        assertEquals(WeatherOutcome.Failure(PortFailure.NOT_FOUND), outcome)
        coVerify(exactly = 0) { client.geocode(any(), any()) }
    }

    @Test
    fun `F5 a neutral label never names the report of an explicit point`() = runTest {
        val outcome = service.report(
            WeatherRequest(
                where = "destination",
                latitude = 52.09,
                longitude = 5.12,
                locationName = APPOINTMENT_ROUTE_LABEL,
            ),
        ) as WeatherOutcome.Found

        assertEquals("here", outcome.report.location)
    }
}
