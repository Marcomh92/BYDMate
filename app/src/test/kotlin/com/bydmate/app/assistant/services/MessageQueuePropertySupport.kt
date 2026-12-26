package com.bydmate.app.assistant.services

import java.util.Random

/**
 * Keeps, per chat, the messages the queue still owes the driver, from the events and snapshots only.
 * A message leaves when it was read, offered without a yes, part of a refused or released step, or its
 * chat was removed, dismissed or cleared.
 */
internal class Ledger {
    val owed = HashMap<String, LinkedHashSet<String>>()
    private val known = HashSet<String>()
    private var previous: QueueStep? = null
    private var isDelivered = false

    fun record(event: QueueEvent, snapshot: QueueSnapshot) {
        val before = previous
        val current = before?.token
        recordChats(event)
        if (before != null) recordOutcome(before, event, snapshot)
        snapshot.effects.filterIsInstance<QueueEffect.Dismiss>().forEach { owed.remove(it.chatKey) }
        isDelivered = snapshot.step != null &&
            (event is QueueEvent.StepDelivered && event.token == snapshot.step.token ||
                isDelivered && snapshot.step.token == current)
        previous = snapshot.step
    }

    /** What the event says about the chats, whatever step is running. */
    private fun recordChats(event: QueueEvent) {
        when (event) {
            is QueueEvent.MessageArrived -> add(event.chatKey, listOf(event.messageKey))
            is QueueEvent.PlayTapped -> event.chats.forEach { add(it.chatKey, it.messageKeys) }
            is QueueEvent.ReadRequested -> add(event.chat.chatKey, event.chat.messageKeys)
            is QueueEvent.MessagesRemoved -> owed.remove(event.chatKey)
            is QueueEvent.DismissTapped -> owed.remove(event.chatKey)
            is QueueEvent.ContentCleared -> owed.clear()
            else -> Unit
        }
    }

    /** What the event says about the step that was running. */
    private fun recordOutcome(before: QueueStep, event: QueueEvent, snapshot: QueueSnapshot) {
        val current = before.token
        when (event) {
            is QueueEvent.ReadFinished -> if (event.token == current && before is QueueStep.Read) settle(before)
            is QueueEvent.StepFailed -> if (event.token == current) release(before)
            is QueueEvent.OfferClosed -> if (event.token == current && before is QueueStep.Offer) release(before)
            is QueueEvent.ClockAdvanced -> if (snapshot.step?.token != current) release(before)
            else -> Unit
        }
    }

    private fun add(chat: String, keys: List<String>) {
        val fresh = keys.filter { known.add(it) }
        owed.getOrPut(chat) { LinkedHashSet() }.addAll(fresh)
    }

    private fun settle(read: QueueStep.Read) {
        owed[read.chatKey]?.removeAll(read.messageKeys.toSet())
    }

    /** The step's own messages; a delivered offer covers the whole chat, which stays unread on the phone. */
    private fun release(step: QueueStep) {
        when (step) {
            is QueueStep.Offer ->
                if (isDelivered) owed.remove(step.chatKey) else owed[step.chatKey]?.removeAll(step.messageKeys.toSet())
            is QueueStep.Read -> owed[step.chatKey]?.removeAll(step.messageKeys.toSet())
            else -> Unit
        }
    }
}

/**
 * Keeps the chats whose delivered continue question was cut off by the driver asking for another
 * chat, until their next step, or until their chat is removed or the driver turns to it.
 */
internal class PostponedQuestions {
    private val postponed = mutableSetOf<String>()
    private val wrong = mutableListOf<String>()
    private var previous: QueueStep? = null
    private var isDelivered = false
    var count = 0
        private set

    fun violations(): List<String> =
        wrong + if (postponed.isEmpty()) emptyList() else listOf("never came back $postponed")

