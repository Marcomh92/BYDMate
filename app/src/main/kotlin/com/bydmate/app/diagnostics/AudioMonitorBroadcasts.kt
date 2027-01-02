package com.bydmate.app.diagnostics

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Handler

// Sent by the framework but not part of its public API.
private const val VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
private const val STREAM_MUTE_CHANGED = "android.media.STREAM_MUTE_CHANGED_ACTION"
private const val MASTER_MUTE_CHANGED = "android.media.MASTER_MUTE_CHANGED_ACTION"
private const val EXTRA_STREAM = "android.media.EXTRA_VOLUME_STREAM_TYPE"
private const val EXTRA_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"
private const val EXTRA_PREVIOUS = "android.media.EXTRA_PREV_VOLUME_STREAM_VALUE"
private const val EXTRA_STREAM_MUTED = "android.media.EXTRA_STREAM_VOLUME_MUTED"
private const val EXTRA_MASTER_MUTED = "android.media.EXTRA_MASTER_VOLUME_MUTED"

/**
 * Reports the volume, mute, ringer mode and SCO broadcasts to [onChange] on [handler], until the
 * returned function is called. A firmware that keeps one from apps just never reports it.
 */
internal fun registerAudioBroadcasts(
    context: Context,
    handler: Handler,
    onChange: (String, List<Pair<String, Any?>>) -> Unit,
): () -> Unit {
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(receiverContext: Context, intent: Intent) {
            runCatching { reading(intent)?.let { (name, fields) -> onChange(name, fields) } }
        }
    }
    val filter = IntentFilter().apply {
        addAction(VOLUME_CHANGED)
        addAction(STREAM_MUTE_CHANGED)
        addAction(MASTER_MUTE_CHANGED)
        addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
        addAction(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
    }
    runCatching { context.registerReceiver(receiver, filter, null, handler) }
    return { runCatching { context.unregisterReceiver(receiver) } }
}

private fun reading(intent: Intent): Pair<String, List<Pair<String, Any?>>>? {
    val stream = intent.getIntExtra(EXTRA_STREAM, -1)
    return when (intent.action) {
        VOLUME_CHANGED -> "${AudioMonitorVolumeWatch.VOLUME_PREFIX}s$stream" to listOf(
            "stream" to stream,
            "value" to intent.getIntExtra(EXTRA_VALUE, -1),
            "prev" to intent.getIntExtra(EXTRA_PREVIOUS, -1),
        )
        STREAM_MUTE_CHANGED -> "${AudioMonitorVolumeWatch.MUTE_PREFIX}s$stream" to listOf(
            "stream" to stream,
            "muted" to intent.getBooleanExtra(EXTRA_STREAM_MUTED, false),
        )
        MASTER_MUTE_CHANGED -> "master_mute" to listOf("muted" to intent.getBooleanExtra(EXTRA_MASTER_MUTED, false))
        AudioManager.RINGER_MODE_CHANGED_ACTION ->
            "ringer_broadcast" to listOf("ringer" to intent.getIntExtra(AudioManager.EXTRA_RINGER_MODE, -1))
        AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED ->
            "sco_broadcast" to listOf("state" to intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1))
        else -> null
    }
}
