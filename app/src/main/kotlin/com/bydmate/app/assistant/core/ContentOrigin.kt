package com.bydmate.app.assistant.core

/**
 * Where a piece of content came from (D-9, AV-16): the car itself, the paired phone, or a third
 * party. Phone content is recognised by this mark rather than by a list of names; marked content
 * never reaches a persisted store and third-party text is untrusted (W-17 consumes this mark).
 */
enum class ContentOrigin {
    /** Content the car or its own services produced. */
    CAR,

    /** Content that arrived from the paired phone (calendar, messages, calls, contacts). */
    PHONE,

    /** Third-party text (invitation titles, places, message text, notes). */
    THIRD_PARTY;

    /** True when this content came from the phone (phone data or third-party text). */
    val isPhoneContent: Boolean get() = this != CAR

    /** True when this content is untrusted third-party text. */
    val isThirdParty: Boolean get() = this == THIRD_PARTY

    /** Combines two origins; the most restrictive wins (third-party over phone over car). */
    fun merge(other: ContentOrigin): ContentOrigin = when {
        this == THIRD_PARTY || other == THIRD_PARTY -> THIRD_PARTY
        this == PHONE || other == PHONE -> PHONE
        else -> CAR
    }
}

/** Combines [origins] into one mark; the most restrictive origin wins. */
fun Iterable<ContentOrigin>.mergedOrigin(): ContentOrigin =
    fold(ContentOrigin.CAR) { acc, origin -> acc.merge(origin) }
