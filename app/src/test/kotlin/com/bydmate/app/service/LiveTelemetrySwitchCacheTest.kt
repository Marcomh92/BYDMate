package com.bydmate.app.service

import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.FakeSettingsDao
import com.bydmate.app.data.local.dao.SettingsDao
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.remote.IternioTelemetryClient
import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** With both telemetry sinks off, ticks leave the settings table alone until a switch is written. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class LiveTelemetrySwitchCacheTest {

    private class CountingSettingsDao(val fake: FakeSettingsDao = FakeSettingsDao()) : SettingsDao by fake {
        var reads = 0
        var afterRead: (suspend (String) -> Unit)? = null

        override suspend fun get(key: String): String? {
            reads++
            val value = fake.get(key)
            afterRead?.invoke(key)
            return value
        }
    }

    private val dao = CountingSettingsDao()
    private val settings = SettingsRepository(dao, mockk<LocalePreferences>(relaxed = true))
    private val telemetryClient = mockk<IternioTelemetryClient>(relaxed = true).also {
        // Stop after the payload step: whether a send was reached is all these tests ask.
        every { it.buildTelemetry(any(), any(), any(), any(), any(), any(), any()) } returns null
    }
    private val data = mockk<DiParsData>(relaxed = true)
    private var nowMs = 1_000_000L

    private fun TestScope.sender() = LiveTelemetrySender(
        settings, this, mockk(relaxed = true), telemetryClient, mockk(relaxed = true),
    )

    private fun TestScope.tick(sender: LiveTelemetrySender) {
        nowMs += 60_000L
        sender.maybeSendIternioTelemetry(data, nowMs)
        runCurrent()
    }

    private val webhookOn = mapOf(
        SettingsRepository.KEY_WEBHOOK_URL to "https://example.invalid/hook",
        SettingsRepository.KEY_WEBHOOK_ENABLED to "true",
    )

    @Test fun `a switched-off sender reads nothing more until it is switched on`() = runTest {
        val sender = sender()
        tick(sender)
        assertTrue(dao.reads > 0)
        dao.reads = 0

        repeat(5) { tick(sender) }
        assertEquals(0, dao.reads)

        settings.setStrings(webhookOn)
        tick(sender)

        assertTrue(dao.reads > 0)
        verify(exactly = 1) { telemetryClient.buildTelemetry(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `a switch written while the settings are being read is picked up next tick`() = runTest {
        settings.setString(SettingsRepository.KEY_WEBHOOK_URL, "https://example.invalid/hook")
        val sender = sender()
        dao.afterRead = { key ->
            if (key == SettingsRepository.KEY_WEBHOOK_ENABLED) {
                dao.afterRead = null
                settings.setString(SettingsRepository.KEY_WEBHOOK_ENABLED, "true")
            }
        }

        tick(sender) // read "off", switched on before the tick finished
        tick(sender)

        verify(exactly = 1) { telemetryClient.buildTelemetry(any(), any(), any(), any(), any(), any(), any()) }
    }
}