    fun record(event: QueueEvent, snapshot: QueueSnapshot) {
        val before = previous
        val step = snapshot.step
        val asked = askedFor(event)
        forget(event, asked)
        if (before is QueueStep.AskContinue && isCutOff(before, asked, step)) {
            postponed += before.chatKey
            count++
        }
        if (step != null && step.token != before?.token) comeBack(step)
        isDelivered = step != null &&
            (event is QueueEvent.StepDelivered && event.token == step.token ||
                isDelivered && step.token == before?.token)
        previous = step
    }

    private fun askedFor(event: QueueEvent): Set<String> = when (event) {
        is QueueEvent.PlayTapped -> event.chats.map { it.chatKey }.toSet()
        is QueueEvent.ReadRequested -> setOf(event.chat.chatKey)
        else -> emptySet()
    }

    private fun forget(event: QueueEvent, asked: Set<String>) {
        postponed -= asked
        when (event) {
            is QueueEvent.MessagesRemoved -> postponed -= event.chatKey
            is QueueEvent.DismissTapped -> postponed -= event.chatKey
            is QueueEvent.ContentCleared -> postponed.clear()
            else -> Unit
        }
    }

    private fun isCutOff(before: QueueStep.AskContinue, asked: Set<String>, step: QueueStep?): Boolean =
        isDelivered && asked.isNotEmpty() && before.chatKey !in asked && step?.token != before.token

    private fun comeBack(step: QueueStep) {
        if (postponed.remove(step.chatKey) && step is QueueStep.AskReply) {
            wrong += "$step instead of the continue question"
        }
    }
}

