package com.bydmate.app.ui.assistant.strip

import androidx.compose.ui.graphics.ImageBitmap
import com.bydmate.app.assistant.core.AssistantSettings
import com.bydmate.app.assistant.core.ContextSanitizer
import com.bydmate.app.assistant.core.VisibleStrip
import com.bydmate.app.assistant.core.VisibleStripKind
import com.bydmate.app.assistant.ports.MuteDuration
import com.bydmate.app.assistant.ports.MuteScope

/** Default countdown of a strip in seconds (`messages_strip_sec`, Section 4.13). */
const val STRIP_DEFAULT_COUNTDOWN_SECONDS = 20

/** Cap of a sender name or number on the strip and in its screen entry (Section 4.10 item 15). */
internal const val STRIP_SENDER_MAX_CHARS = 40

/** Cap of the other short third-party texts of a spec (app label, time). */
private const val STRIP_SHORT_TEXT_MAX_CHARS = 24

private val STRIP_WHITESPACE = Regex("\\s+")
private val STRIP_CONTROL_AND_FORMAT = Regex("[\\p{Cc}\\p{Cf}]")

/**
 * One notification for the strip (Sections 4.6.3, 4.7.2, 4.12), passed to [Notifier.show].
 *
 * Later units (messages, calls, the backlog at connect) build a spec and hand it over; they never
 * edit the strip UI. The strip shows the app [icon] when supplied, the [sender] (or number), the
 * [kind], the [count], the [app] and the [time], and [messageText] only when the driver chose text
 * on arrival (T-2).
 *
 * Prefer the [message], [earlierMessages] and [missedCall] factories: they fill valid kind/action
 * combinations and read `messages_strip_sec` and `messages_sound` from [AssistantSettings].
 *
 * @property kind Message, earlier-messages summary or missed call.
 * @property ref Model-facing ref the notification is about (`t<n>` thread, `c<n>` caller); also the
 *   thread/source key of "one strip at a time": a newer spec with the same key (same thread)
 *   updates the shown strip, another key replaces it and adds "+N". Null keys on [sender].
 * @property sender Sender name or number; sanitized to one line and capped at 40 characters. A
 *   blank sender renders the localized "unknown sender" fallback label.
 * @property app App label shown after the sender (e.g. WhatsApp); null for a missed call.
 * @property count Messages the entry stands for; clamped to at least 1.
 * @property time Displayed clock time (`HH:mm`); null omits the time.
 * @property icon App icon bitmap the producer supplies (Section 4.6.3), rendered at 32 dp before
 *   the sender; null keeps the text-only "sender · app" strip.
 * @property countdownSeconds Seconds from presentation until the strip expires
 *   (`messages_strip_sec`; a late window attach only shortens the remaining time); 0 hides the
 *   countdown and keeps the strip until it is dismissed or replaced.
 * @property canPlay False hides the Play action; [onPlay] null also hides it.
 * @property canCallBack False hides Call back (a missed call without a dialable number, Section
 *   4.7.1); [onCallBack] null also hides it.
 * @property chime False suppresses the chime for this notification (e.g. the earlier-messages
 *   summary, or `messages_sound` off); the strip still holds the chime while the assistant speaks
 *   or a call is active.
 * @property onPlay Tapped Play handler; the strip hides before the handler runs.
 * @property onCallBack Tapped Call back handler; the strip hides before the handler runs.
 * @property onDismiss Driver closed the strip with ✕ (or the close ring).
 * @property onExpire The countdown ran out; the strip is already hidden.
 */
