package com.bydmate.app.assistant.stage

import com.bydmate.app.assistant.core.AssistantFailure
import com.bydmate.app.assistant.core.CallAnnouncement
import com.bydmate.app.assistant.core.ListeningHint
import com.bydmate.app.assistant.core.ReplyStyle
import com.bydmate.app.assistant.core.TurnOrigin
import com.bydmate.app.assistant.core.TurnOutcome
import com.bydmate.app.assistant.core.TurnOutput
import com.bydmate.app.assistant.core.TurnTrace
import com.bydmate.app.assistant.core.toActionOrigin
import com.bydmate.app.voice.VoiceLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U2-D: [SpeechPolicy] sanitizes only the spoken variant of a final reply. [SpokenReply.displayed]
 * stays the trimmed raw transcript text, a reply that sanitizes to nothing falls back to that
 * trimmed raw text, and the non-reply plans (failure phrase, call announcement, silence) are
 * untouched app phrases. Cyrillic units are written as unicode escapes.
 */
class SpeechPolicySanitizeTest {

    private val policy = SpeechPolicy(PhraseCatalog())

    private fun completedOutput(
        origin: TurnOrigin = TurnOrigin.VOICE,
        finalReply: String?,
        startedCall: Boolean = false,
        callAnnouncement: CallAnnouncement? = null,
    ): TurnOutput {
        val trace = TurnTrace(origin = origin.toActionOrigin()).apply { turnStarted() }
        return TurnOutput(
            origin = origin,
            turnId = 1L,
            outcome = TurnOutcome.COMPLETED,
            finalReply = finalReply,
            failure = null,
            surfaces = emptyList(),
            cardStager = null,
            confirmationProposals = emptyList(),
            toolOutcomes = emptyList(),
            events = emptyList(),
            suggestedEvents = emptyList(),
            endsTurn = startedCall,
            startedCall = startedCall,
            callAnnouncement = callAnnouncement,
            pendingDial = null,
            endConversation = false,
            listening = ListeningHint.STATEMENT,
            capabilityScope = null,
            trace = trace,
        )
    }

    @Test
    fun `replyForSpeech strips markdown in spoken and keeps displayed raw`() {
        val raw = "  **Done** see [docs](https://example.com/x) https://example.com/y `now`  "
        val reply = policy.replyForSpeech(raw, ReplyStyle.NORMAL, moving = false, language = VoiceLanguage.EN)

        assertEquals("Done see docs now", reply.spoken)
        assertEquals(raw.trim(), reply.displayed)
        assertNull(reply.trim)
    }

    @Test
    fun `replyForSpeech falls back to the trimmed raw text when sanitizing leaves nothing speakable`() {
        val emoji = policy.replyForSpeech(
            "  \uD83D\uDE00  ",
            ReplyStyle.NORMAL,
            moving = false,
            language = VoiceLanguage.EN,
        )
        val urlOnly = policy.replyForSpeech(
            "https://example.com/raw",
            ReplyStyle.NORMAL,
            moving = false,
            language = VoiceLanguage.EN,
        )

        assertEquals("\uD83D\uDE00", emoji.spoken)
        assertEquals("\uD83D\uDE00", emoji.displayed)
        assertEquals("https://example.com/raw", urlOnly.spoken)
    }

    @Test
    fun `replyForSpeech expands RU units in spoken only and follows the language argument`() {
        val unit = "\u043A\u0412\u0442\u00B7\u0447"
        val text = "Used 18 $unit today"
        val russian = policy.replyForSpeech(text, ReplyStyle.NORMAL, moving = false, language = VoiceLanguage.RU)
        val byDefault = policy.replyForSpeech(text, ReplyStyle.NORMAL, moving = false)
        val english = policy.replyForSpeech(text, ReplyStyle.NORMAL, moving = false, language = VoiceLanguage.EN)

        assertTrue(russian.spoken.contains("\u043A\u0438\u043B\u043E\u0432\u0430\u0442\u0442-\u0447\u0430\u0441\u043E\u0432"))
        assertTrue(russian.displayed.contains(unit))
        assertFalse(russian.spoken.contains(unit))
        assertEquals(russian.spoken, byDefault.spoken)
        assertEquals(text, english.spoken)
    }

