package com.bydmate.app.assistant.core

import com.bydmate.app.assistant.tools.CapabilityAvailability
import com.bydmate.app.voice.VoiceLanguage
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round-3 C4 guard for System[0], raised for the v3 Appendix D section (Section 4.10 item 8,
 * ADR-022): every variant (language x reply style x memory mode x powertrain x cards on/off x
 * capability snapshot x message-text policy x read-back) stays within 6,144 UTF-8 bytes, no
 * acute clock-time wording appears, and no template slot is left unreplaced.
 *
 * Lives outside `ContextAssemblerTest` (owned by the stage/core workstream) so the variant sweep
 * is pinned independently of the assembler behavior tests.
 */
class System0BudgetRound3Test {

    /** One v3 profile dimension: persisted capabilities, message-text policy and read-back. */
    private data class V3Variant(
        val capabilities: CapabilityAvailability,
        val messagesAiText: MessagesAiText = MessagesAiText.ON_REQUEST,
        val messagesReadBack: Boolean = false,
    )

    private fun allProfiles(): List<SessionProfile> {
        var profiles = VoiceLanguage.entries.map { SessionProfile(language = it) }
        profiles = profiles.flatMap { base -> ReplyStyle.entries.map { base.copy(replyStyle = it) } }
        profiles = profiles.flatMap { base -> listOf(true, false).map { base.copy(proactiveMemory = it) } }
        profiles = profiles.flatMap { base -> Powertrain.entries.map { base.copy(powertrain = it) } }
        profiles = profiles.flatMap { base -> listOf(true, false).map { base.copy(cardsEnabled = it) } }
        profiles = profiles.flatMap { base ->
            V3_VARIANTS.map { variant ->
                base.copy(
                    capabilities = variant.capabilities,
                    messagesAiText = variant.messagesAiText,
                    messagesReadBack = variant.messagesReadBack,
                )
            }
        }
        return profiles
    }

    @Test
    fun `system0 stays within 6144 utf-8 bytes in every v3 variant`() {
        val profiles = allProfiles()
        assertEquals(
            "12 languages x 2 reply styles x 2 memory x 2 powertrain x 2 cards x v3 variants",
            VoiceLanguage.entries.size * 16 * V3_VARIANTS.size,
            profiles.size,
        )
        var widest = 0
        var widestProfile: SessionProfile? = null
        for (profile in profiles) {
            val bytes = ContextAssembler.system0(profile).toByteArray(Charsets.UTF_8).size
            if (bytes > widest) {
                widest = bytes
                widestProfile = profile
            }
        }
        assertTrue("System0 is $widest bytes for $widestProfile (budget 6144)", widest <= MAX_SYSTEM0_BYTES)
        // Sanity: the sweep measured real prompts including the Appendix D section.
        assertTrue("widest variant measured $widest bytes", widest > 6_000)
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
        const val MAX_SYSTEM0_BYTES = 6_144

        /**
         * Representative v3 dimensions: no phone; each single capability; calls via the link or
         * PBAP; every message-text policy with read-back off and on; and every capability with
         * the variant combinations that can widen the Messages line.
         */
        val V3_VARIANTS = listOf(
            V3Variant(CapabilityAvailability()),
            V3Variant(CapabilityAvailability(calendar = true)),
            V3Variant(CapabilityAvailability(messages = true)),
            V3Variant(CapabilityAvailability(messages = true), MessagesAiText.ALWAYS),
            V3Variant(CapabilityAvailability(messages = true), MessagesAiText.NEVER),
            V3Variant(CapabilityAvailability(messages = true), messagesReadBack = true),
            V3Variant(CapabilityAvailability(linkCalls = true)),
            V3Variant(CapabilityAvailability(pbapCalls = true)),
            V3Variant(
                CapabilityAvailability(calendar = true, messages = true, linkCalls = true),
                messagesReadBack = true,
            ),
            V3Variant(
                CapabilityAvailability(calendar = true, messages = true, linkCalls = true),
                MessagesAiText.ALWAYS,
            ),
            V3Variant(
                CapabilityAvailability(calendar = true, messages = true, linkCalls = true),
                MessagesAiText.NEVER,
                messagesReadBack = true,
            ),
        )
    }
}
