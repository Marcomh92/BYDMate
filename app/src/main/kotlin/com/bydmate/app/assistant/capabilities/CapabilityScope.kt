package com.bydmate.app.assistant.capabilities

import com.bydmate.app.assistant.core.VisibleCardCloser
import com.bydmate.app.assistant.entities.EntityStore
import com.bydmate.app.assistant.safety.ActionOrigin
import com.bydmate.app.assistant.safety.AnswerEvidence
import com.bydmate.app.assistant.safety.MemoryWriteGuard
import com.bydmate.app.assistant.safety.SensitiveActionGate
import com.bydmate.app.assistant.safety.TappedCardAction
import com.bydmate.app.assistant.tools.ToolContext
import com.bydmate.app.assistant.tools.ToolOrigin
import com.bydmate.app.voice.SpeakerSeat
import java.util.concurrent.atomic.AtomicBoolean

/** How the harness places a claimed [DialRequest] (Section 4.9). */
enum class DialMode {
    /** The app holds call permission and places the call directly after the announcement. */
    CALL,

    /** The app lacks call permission and opens the dial screen after the announcement. */
    DIAL_SCREEN,
}

/**
 * A call the `call` tool has claimed and handed to the harness to place after the announcement
 * (Section 4.9): the app speaks "Calling {name}" and then places the call from this request.
 *
 * Never model-facing: [number] is the raw stored number of the target entity as the contact or
 * place holds it (INV-311), never a matching key. The dialer boundary applies
 * `PhoneNumbers.dialString` to it, which keeps `*`/`#` and turns a leading `00` into `+` without
 * ever adding or replacing a country code.
 *
 * @property number raw stored number of the target entity (a display form is fine); the dialer
 *   boundary derives the dialed string from it.
 * @property name target name spoken in the announcement.
 * @property label number label ("mobile") when the target has one; null for a place.
 * @property mode whether the harness places the call or only opens the dial screen.
 */
data class DialRequest(
    val number: String,
    val name: String,
    val label: String? = null,
    val mode: DialMode,
)

/**
 * Conversation- and turn-scoped collaborators that the capability and memory tools need from the
 * harness (Sections 4.8, 4.9, 4.12).
 *
 * The engine builds one instance per live turn and attaches it to the turn's [ToolContext] under
 * [ATTACHMENT_KEY]. A detached automation turn gets a throwaway entity store and gate so the gate
 * and the memory guard deny sensitive actions and writes.
 *
 * The scope is also the non-model-facing side channel of the turn: [claimDial] records the one
 * call a turn may place, and the harness reads it with [pendingDial] after the tool batch.
 *
 * @property turnId numeric turn id of the live conversation, used by the gate and by entity
 *   provenance.
 * @property entities per-conversation entity registry that allocates refs and holds summaries and
 *   details.
 * @property gate sensitive-action gate of the conversation (AV-04).
 * @property memoryGuard AV-09 write guard of the conversation.
 * @property driverSource the driver's utterance or pick label of this turn, recorded as a memory
 *   write's source; the model supplies no quote.
 * @property confirmAllCalls the "Always confirm calls" setting (`assistant_confirm_all_calls`).
 * @property tappedCard the harness card whose button the driver tapped; only for CARD_ACTION turns.
 * @property answer when this turn carries the driver's answer to a confirmation question (D-5):
 *   its origin (voice or typed) and the instant the answer started on the gate's clock; null for
 *   turns that cannot confirm or whose answer time is unknown.
 * @property screenCards closes the card on screen while the tool runs (`close_card`, a route start,
 *   a claimed call).
 * @property speaker the front seat the turn was spoken from; null when unknown or not spoken.
 */
@Suppress("LongParameterList") // the scope deliberately exposes every turn fact a tool may read
class CapabilityScope(
    val turnId: Long,
    val entities: EntityStore,
    val gate: SensitiveActionGate,
    val memoryGuard: MemoryWriteGuard,
    val driverSource: String = "",
    val confirmAllCalls: Boolean = false,
    val tappedCard: TappedCardAction? = null,
    val answer: AnswerEvidence? = null,
    val screenCards: VisibleCardCloser = VisibleCardCloser.None,
    val speaker: SpeakerSeat? = null,
) {
    private val dialClaimed = AtomicBoolean(false)

    @Volatile
    private var claimedDial: DialRequest? = null

    /**
     * Claims the turn's single call slot for [request] and records it as the turn's pending dial.
     * Returns false when a dial was already claimed in this turn, so a second `call` in the same
     * response cannot place another call; the first claim stays in place.
     */
    fun claimDial(request: DialRequest): Boolean {
        if (!dialClaimed.compareAndSet(false, true)) return false
        claimedDial = request
        return true
    }

    /** The call claimed in this turn, for the harness to announce and place after the tool batch; null when none. */
    fun pendingDial(): DialRequest? = claimedDial

    companion object {
        /** [ToolContext] attachment key under which the engine passes this scope. */
        const val ATTACHMENT_KEY = "assistant.capabilities.scope"
    }
}

/** Returns the capability scope attached to this turn, or null when the harness did not attach one. */
fun ToolContext.capabilityScope(): CapabilityScope? =
    attachment(CapabilityScope.ATTACHMENT_KEY, CapabilityScope::class.java)

/** Maps the tool turn origin to the safety gate's origin enum (Section 4.3). */
fun ToolOrigin.toActionOrigin(): ActionOrigin = when (this) {
    ToolOrigin.VOICE -> ActionOrigin.VOICE
    ToolOrigin.TYPED -> ActionOrigin.TYPED
    ToolOrigin.CARD_TAP -> ActionOrigin.CARD_TAP
    ToolOrigin.CARD_ACTION -> ActionOrigin.CARD_ACTION
    ToolOrigin.AUTOMATION -> ActionOrigin.AUTOMATION
    ToolOrigin.SYSTEM -> ActionOrigin.SYSTEM
}