    @Test
    fun `replyForSpeech applies the brief-moving backstop before sanitizing the kept text`() {
        val raw = "**One** here. Two here. Three here. Four here."
        val reply = policy.replyForSpeech(raw, ReplyStyle.BRIEF, moving = true, language = VoiceLanguage.EN)

        assertEquals("One here. Two here. Three here.", reply.spoken)
        assertEquals(raw, reply.displayed)
        assertEquals("brief reply while moving: kept 3 sentences", reply.trim?.reason)
    }

    @Test
    fun `replyForSpeech word backstop keeps 60 words and sanitizes only the kept text`() {
        val raw = "**w1** " + (2..70).joinToString(" ") { "w$it" } + "."
        val reply = policy.replyForSpeech(raw, ReplyStyle.BRIEF, moving = true, language = VoiceLanguage.EN)

        assertEquals((1..60).joinToString(" ") { "w$it" }, reply.spoken)
        assertEquals(raw, reply.displayed)
        assertEquals("brief reply while moving: kept 60 words", reply.trim?.reason)
    }

    @Test
    fun `plan sanitizes a typed turn without applying the backstop or recording a trim`() {
        val raw = "**One** here. Two here. Three here. Four here."
        val output = completedOutput(origin = TurnOrigin.TYPED, finalReply = raw)
        val plan = policy.plan(output, VoiceLanguage.EN, ReplyStyle.BRIEF, announceCalls = true, moving = true)

        val replyPlan = plan as TurnSpeechPlan.Reply
        assertEquals("One here. Two here. Three here. Four here.", replyPlan.reply.spoken)
        assertEquals(raw, replyPlan.reply.displayed)
        assertNull(replyPlan.reply.trim)
        assertTrue(output.trace.lengthTrims.isEmpty())
    }

    @Test
    fun `plan sanitizes a voice final reply in the turn language`() {
        val output = completedOutput(finalReply = "  **All done** https://example.com  ")
        val plan = policy.plan(output, VoiceLanguage.EN, ReplyStyle.NORMAL, announceCalls = true, moving = false)

        val replyPlan = plan as TurnSpeechPlan.Reply
        assertEquals("All done", replyPlan.reply.spoken)
        assertEquals("**All done** https://example.com", replyPlan.reply.displayed)
    }

    @Test
    fun `plan speaks the catalog failure phrase and nothing else for a failed turn`() {
        val failure = AssistantFailure.INTERNAL_ERROR
        val output = TurnOutput.failed(TurnOrigin.VOICE, failure)
        val plan = policy.plan(output, VoiceLanguage.EN, ReplyStyle.NORMAL, announceCalls = true, moving = false)

        val failurePlan = plan as TurnSpeechPlan.Failure
        assertEquals(failure, failurePlan.failure)
        assertEquals(PhraseCatalog().failure(VoiceLanguage.EN, failure), failurePlan.phrase)
        assertFalse(failurePlan.phrase.isBlank())
    }

    @Test
    fun `plan speaks the app call announcement and stays silent for cancelled or reply-less turns`() {
        // The markdown-bearing name is deliberate: the catalog phrase must pass through
        // untouched, so a regression that sanitized this branch would strip the markers and
        // fail the exact-literal pin below (a plain name could not detect it).
        val announcement = CallAnnouncement(name = "**Anna**")
        val called = completedOutput(finalReply = null, startedCall = true, callAnnouncement = announcement)
        val announced = policy.plan(called, VoiceLanguage.EN, ReplyStyle.NORMAL, announceCalls = true, moving = false)
        val muted = policy.plan(called, VoiceLanguage.EN, ReplyStyle.NORMAL, announceCalls = false, moving = false)
        val cancelled = policy.plan(
            TurnOutput.cancelled(TurnOrigin.VOICE),
            VoiceLanguage.EN,
            ReplyStyle.NORMAL,
            announceCalls = true,
            moving = false,
        )
        val replyLess = policy.plan(
            completedOutput(finalReply = null),
            VoiceLanguage.EN,
            ReplyStyle.NORMAL,
            announceCalls = true,
            moving = false,
        )

        val callPlan = announced as TurnSpeechPlan.CallAnnouncement
        assertEquals("Calling **Anna**.", callPlan.phrase)
        assertEquals(TurnSpeechPlan.Silent, muted)
        assertEquals(TurnSpeechPlan.Silent, cancelled)
        assertEquals(TurnSpeechPlan.Silent, replyLess)
    }
}
