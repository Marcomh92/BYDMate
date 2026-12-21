package com.bydmate.app.data.setup

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * D2.0 preset behaviour for `google_multistop_mode`: the codec accepts only the `legs`/`native`
 * wires and round-trips them, and the Android runtime snapshot reports the normalized wire
 * (the applier side is pinned in [SetupPresetApplierTest]).
 */
class GoogleMultistopPresetTest {

    private fun systemJson(value: String): String = JSONObject().apply {
        put("format", SetupPresetCodec.FORMAT)
        put("version", 1)
        put("app_version", "4.6.0")
        put("name", "Modes")
        put("settings", JSONObject().put("system", JSONObject().put("google_multistop_mode", value)))
    }.toString()

    @Test fun `codec accepts legs and native and round-trips the field`() {
        for (wire in listOf("legs", "native")) {
            val parsed = SetupPresetCodec.parse(systemJson(wire)) as SetupPresetParseResult.Ok
            assertEquals(SetupValue.Str(wire), parsed.preset.values[SetupField.SYSTEM_GOOGLE_MULTISTOP_MODE])

            val exported = JSONObject(SetupPresetCodec.exportJson(parsed.preset, "4.6.0"))
            assertEquals(
                wire,
                exported.getJSONObject("settings").getJSONObject("system").getString("google_multistop_mode"),
            )
        }
    }

    @Test fun `codec rejects unknown and wrongly-cased multistop values`() {
        for (wire in listOf("turbo", "NATIVE", "Legs", "", "legs ")) {
            assertEquals(
                "value '$wire' must not parse",
                SetupPresetParseResult.Invalid,
                SetupPresetCodec.parse(systemJson(wire)),
            )
        }
    }

    @Test fun `system section carries the multistop field under its preset key`() {
        val field = SetupField.SYSTEM_GOOGLE_MULTISTOP_MODE
        assertEquals(SetupSection.SYSTEM, field.section)
        assertEquals("google_multistop_mode", field.jsonKey)
    }

    // The runtime snapshot normalization is a one-line mapping over the voice pref; pinning
    // the source line guards it without constructing the full Android runtime (no existing
    // test constructs it - its collaborators span Room, HUD, split and TTS).
    @Test fun `android runtime snapshot reports the normalized multistop wire`() {
        val source = listOf(
            File("src/main/kotlin/com/bydmate/app/data/setup/AndroidSetupPresetRuntime.kt"),
            File("app/src/main/kotlin/com/bydmate/app/data/setup/AndroidSetupPresetRuntime.kt"),
        ).firstOrNull { it.isFile }?.readText()
        assertTrue("runtime source must be locatable from user.dir=${System.getProperty("user.dir")}", source != null)
        assertTrue(
            "snapshot must normalize through GoogleMultistopMode.fromWire(...).wire",
            source!!.contains("SetupField.SYSTEM_GOOGLE_MULTISTOP_MODE") &&
                source.contains("GoogleMultistopMode.fromWire(") &&
                source.contains("RouteNavigatorUris.KEY_GOOGLE_MULTISTOP_MODE"),
        )
    }
}
