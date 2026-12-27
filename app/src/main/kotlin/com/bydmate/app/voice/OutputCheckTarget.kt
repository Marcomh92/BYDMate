package com.bydmate.app.voice

import javax.inject.Inject
import javax.inject.Singleton

/** Shared between [OutputCheck] and the speech engine that only plays for it. */
@Singleton
class OutputCheckTarget @Inject constructor() {
    /** The method the check engine plays through; null outside a check. */
    @Volatile var method: AssistantOutputMethod? = null

    /** The last track that engine created for [method]. */
    @Volatile var openedTrack: OpenedTrack? = null
}
