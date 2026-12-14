package com.bydmate.app.data.automation

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.bydmate.app.agent.nav.NavigationUriLauncher
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Starts a map URI from the application context.
 *
 * `NEW_TASK` is required because there is no activity here; the app already holds
 * `START_ACTIVITIES_FROM_BACKGROUND`, so a launch from the foreground service or the assistant's
 * overlay is permitted. Failures are logged and reported as `false` — never as a silent success.
 */
@Singleton
class AndroidNavigationUriLauncher @Inject constructor(
    @ApplicationContext private val context: Context,
) : NavigationUriLauncher {

    override fun launch(uri: String, packageName: String?): Boolean {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (packageName != null) setPackage(packageName)
        }
        return try {
            context.startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "no activity for $uri (package=$packageName): ${e.message}")
            false
        } catch (e: SecurityException) {
            Log.w(TAG, "launch refused for $uri (package=$packageName): ${e.message}")
            false
        }
    }

    private companion object {
        const val TAG = "NavLaunch"
    }
}
