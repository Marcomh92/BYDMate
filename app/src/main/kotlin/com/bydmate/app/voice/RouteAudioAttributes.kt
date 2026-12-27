package com.bydmate.app.voice

import android.media.AudioAttributes

/** The attributes every track for this candidate is built with, speech and beeps alike. */
internal fun RouteCandidate.toAudioAttributes(): AudioAttributes = when (this) {
    is RouteCandidate.Stream -> AudioAttributes.Builder().setLegacyStreamType(streamType).build()
    is RouteCandidate.Usage -> AudioAttributes.Builder()
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .setUsage(usage)
        .build()
}
