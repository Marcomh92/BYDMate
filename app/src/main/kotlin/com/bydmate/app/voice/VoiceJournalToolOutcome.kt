package com.bydmate.app.voice

/**
 * One tool executed during a voice session, persisted in [VoiceJournalEntry.tools] as its
 * `name` and `ok` verdict. Old journal files store both fields; the diagnostic dump prints
 * them apart from the answer.
 */
data class VoiceJournalToolOutcome(val name: String, val ok: Boolean)
