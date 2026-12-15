package com.bydmate.app.agent.nav

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.navdata.NavPackages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * U1: the real package-manager probe behind assistant launch and route start. Each Robolectric
 * test gets fresh app/package-manager state, so every case starts with nothing installed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class GoogleMapsPackageResolverTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val resolver = GoogleMapsPackageResolver(app)

    @Test fun `both variants installed prefers microG in order`() {
        install(NavPackages.GOOGLE_MAPS_MICROG)
        install(NavPackages.GOOGLE_MAPS_ORIGINAL)

        assertEquals(NavPackages.GOOGLE_MAPS_MICROG, resolver.installedPackage())
        assertEquals(
            listOf(NavPackages.GOOGLE_MAPS_MICROG, NavPackages.GOOGLE_MAPS_ORIGINAL),
            resolver.installedPackages(),
        )
    }

    @Test fun `only microG installed resolves microG`() {
        install(NavPackages.GOOGLE_MAPS_MICROG)

        assertEquals(NavPackages.GOOGLE_MAPS_MICROG, resolver.installedPackage())
        assertEquals(listOf(NavPackages.GOOGLE_MAPS_MICROG), resolver.installedPackages())
    }

    @Test fun `only stock installed resolves stock`() {
        install(NavPackages.GOOGLE_MAPS_ORIGINAL)

        assertEquals(NavPackages.GOOGLE_MAPS_ORIGINAL, resolver.installedPackage())
        assertEquals(listOf(NavPackages.GOOGLE_MAPS_ORIGINAL), resolver.installedPackages())
    }

    @Test fun `neither variant installed resolves to nothing`() {
        assertNull(resolver.installedPackage())
        assertTrue(resolver.installedPackages().isEmpty())
    }

    /** The probe is `getLaunchIntentForPackage`, so the shadow needs a launcher activity. */
    private fun install(pkg: String) {
        val pm = shadowOf(app.packageManager)
        pm.addActivityIfNotPresent(ComponentName(pkg, "$pkg.Main"))
        pm.addIntentFilterForActivity(
            ComponentName(pkg, "$pkg.Main"),
            IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            },
        )
    }
}
