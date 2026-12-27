package com.bydmate.app.phonelink

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch

/**
 * Fan-out of phone pushes and the connect-time `messages.active` result to the capability units
 * (plan section 4.3.2), through the link sources. Published from the link client; subscribed to
 * by [LinkMessagesSource], [LinkCalendarCache] and [LinkCallStateSource].
 *
 * Delivery is lossless and ordered: publishers enqueue without blocking and one forwarder
 * coroutine per stream emits to subscribers, suspending while a slow subscriber's buffer is full.
 * A stream with no subscriber discards values, as a `SharedFlow` replay-0 always does.
 */
class LinkPushBus(scope: CoroutineScope) {

    private val messagesPostedStream = PushStream<PhoneMessageThread>(scope, MESSAGES_BUFFER)
    private val messagesRemovedStream = PushStream<PhoneMessagesRemoved>(scope, MESSAGES_BUFFER)
    private val messagesActiveStream = PushStream<List<PhoneMessageThread>>(scope, SNAPSHOT_BUFFER)
    private val messagesReadyStream = PushStream<Unit>(scope, SNAPSHOT_BUFFER)
    private val calendarChangedStream = PushStream<Unit>(scope, CALENDAR_BUFFER)
    private val callStateStream = PushStream<PhoneCallStateEvent>(scope, CALLS_BUFFER)
    private val callMissedStream = PushStream<PhoneMissedCall>(scope, CALLS_BUFFER)

    /** `messages.posted` pushes: a thread with newly notified messages. */
    val messagesPosted: SharedFlow<PhoneMessageThread> = messagesPostedStream.flow

    /** `messages.removed` pushes: a thread's notification left the phone. */
    val messagesRemoved: SharedFlow<PhoneMessagesRemoved> = messagesRemovedStream.flow

    /** The `messages.active` catch-up result after a session's `session.hello`. */
    val messagesActive: SharedFlow<List<PhoneMessageThread>> = messagesActiveStream.flow

    /** A session's first exchange passed its backlog step with messages ready and allowed. */
    val messagesReady: SharedFlow<Unit> = messagesReadyStream.flow

    /** `calendar.changed` pushes: calendar data on the phone changed. */
    val calendarChanged: SharedFlow<Unit> = calendarChangedStream.flow

    /** `calls.state` pushes: the phone's call state changed. */
    val callState: SharedFlow<PhoneCallStateEvent> = callStateStream.flow

    /** `calls.missed` pushes: an unanswered incoming call stopped ringing. */
    val callMissed: SharedFlow<PhoneMissedCall> = callMissedStream.flow

    internal fun publishMessagesPosted(thread: PhoneMessageThread) {
        messagesPostedStream.publish(thread)
    }

    internal fun publishMessagesRemoved(removed: PhoneMessagesRemoved) {
        messagesRemovedStream.publish(removed)
    }

    internal fun publishMessagesActive(threads: List<PhoneMessageThread>) {
        messagesActiveStream.publish(threads)
    }

    internal fun publishMessagesReady() {
        messagesReadyStream.publish(Unit)
    }

    internal fun publishCalendarChanged() {
        calendarChangedStream.publish(Unit)
    }

    internal fun publishCallState(event: PhoneCallStateEvent) {
        callStateStream.publish(event)
    }

    internal fun publishCallMissed(missed: PhoneMissedCall) {
        callMissedStream.publish(missed)
    }

    /**
     * One push stream with an unbounded publisher queue and a suspending subscriber buffer.
     *
     * [publish] never blocks and never drops; the forwarder keeps the order and suspends on
     * `emit` while a subscriber's buffer is full, so nothing is lost under a burst.
     */
    private class PushStream<T>(scope: CoroutineScope, subscriberBuffer: Int) {
        private val _flow = MutableSharedFlow<T>(
            replay = 0,
            extraBufferCapacity = subscriberBuffer,
            onBufferOverflow = BufferOverflow.SUSPEND,
        )
        private val queue = Channel<T>(Channel.UNLIMITED)

        val flow: SharedFlow<T> = _flow

        init {
            scope.launch {
                for (item in queue) _flow.emit(item)
            }
        }

        fun publish(value: T) {
            queue.trySend(value)
        }
    }

    private companion object {
        const val MESSAGES_BUFFER = 64
        const val SNAPSHOT_BUFFER = 4
        const val CALENDAR_BUFFER = 8
        const val CALLS_BUFFER = 16
    }
}
