package com.bydmate.app.voice

/** The candidate a track was created for, and the [stream] and [usage] the framework granted it. */
data class OpenedTrack(val requested: RouteCandidate, val stream: Int?, val usage: Int?)
