package com.bydmate.app.agent

import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.VoiceOverlayText
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P4-T1 survivor of Wave5CMemoryAndDialogTest: the memory/dialog tests exercised the deleted
 * v1 memory and orchestrator. The one surviving contract is the per-language
 * wait-cue phrase catalog (the v1 `filler` copy, now `VoiceOverlayText.stageWaitCue`).
 */
class Wave5CMemoryAndDialogTest {

    @Test fun `voice overlay wait cues cover all languages without Cyrillic on Latin or Arabic scripts`() {
        val nonCyrillic = setOf(
            VoiceLanguage.EN, VoiceLanguage.ES, VoiceLanguage.PL, VoiceLanguage.RO,
            VoiceLanguage.DE, VoiceLanguage.TR, VoiceLanguage.UZ, VoiceLanguage.AR,
            VoiceLanguage.NL,
        )
        val russian = VoiceOverlayText.stageWaitCue(VoiceLanguage.RU)
        assertTrue("RU wait cue blank", russian.isNotBlank())
        for (lang in VoiceLanguage.entries) {
            val cue = VoiceOverlayText.stageWaitCue(lang)
            assertTrue("$lang wait cue blank", cue.isNotBlank())
            if (lang != VoiceLanguage.RU && lang != VoiceLanguage.UK) {
                // UK legitimately shares the Russian cue copy (same Cyrillic phrasing).
                assertFalse("$lang wait cue equals RU: $cue", cue == russian)
                if (lang in nonCyrillic) {
                    assertFalse("$lang wait cue has Cyrillic: $cue", cue.any { it in 'Ѐ'..'ӿ' })
                }
            }
        }
    }
}
