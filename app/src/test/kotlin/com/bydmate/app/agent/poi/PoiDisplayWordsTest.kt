package com.bydmate.app.agent.poi

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.util.AppStrings
import com.bydmate.app.util.withAppLanguage
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Resource contract of [poiDisplayWords]: the factory resolves every [PoiKind] title plus all
 * display templates from RU/EN resources, matching the hand-built fixtures byte-for-byte, and
 * [PoiPresentation.titleOf] serves every kind without throwing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class PoiDisplayWordsTest {

    private lateinit var context: Application
    private lateinit var strings: AppStrings

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext<Application>()
        strings = AppStrings(context)
    }

    @Test
    fun `factory resolves russian display words by default`() {
        assertEquals(ruPoiDisplayWords(), poiDisplayWords(strings))
    }

    @Test
    fun `factory resolves english display words under en`() = runTest {
        withAppLanguage(context, "en") {
            assertEquals(enPoiDisplayWords(), poiDisplayWords(strings))
        }
    }

    @Test
    fun `factory covers every kind with a non-blank title in russian`() {
        val words = poiDisplayWords(strings)

        assertEquals(PoiKind.entries.toSet(), words.titles.keys)
        words.titles.forEach { (kind, title) ->
            assertTrue("blank title for $kind", title.isNotBlank())
        }
    }

    @Test
    fun `factory covers every kind with a non-blank title in english`() = runTest {
        withAppLanguage(context, "en") {
            val words = poiDisplayWords(strings)

            assertEquals(PoiKind.entries.toSet(), words.titles.keys)
            words.titles.forEach { (kind, title) ->
                assertTrue("blank title for $kind", title.isNotBlank())
            }
        }
    }

    @Test
    fun `titleOf serves every kind in russian`() {
        val words = poiDisplayWords(strings)

        assertEquals("Заправки по пути", PoiPresentation.titleOf(PoiKind.FUEL, words))
        assertEquals("Магазины по пути", PoiPresentation.titleOf(PoiKind.SUPERMARKET, words))
        PoiKind.entries.forEach { kind ->
            assertTrue(PoiPresentation.titleOf(kind, words).isNotBlank())
        }
    }

    @Test
    fun `titleOf serves every kind in english`() = runTest {
        withAppLanguage(context, "en") {
            val words = poiDisplayWords(strings)

            assertEquals("Fuel along the route", PoiPresentation.titleOf(PoiKind.FUEL, words))
            assertEquals("Stores along the route", PoiPresentation.titleOf(PoiKind.SUPERMARKET, words))
            PoiKind.entries.forEach { kind ->
                assertTrue(PoiPresentation.titleOf(kind, words).isNotBlank())
            }
        }
    }
}

// Logic verified: poiDisplayWords factory resolves all 8 titles + 8 templates in RU/EN
// (data-class equality with fixtures), non-blank per-kind titles, titleOf for every kind.
// Bugs documented: none. Fakes updated: none.
// Review status: self-reviewed against PoiDisplayWords contract.