data class StripSpec(
    val kind: VisibleStripKind,
    val ref: String? = null,
    val sender: String,
    val app: String? = null,
    val count: Int = 1,
    val time: String? = null,
    val icon: ImageBitmap? = null,
    val countdownSeconds: Int = STRIP_DEFAULT_COUNTDOWN_SECONDS,
    val canPlay: Boolean = true,
    val canCallBack: Boolean = true,
    val chime: Boolean = true,
    val onPlay: (() -> Unit)? = null,
    val onCallBack: (() -> Unit)? = null,
    val onDismiss: (() -> Unit)? = null,
    val onExpire: (() -> Unit)? = null,
    /** Another thread's notification took this strip's place; it won't expire or take taps. */
    val onReplaced: (() -> Unit)? = null,
    /** What `<context screen>` names instead of [sender], for text others wrote (a group title). */
    val screenSender: String? = null,
    /** True for a group message: the strip chimes at most once a minute (MSG-16). */
    val throttleChime: Boolean = false,
    /** Message text to draw under the sender (T-2); null shows none. Never part of [visibleEntry]. */
    val messageText: StripText? = null,
    /** Mutes this chat or everyone (M-6); null hides the mute control. The strip hides first. */
    val onMute: ((MuteScope, MuteDuration) -> Unit)? = null,
) {
    /** Identity of the notification's thread or source for the "one strip at a time" bookkeeping. */
    internal val key: String
        get() = ref?.let(::cleanSender)?.takeIf { it.isNotEmpty() } ?: "${kind.wire}:${cleanSender(sender)}"

    /**
     * The screen-text entry this spec reports as the Stage's `ScreenState.visibleStrip`. It reaches
     * the model, so an unknown sender's number is masked here; the drawn strip keeps it (MSG-10).
     */
    internal fun visibleEntry(): VisibleStrip = VisibleStrip(
        kind = kind,
        ref = ref?.let(::cleanShortText)?.takeIf { it.isNotEmpty() },
        sender = ContextSanitizer.maskPhoneNumbers(cleanSender(screenSender ?: sender)),
    )

    /** Copy with every third-party text sanitized for display and the screen entry. */
    internal fun sanitized(): StripSpec = copy(
        ref = ref?.let(::cleanShortText)?.takeIf { it.isNotEmpty() },
        sender = cleanSender(sender),
        app = app?.let { cleanText(it, STRIP_SHORT_TEXT_MAX_CHARS) }?.takeIf { it.isNotEmpty() },
        count = count.coerceAtLeast(1),
        time = time?.let { cleanText(it, STRIP_SHORT_TEXT_MAX_CHARS) }?.takeIf { it.isNotEmpty() },
        countdownSeconds = countdownSeconds.coerceAtLeast(0),
    )

    companion object {
        /**
         * Spec for a new message, or newer messages of one thread (Sections 4.6.3, 4.12): Play
         * and ✕, countdown `messages_strip_sec` and chime `messages_sound` from [settings] (20 s
         * and on without settings).
         *
         * @param settings Settings the strip time and sound come from; null keeps 20 s and chime on.
         * @param onPlay Play handler (Play is hidden when null); [onDismiss] ✕ handler; [onExpire]
         *   countdown handler.
         * @param messageText Message text drawn under the sender; [onMute] mute handler (the mute
         *   control is hidden when null).
         */
        @Suppress("LongParameterList") // one named argument per strip field a message carries
        fun message(
            settings: AssistantSettings?,
            sender: String,
            app: String? = null,
            count: Int = 1,
            time: String? = null,
            ref: String? = null,
            icon: ImageBitmap? = null,
            onPlay: (() -> Unit)? = null,
            onDismiss: (() -> Unit)? = null,
            onExpire: (() -> Unit)? = null,
            throttleChime: Boolean = false,
            onReplaced: (() -> Unit)? = null,
            screenSender: String? = null,
            messageText: StripText? = null,
            onMute: ((MuteScope, MuteDuration) -> Unit)? = null,
        ): StripSpec = StripSpec(
            kind = VisibleStripKind.MESSAGE,
            ref = ref,
            sender = sender,
            app = app,
            count = count,
            time = time,
            icon = icon,
            countdownSeconds = settings?.messagesStripSec() ?: STRIP_DEFAULT_COUNTDOWN_SECONDS,
            chime = settings?.messagesSound() ?: true,
            onPlay = onPlay,
            onDismiss = onDismiss,
            onExpire = onExpire,
            throttleChime = throttleChime,
            onReplaced = onReplaced,
            screenSender = screenSender,
            messageText = messageText,
            onMute = onMute,
        )

        /**
         * Spec for the one-line "N earlier messages" summary shown at connect (Section 4.6.1):
         * Play and ✕, no chime, countdown `messages_strip_sec` from [settings]. [sender] names
         * the senders (`Anna, Jan`) and is optional for a summary without one thread.
         */
        @Suppress("LongParameterList") // one named argument per strip field a summary carries
        fun earlierMessages(
            settings: AssistantSettings?,
            sender: String = "",
            count: Int,
            time: String? = null,
            ref: String? = null,
            onPlay: (() -> Unit)? = null,
            onDismiss: (() -> Unit)? = null,
            onExpire: (() -> Unit)? = null,
            screenSender: String? = null,
        ): StripSpec = StripSpec(
            kind = VisibleStripKind.EARLIER_MESSAGES,
            ref = ref,
            sender = sender,
            count = count,
            time = time,
            countdownSeconds = settings?.messagesStripSec() ?: STRIP_DEFAULT_COUNTDOWN_SECONDS,
            chime = false,
            onPlay = onPlay,
            onDismiss = onDismiss,
            screenSender = screenSender,
            onExpire = onExpire,
        )

        /**
         * Spec for a missed call (Section 4.7.2): Call back and ✕, no chime, countdown
         * `messages_strip_sec` from [settings]. [hasNumber] false hides Call back for a hidden
         * caller (Section 4.7.1); [onCallBack] null hides it as well; [icon] is an optional
         * producer-supplied phone glyph (the strip is text-only without one).
         */
        @Suppress("LongParameterList") // one named argument per strip field a missed call carries
        fun missedCall(
            settings: AssistantSettings?,
            sender: String,
            ref: String? = null,
            time: String? = null,
            hasNumber: Boolean = true,
            icon: ImageBitmap? = null,
            onCallBack: (() -> Unit)? = null,
            onDismiss: (() -> Unit)? = null,
            onExpire: (() -> Unit)? = null,
        ): StripSpec = StripSpec(
            kind = VisibleStripKind.MISSED_CALL,
            ref = ref,
            sender = sender,
            time = time,
            icon = icon,
            countdownSeconds = settings?.messagesStripSec() ?: STRIP_DEFAULT_COUNTDOWN_SECONDS,
            canPlay = false,
            canCallBack = hasNumber,
            chime = false,
            onCallBack = onCallBack,
            onDismiss = onDismiss,
            onExpire = onExpire,
        )
    }
}

/** Message text for the strip; its own type so that no `toString` can put it in a log (T-4). */
class StripText(val value: String) {
    override fun equals(other: Any?): Boolean = other is StripText && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = "StripText(redacted)"
}

private fun cleanSender(text: String): String = cleanText(text, STRIP_SENDER_MAX_CHARS)

private fun cleanShortText(text: String): String = cleanText(text, STRIP_SHORT_TEXT_MAX_CHARS)

/** Strips control and format characters (bidi, zero-width), collapses to one line and caps at [maxChars]. */
private fun cleanText(text: String, maxChars: Int): String =
    text.replace(STRIP_CONTROL_AND_FORMAT, " ").replace(STRIP_WHITESPACE, " ").trim().take(maxChars).trim()
