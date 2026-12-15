package com.bydmate.app.navdata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U1: both Google Maps variants count as Google, and the sideloaded ungoogled build wins when
 * both are installed. Pure JVM — no Android needed.
 */
class NavPackagesTest {

    @Test fun `googleMapsPackage prefers microG when both variants are installed`() {
        val bothInstalled = { pkg: String ->
            pkg == NavPackages.GOOGLE_MAPS_MICROG || pkg == NavPackages.GOOGLE_MAPS_ORIGINAL
        }
        assertEquals(
            NavPackages.GOOGLE_MAPS_MICROG,
            NavPackages.googleMapsPackage(bothInstalled),
        )
    }

    @Test fun `googleMapsPackage returns microG when only microG is installed`() {
        assertEquals(
            NavPackages.GOOGLE_MAPS_MICROG,
            NavPackages.googleMapsPackage { it == NavPackages.GOOGLE_MAPS_MICROG },
        )
    }

    @Test fun `googleMapsPackage falls back to stock when only stock is installed`() {
        assertEquals(
            NavPackages.GOOGLE_MAPS_ORIGINAL,
            NavPackages.googleMapsPackage { it == NavPackages.GOOGLE_MAPS_ORIGINAL },
        )
    }

    @Test fun `googleMapsPackage returns null when neither variant is installed`() {
        assertNull(NavPackages.googleMapsPackage { false })
    }

    @Test fun `ordered preference lists microG before stock`() {
        assertEquals(
            listOf(NavPackages.GOOGLE_MAPS_MICROG, NavPackages.GOOGLE_MAPS_ORIGINAL),
            NavPackages.GOOGLE_MAPS_ORDERED,
        )
    }

    @Test fun `isGoogle covers both variants and nothing else`() {
        assertTrue(NavPackages.isGoogle(NavPackages.GOOGLE_MAPS_MICROG))
        assertTrue(NavPackages.isGoogle(NavPackages.GOOGLE_MAPS_ORIGINAL))
        assertFalse(NavPackages.isGoogle("ru.yandex.yandexnavi"))
        assertFalse(NavPackages.isGoogle("ru.yandex.yandexmaps"))
        assertFalse(NavPackages.isGoogle("com.waze"))
    }

    @Test fun `guidance sources include both google variants`() {
        assertTrue(NavPackages.GOOGLE_MAPS_MICROG in NavPackages.GUIDANCE_SOURCES)
        assertTrue(NavPackages.GOOGLE_MAPS_ORIGINAL in NavPackages.GUIDANCE_SOURCES)
    }
}
