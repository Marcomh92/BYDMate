package com.bydmate.app.assistant.cards

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.ui.assistant.AndroidCardTextProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Generic route-card title ([CardTextProvider.routeTitle]): the English interface default and
 * the resource-backed RU/EN strings behind [AndroidCardTextProvider], resolved through the
 * in-app language rather than the test JVM's system locale.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class RouteTitleCardTextTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `routeTitle default is the English generic title`() {
        assertEquals("Route", EnglishCardText.routeTitle())
    }

    @Test
    fun `routeTitle android provider resolves the RU and EN resources for the app language`() {
        val provider = AndroidCardTextProvider(ctx)

        LocalePreferences(ctx).setLanguage("ru")
        assertEquals("\u041C\u0430\u0440\u0448\u0440\u0443\u0442", provider.routeTitle())

        LocalePreferences(ctx).setLanguage("en")
        assertEquals("Route", provider.routeTitle())
    }
}
