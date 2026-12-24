package com.bydmate.app.service

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.util.AppStrings
import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Release-asset selection (P9-U4): the exact BYDMate-v<tag>.apk asset wins in any order,
 * the single-.apk fallback applies, and the failure messages are the English literals.
 *
 * Logic verified: exact match first/last among several .apk assets, single-.apk fallback,
 * no-.apk failure, ambiguous multi-.apk failure with the count, missing tag_name failure,
 * blank download URL failure, and non-.apk assets ignored.
 * Bugs documented: none.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class UpdateCheckerAssetSelectionTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun checkerFor(jsonBody: String?, code: Int = 200): UpdateChecker {
        val interceptor = Interceptor {
            Response.Builder()
                .request(it.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code == 200) "OK" else "Error")
                // A null body is unconstructible through OkHttp's interceptor chain (it throws
                // IllegalStateException); a real wire-empty body is "" — see the empty-body test.
                .body((jsonBody ?: "").toResponseBody("application/json".toMediaType()))
                .build()
        }
        return UpdateChecker(OkHttpClient.Builder().addInterceptor(interceptor).build(), AppStrings(context))
    }

    private fun releaseJson(tag: String?, vararg assets: Pair<String, String>): String {
        val tagField = if (tag == null) "" else "\"tag_name\":\"$tag\","
        val assetJson = assets.joinToString(",") { (name, url) ->
            "{\"name\":\"$name\",\"browser_download_url\":\"$url\"}"
        }
        return "{$tagField\"assets\":[$assetJson]}"
    }

    private fun check(jsonBody: String): UpdateChecker.UpdateInfo? =
        runBlocking { checkerFor(jsonBody).checkForUpdate(context, forceCheck = true) }

    private fun checkFailure(jsonBody: String): String {
        try {
            check(jsonBody)
        } catch (e: IOException) {
            return e.message ?: ""
        }
        throw AssertionError("expected an IOException")
    }

    private fun checkFailure(checker: UpdateChecker): String {
        try {
            runBlocking { checker.checkForUpdate(context, forceCheck = true) }
        } catch (e: IOException) {
            return e.message ?: ""
        }
        throw AssertionError("expected an IOException")
    }

    @Test
    fun `exact BYDMate-v99_0_0_apk wins when it is not first`() {
        val info = check(
            releaseJson(
                "v99.0.0",
                "bydmate-light.apk" to "https://example.invalid/light.apk",
                "BYDMate-v99.0.0.apk" to "https://example.invalid/exact.apk",
                "bydmate-tv.apk" to "https://example.invalid/tv.apk",
            ),
        )
        assertEquals("https://example.invalid/exact.apk", info?.downloadUrl)
        assertEquals("99.0.0", info?.version)
    }

    @Test
    fun `exact asset wins in every order and non-apk assets are ignored`() {
        val orders = listOf(
            releaseJson(
                "v99.0.0",
                "BYDMate-v99.0.0.apk" to "https://example.invalid/exact.apk",
                "notes.zip" to "https://example.invalid/notes.zip",
                "other.apk" to "https://example.invalid/other.apk",
            ),
            releaseJson(
                "v99.0.0",
                "other.apk" to "https://example.invalid/other.apk",
                "notes.zip" to "https://example.invalid/notes.zip",
                "BYDMate-v99.0.0.apk" to "https://example.invalid/exact.apk",
            ),
        )
        orders.forEach { json ->
            assertEquals("https://example.invalid/exact.apk", check(json)?.downloadUrl)
        }
    }

    @Test
    fun `a single other apk is the fallback`() {
        val info = check(releaseJson("v99.0.0", "renamed-build.apk" to "https://example.invalid/only.apk"))
        assertEquals("https://example.invalid/only.apk", info?.downloadUrl)
    }

    @Test
    fun `no apk asset fails with the release tag in the message`() {
        val message = checkFailure(releaseJson("v99.0.0", "notes.zip" to "https://example.invalid/notes.zip"))
        assertEquals("No .apk asset in release 99.0.0", message)
    }

    @Test
    fun `several non-matching apks fail naming the expected asset and the count`() {
        val message = checkFailure(
            releaseJson(
                "v99.0.0",
                "a.apk" to "https://example.invalid/a.apk",
                "b.apk" to "https://example.invalid/b.apk",
                "c.apk" to "https://example.invalid/c.apk",
            ),
        )
        assertEquals(
            "No asset named BYDMate-v99.0.0.apk in release 99.0.0; 3 other .apk assets present",
            message,
        )
    }

    @Test
    fun `a missing tag_name fails before any asset selection`() {
        val message = checkFailure(releaseJson(null, "BYDMate-v99.0.0.apk" to "https://example.invalid/exact.apk"))
        assertEquals("Missing or empty tag_name in GitHub response", message)
    }

    @Test
    fun `an exact asset without a download url fails instead of falling back`() {
        val message = checkFailure(
            releaseJson(
                "v99.0.0",
                "BYDMate-v99.0.0.apk" to "",
                "other.apk" to "https://example.invalid/other.apk",
            ),
        )
        assertTrue(message.startsWith("Asset BYDMate-v99.0.0.apk has no browser_download_url"))
    }

    @Test
    fun `an HTTP error from GitHub fails with the status code`() {
        val message = checkFailure(checkerFor("{\"tag_name\":\"v99.0.0\"}", code = 503))
        assertEquals("GitHub API: HTTP 503", message)
    }

    // Regression test for BUG-043 (FIXED): UpdateChecker.checkForUpdate
    // (UpdateChecker.kt:90-91) treats an empty/whitespace-only body as
    // IOException("Empty response from GitHub") instead of letting JSONObject throw.
    // See: known_issues/fixed/BUG-043-updatechecker-empty-body-json-crash.md
    @Test
    fun `an empty GitHub response body fails instead of parsing`() {
        val message = checkFailure(checkerFor(null))
        assertEquals("Empty response from GitHub", message)
    }
}