/** Seeded source of events that follow the queue's protocol, mixed with late outcomes. */
internal class Simulation(
    seed: Long,
    private val withRequests: Boolean = true,
    private val withClock: Boolean = true,
) {
    private val random = Random(seed)
    private val queue = MessageQueue()
    private var messages = 0
    private var delivered = 0L
    private var latest: QueueSnapshot? = null
    private var observer: (QueueEvent, QueueSnapshot) -> Unit = { _, _ -> }

    /** Every token handed out so far, to build late outcomes from. */
    private val tokens = LinkedHashSet<Long>()
    var lastWasStale = false
        private set
    var now = 0L

    fun tick(): Long {
        now += 1 + random.nextInt(2_000)
        return now
    }

    fun send(event: QueueEvent): QueueSnapshot {
        val snapshot = queue.handle(event)
        snapshot.step?.let { tokens += it.token }
        latest = snapshot
        observer(event, snapshot)
        return snapshot
    }

    fun run(observe: (QueueEvent, QueueSnapshot) -> Unit) {
        observer = observe
        send(policy(auto = random.nextBoolean(), quiet = false))
        repeat(EVENTS) {
            lastWasStale = false
            val roll = random.nextInt(100)
            val step = latest?.step
            when {
                roll < 8 -> lateOutcome()?.let {
                    lastWasStale = true
                    send(it)
                } ?: send(arrival())
                roll < 35 && step != null -> send(progress(step))
                else -> send(other())
            }
        }
        lastWasStale = false
    }

    /** Answers every step positively until the floor is empty. */
    fun cooperativeDrain(observe: (QueueEvent, QueueSnapshot) -> Unit) {
        observer = observe
        var snapshot = send(QueueEvent.AssistantIdle(tick()))
        var rounds = 0
        while (snapshot.floorChatKey != null && rounds++ < 500) {
            val step = snapshot.step
            snapshot = when {
                step == null -> send(QueueEvent.AssistantIdle(tick()))
                delivered != step.token -> deliver(step)
                step is QueueStep.Read -> send(QueueEvent.ReadFinished(tick(), step.token, false))
                step is QueueStep.Offer -> send(QueueEvent.Answered(tick(), step.token, true))
                else -> send(QueueEvent.AssistantIdle(tick()))
            }
        }
        check(snapshot.floorChatKey == null) { "queue did not drain: $snapshot" }
    }

    private fun deliver(step: QueueStep): QueueSnapshot {
        delivered = step.token
        return send(QueueEvent.StepDelivered(tick(), step.token))
    }

    private fun progress(step: QueueStep): QueueEvent {
        if (delivered != step.token) {
            delivered = step.token
            return QueueEvent.StepDelivered(tick(), step.token)
        }
        val roll = random.nextInt(10)
        val cause = if (random.nextBoolean()) QueueInterruption.BARGE_IN else QueueInterruption.CALL
        return when {
            roll == 0 -> QueueEvent.StepFailed(tick(), step.token)
            roll == 1 -> QueueEvent.StepInterrupted(tick(), step.token, cause)
            step is QueueStep.Read -> QueueEvent.ReadFinished(tick(), step.token, random.nextInt(3) == 0)
            step is QueueStep.Offer && roll == 2 -> QueueEvent.OfferClosed(tick(), step.token)
            step is QueueStep.AskReply -> QueueEvent.AssistantIdle(tick())
            roll == 3 -> QueueEvent.AssistantIdle(tick())
            else -> QueueEvent.Answered(tick(), step.token, random.nextBoolean())
        }
    }

    private fun lateOutcome(): QueueEvent? {
        val old = tokens.filter { it != latest?.step?.token }
        if (old.isEmpty()) return null
        val token = old[random.nextInt(old.size)]
        return when (random.nextInt(6)) {
            0 -> QueueEvent.StepDelivered(tick(), token)
            1 -> QueueEvent.StepFailed(tick(), token)
            2 -> QueueEvent.StepInterrupted(tick(), token, QueueInterruption.CALL)
            3 -> QueueEvent.OfferClosed(tick(), token)
            4 -> QueueEvent.Answered(tick(), token, false)
            else -> QueueEvent.ReadFinished(tick(), token, true)
        }
    }

    private fun other(): QueueEvent {
        val roll = random.nextInt(40)
        return when {
            roll < 14 -> arrival()
            roll < 19 -> QueueEvent.AssistantIdle(tick())
            roll < 23 -> QueueEvent.AssistantBusy(tick())
            roll < 32 -> endOrPolicy(roll)
            else -> driverOrClock(roll)
        }
    }

    private fun endOrPolicy(roll: Int): QueueEvent = when {
        roll < 27 -> QueueEvent.MessagesRemoved(tick(), chat(), QueueRemovalReason.entries[random.nextInt(5)])
        roll < 29 -> QueueEvent.DismissTapped(tick(), chat())
        roll < 30 -> QueueEvent.ContentCleared(tick())
        else -> policy(auto = random.nextBoolean(), quiet = random.nextInt(4) == 0)
    }

    private fun driverOrClock(roll: Int): QueueEvent {
        return when {
            roll < 33 -> QueueEvent.DriverMovedOn(tick())
            roll < 36 && withRequests -> QueueEvent.PlayTapped(tick(), tappedChats())
            roll < 38 && withRequests -> QueueEvent.ReadRequested(tick(), queueChat(chat()))
            withClock -> {
                now += random.nextInt(90_000)
                QueueEvent.ClockAdvanced(now)
            }
            else -> QueueEvent.AssistantIdle(tick())
        }
    }

    private fun policy(auto: Boolean, quiet: Boolean) =
        QueueEvent.PolicyChanged(tick(), auto, random.nextBoolean(), quiet)

    private fun chat() = "c${random.nextInt(4)}"

    private fun arrival(): QueueEvent {
        val chat = chat()
        return QueueEvent.MessageArrived(tick(), chat, "$chat-m${messages++}", canReply = chat != "c3")
    }

    private fun queueChat(chat: String) =
        QueueChat(chat, listOf("$chat-m${messages++}"), canReply = chat != "c3")

    private fun tappedChats(): List<QueueChat> {
        val first = random.nextInt(4)
        return (0..random.nextInt(2)).map { queueChat("c${(first + it) % 4}") }
    }

    private companion object {
        const val EVENTS = 250
    }
}
