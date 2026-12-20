package com.bydmate.app.assistant.core

import com.bydmate.app.voice.VoiceLanguage
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round-3 C4 guard for System[0]: every variant (language x reply style x memory
 * mode x powertrain x cards on/off) stays within 4,608 UTF-8 bytes, no acute
 * clock-time wording appears, and no template slot is left unreplaced.
 *
 * Lives outside `ContextAssemblerTest` (owned by the stage/core workstream) so the
 * 192-variant sweep is pinned independently of the assembler behavior tests.
 */
class System0BudgetRound3Test {

    private fun allProfiles(): List<SessionProfile> {
        var profiles = VoiceLanguage.entries.map { SessionProfile(language = it) }
        profiles = profiles.flatMap { base -> ReplyStyle.entries.map { base.copy(replyStyle = it) } }
        profiles = profiles.flatMap { base -> listOf(true, false).map { base.copy(proactiveMemory = it) } }
        profiles = profiles.flatMap { base -> Powertrain.entries.map { base.copy(powertrain = it) } }
        profiles = profiles.flatMap { base -> listOf(true, false).map { base.copy(cardsEnabled = it) } }
        return profiles
    }

    @Test
    fun `system0 stays within 4608 utf-8 bytes in every one of the 192 variants`() {
        val profiles = allProfiles()
        assertEquals(
            "12 languages x 2 reply styles x 2 memory x 2 powertrain x 2 cards",
            VoiceLanguage.entries.size * 16,
            profiles.size,
        )
        var widest = 0
        for (profile in profiles) {
            val bytes = ContextAssembler.system0(profile).toByteArray(Charsets.UTF_8).size
            assertTrue("System0 is $bytes bytes for $profile (budget 4608)", bytes <= MAX_SYSTEM0_BYTES)
            if (bytes > widest) widest = bytes
        }
        // Sanity: the sweep measured real prompts (the round-3 review computed a
        // 4,573-byte worst case), not empty strings.
        assertTrue("widest variant measured $widest bytes", widest > 4_000)
    }

    @Test
    fun `system0 never contains fourteen fifteen in any variant`() {
        // Clock times must be the native spoken form of the reply language; the
        // literal digit-by-digit reading "fourteen fifteen" must never be taught.
        for (profile in allProfiles()) {
            val system0 = ContextAssembler.system0(profile)
            assertFalse(
                "fourteen fifteen in $profile",
                system0.lowercase(Locale.ROOT).contains("fourteen fifteen"),
            )
        }
    }

    @Test
    fun `system0 leaves no unreplaced template slot in any variant`() {
        for (profile in allProfiles()) {
            val system0 = ContextAssembler.system0(profile)
            assertFalse("leftover slot in $profile: $system0", Regex("""\{[A-Z_]+\}""").containsMatchIn(system0))
        }
    }

    private companion object {
        const val MAX_SYSTEM0_BYTES = 4_608
    }
}
