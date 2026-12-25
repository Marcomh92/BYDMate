package com.bydmate.app.ui.debug

import android.os.Process
import android.os.SystemClock
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.platform.LegacyHeadUnit
import com.bydmate.app.voice.SherpaTtsEngine
import com.bydmate.app.voice.VoiceAudioPrefs
import kotlinx.coroutines.delay

/**
 * Speech, ringtone, chime and start-up measurements for checks 12, 16, 19 and 20.
 *
 * All sampling runs on the caller's background dispatcher; none of these functions may run on
 * the main thread (W-25: H2). The TTS probes never touch the car's ringtone themselves: they only
 * observe the audio stack while our own phrase plays.
 */
internal class HeadUnitSpikeSpeechProbe(private val runtime: HeadUnitSpikeRuntime) {

    /**
     * Check 12: speaks the test phrase, samples the active playback configurations while it
     * speaks, and evaluates whether the app's own playback can be told apart from navigation
     * guidance by the production criteria (`AndroidAudioActivityPort`): own playback by own UID,
     * foreign navigation guidance by a listed `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE`
     * configuration. `isActive` is recorded but is not a criterion.
     *
     * Session ids are recorded for the plan record but are not a verdict criterion: production
     * passes `ownAudioSessionIds = { emptySet() }` and excludes own playback by UID.
     */
    suspend fun speakAndSample(): SpikeTtsProbe {
        val ready = runCatching { runtime.ttsEngine.isReady() }.getOrDefault(false)
        val enqueued = runCatching { runtime.ttsEngine.speak(TTS_TEST_PHRASE) }.getOrDefault(false)
        val seen = LinkedHashMap<String, SpikePlaybackConfig>()
        var configsReadable = true
        var configsError: String? = null
        var ownWhileSpeaking = false
        sampleWhileSpeaking(enqueued) { speaking, _, configs, error ->
            if (error != null) {
                configsReadable = false
                configsError = error
            }
            for (config in configs) {
                seen.putIfAbsent(config.key(), config)
                if (speaking && config.isOwnUid) ownWhileSpeaking = true
            }
        }
        val own = seen.values.filter { it.isOwnUid }
        val guidance = seen.values.filter { it.isNavigationGuidance && !it.isOwnUid }
        val (verdict, reason) = evaluateTts(
            enqueued = enqueued,
            configsReadable = configsReadable,
            ownSeen = own.isNotEmpty(),
            ownWhileSpeaking = ownWhileSpeaking,
            guidanceSeen = guidance.isNotEmpty(),
            configsError = configsError,
        )
        return SpikeTtsProbe(
            ready = ready,
            enqueued = enqueued,
            configsReadable = configsReadable,
            ownConfigSeen = own.isNotEmpty(),
            ownWhileSpeaking = ownWhileSpeaking,
            ownUids = own.map { it.clientUid }.distinct(),
            ownUsages = own.map { it.usageName }.distinct(),
            ownSessions = own.map { it.audioSessionId }.distinct(),
            guidanceSeen = guidance.isNotEmpty(),
            guidanceActiveSeen = guidance.any { it.isActive },
            guidanceUids = guidance.map { it.clientUid }.distinct(),
            guidanceSessions = guidance.map { it.audioSessionId }.distinct(),
            verdict = verdict,
            reason = reason,
        )
    }

    /**
     * Check 16: measures whether our speech lowers or cuts the car's ringtone. The driver starts
     * a ringtone (phone ringing) before tapping the button; the probe records the ringtone
     * playback configuration and ring volume before, during and after our phrase.
     */
    @Suppress("CyclomaticComplexMethod") // one probe: sample loop, verdict and reason share the same measurements
    suspend fun sampleRingtoneDuringSpeech(): SpikeProbeReport {
        val before = runtime.audioProbe.read()
        val (beforeConfigs, beforeError) = runtime.audioProbe.readConfigs()
        val baseRing = beforeConfigs.filter { it.isRingtone }
        val enqueued = runCatching { runtime.ttsEngine.speak(TTS_TEST_PHRASE) }.getOrDefault(false)
        var configsReadable = beforeError == null
        var speakingSamples = 0
        var minRingVolume = before.ringVolume
        var ringConfigSeenDuring = false
        var ownConfigSeenDuring = false
        val during = LinkedHashMap<String, SpikePlaybackConfig>()
        sampleWhileSpeaking(enqueued) { speaking, speechStarted, configs, error ->
            if (error != null) configsReadable = false
            for (config in configs) during.putIfAbsent(config.key(), config)
            if (speaking) {
                speakingSamples++
                val audio = runtime.audioProbe.read()
                if (audio.ringVolume >= 0 && audio.ringVolume < minRingVolume) minRingVolume = audio.ringVolume
                if (configs.any { it.isRingtone }) ringConfigSeenDuring = true
                if (configs.any { it.isOwnUid }) ownConfigSeenDuring = true
            } else if (speechStarted && configs.any { it.isRingtone }) {
                ringConfigSeenDuring = true
            }
        }
        val after = runtime.audioProbe.read()
        val (afterConfigs, _) = runtime.audioProbe.readConfigs()
        val ringConfigAfter = afterConfigs.any { it.isRingtone }
        val cut = baseRing.isNotEmpty() && !ringConfigSeenDuring && !ringConfigAfter
        val lowered = before.ringVolume > 0 && minRingVolume >= 0 && minRingVolume < before.ringVolume
        val verdict = when {
            !enqueued -> SpikeVerdict.CANNOT_MEASURE
            !configsReadable -> SpikeVerdict.CANNOT_MEASURE
            speakingSamples == 0 -> SpikeVerdict.CANNOT_MEASURE
            baseRing.isEmpty() -> SpikeVerdict.CANNOT_MEASURE
            cut -> SpikeVerdict.FAIL
            lowered -> SpikeVerdict.FAIL
            else -> SpikeVerdict.PASS
        }
        val reason = when {
            !enqueued -> "test phrase was not enqueued"
            !configsReadable -> "playback configurations unreadable"
            speakingSamples == 0 -> "no speech observed while sampling (scripted engine or TTS silent)"
            baseRing.isEmpty() -> "no ringtone playback configuration at the start (is the phone ringing?)"
            cut -> "ringtone playback configuration disappeared while our speech played"
            lowered -> "ring volume dropped from ${before.ringVolume} to $minRingVolume while our speech played"
            else -> "ringtone playback configuration stayed active and ring volume unchanged (${before.ringVolume})"
        }
        val value = "reason=$reason beforeRingVol=${before.ringVolume} minRingVol=$minRingVolume " +
            "afterRingVol=${after.ringVolume} baseRingConfigs=${baseRing.size} " +
            "ringDuring=$ringConfigSeenDuring ringAfter=$ringConfigAfter ownDuring=$ownConfigSeenDuring " +
            "speakingSamples=$speakingSamples configsDuring=[${during.values.joinToString(" ; ") { it.short() }}] " +
            "before=[${before.describe()}] after=[${after.describe()}]"
        return SpikeProbeReport(value, verdict)
    }

    /**
     * Check 19: plays the app chime and reports the stream [VoiceEarcon] actually used and
     * whether the platform accepted the tone. PASS only when the tone started on the BYD voice
     * stream (17, `SherpaTtsEngine.BYD_STREAM_BTTS`); a fallback to the music stream or a
     * rejected start is FAIL. When `getStreamMaxVolume(17)` is not positive the chime is skipped
     * on purpose: a `ToneGenerator` on a missing stream can crash natively (LIVE-1), which
     * `runCatching` cannot catch, and the verdict is COULD NOT MEASURE.
     */
    suspend fun runChime(): SpikeProbeReport {
        val stream = CHIME_STREAM
        val maxVolume = runCatching { runtime.audioManager.getStreamMaxVolume(stream) }.getOrNull() ?: -1
        val volume = runCatching { runtime.audioManager.getStreamVolume(stream) }.getOrNull() ?: -1
        val route = runCatching { VoiceAudioPrefs.outputRoute(runtime.voicePrefs) }.getOrNull()
        val routeName = route?.name ?: "?"
        val requestedStream = if (route == null) {
            -1
        } else {
            runCatching { VoiceAudioPrefs.earconStreamType(route, LegacyHeadUnit.isAndroid10) }.getOrDefault(-1)
        }
        if (maxVolume <= 0) {
            return SpikeProbeReport(
                "stream=$stream max=$maxVolume vol=$volume route=$routeName requestedStream=$requestedStream " +
                    "playedStream=none started=false reason=stream-not-present-skipped",
                SpikeVerdict.CANNOT_MEASURE,
            )
        }
        val seen = LinkedHashMap<String, SpikePlaybackConfig>()
        val playback = runCatching { runtime.voiceEarcon.chimePlayback() }.getOrNull()
        val startedAt = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - startedAt < CHIME_SAMPLE_MS) {
            val (configs, _) = runtime.audioProbe.readConfigs()
            for (config in configs) seen.putIfAbsent(config.key(), config)
            delay(CHIME_SAMPLE_INTERVAL_MS)
        }
        val playedStream = playback?.stream
        val started = playback?.started == true
        val own = seen.values.filter { it.isOwnUid }
        val value = "stream=$stream max=$maxVolume vol=$volume route=$routeName " +
            "requestedStream=$requestedStream playedStream=${playedStream ?: -1} started=$started " +
            "ownConfigSeen=${own.isNotEmpty()} configs=[${seen.values.joinToString(" ; ") { it.short() }}]"
        return SpikeProbeReport(
            value,
            if (playedStream == stream && started) SpikeVerdict.PASS else SpikeVerdict.FAIL,
        )
    }

    /**
     * Check 20: app start-up time from the diagnostics trace (`app onCreate ms=…`, emitted at the
     * end of `BYDMateApp.onCreate`), plus the process start times the kernel reports for this
     * process so a quick start can be compared before and after v3 (W-03).
     */
    suspend fun readStartupTime(): SpikeProbeReport {
        val lines = runCatching {
            Trace.flush()
            Trace.lines()
        }.getOrElse { error ->
            return SpikeProbeReport(
                "error=${error.javaClass.simpleName}: ${error.message}",
                SpikeVerdict.CANNOT_MEASURE,
            )
        }
        val onCreateMs = lines.mapNotNull { line ->
            if (!line.contains("onCreate")) return@mapNotNull null
            MS_REGEX.find(line)?.groupValues?.getOrNull(1)?.toLongOrNull()
        }
        val serviceStarts = lines.filter { it.contains("service-start") }.takeLast(START_LINES)
        val processStartElapsed = runCatching { Process.getStartElapsedRealtime() }.getOrNull()
        val processStartUptime = runCatching { Process.getStartUptimeMillis() }.getOrNull()
        val processAgeMs = processStartElapsed?.let { SystemClock.elapsedRealtime() - it }
        val verdict = when {
            lines.isEmpty() -> SpikeVerdict.CANNOT_MEASURE
            onCreateMs.isNotEmpty() -> SpikeVerdict.PASS
            else -> SpikeVerdict.FAIL
        }
        val value = "onCreateMs(last ${START_LINES})=${onCreateMs.takeLast(START_LINES)} " +
            "processStartElapsedMs=$processStartElapsed processStartUptimeMs=$processStartUptime " +
            "processAgeMs=$processAgeMs traceLines=${lines.size} " +
            "serviceStarts=[${serviceStarts.joinToString(" / ").oneLine()}]"
        return SpikeProbeReport(value, verdict)
    }

    private fun SpikePlaybackConfig.key(): String =
        "$clientUid/$audioSessionId/$usage/$isActive/$playerType"

    /**
     * Samples the playback configurations while the test phrase speaks, for checks 12 and 16.
     *
     * Runs until the engine has been quiet for [TTS_QUIET_GRACE_MS] after speaking started, or
     * [TTS_SAMPLE_MAX_MS] at most. [onTick] receives whether the engine is speaking right now,
     * whether speech has been observed at all, the configurations and the read error.
     */
    private suspend fun sampleWhileSpeaking(
        enqueued: Boolean,
        onTick: (speaking: Boolean, speechStarted: Boolean, configs: List<SpikePlaybackConfig>, error: String?) -> Unit,
    ) {
        if (!enqueued) return
        val startedAt = SystemClock.elapsedRealtime()
        var speechStarted = false
        var quietSince: Long? = null
        while (SystemClock.elapsedRealtime() - startedAt < TTS_SAMPLE_MAX_MS) {
            val speaking = runCatching { runtime.ttsEngine.speaking.value || runtime.ttsEngine.audible() }
                .getOrDefault(false)
            if (speaking) {
                speechStarted = true
                quietSince = null
            } else if (speechStarted) {
                val quietStart = quietSince ?: SystemClock.elapsedRealtime().also { quietSince = it }
                if (SystemClock.elapsedRealtime() - quietStart >= TTS_QUIET_GRACE_MS) break
            }
            val (configs, error) = runtime.audioProbe.readConfigs()
            onTick(speaking, speechStarted, configs, error)
            delay(TTS_SAMPLE_INTERVAL_MS)
        }
    }

    companion object {
        /** BYD voice stream 17, the stream the app chime plays on (`SherpaTtsEngine.BYD_STREAM_BTTS`). */
        const val CHIME_STREAM = SherpaTtsEngine.BYD_STREAM_BTTS

        /** Test phrase: long enough to sample several playback configurations. */
        const val TTS_TEST_PHRASE = "Head unit spike speech test. One, two, three, four, five."

        private const val TTS_SAMPLE_MAX_MS = 10_000L
        private const val TTS_SAMPLE_INTERVAL_MS = 250L
        private const val TTS_QUIET_GRACE_MS = 1_000L
        private const val CHIME_SAMPLE_MS = 700L
        private const val CHIME_SAMPLE_INTERVAL_MS = 50L
        private const val START_LINES = 5
        private val MS_REGEX = Regex("""\bms=(\d+)""")

        /**
         * The verdict of check 12 from the sampled configs. Production separates own playback by
         * the app's UID (`getClientUid() != ownUid`) and counts guidance by a listed
         * navigation-guidance configuration. Simultaneous playback and disjoint audio sessions are
         * neither required nor used.
         */
        @Suppress("LongParameterList") // one flag per check-12 verdict input
        fun evaluateTts(
            enqueued: Boolean,
            configsReadable: Boolean,
            ownSeen: Boolean,
            ownWhileSpeaking: Boolean,
            guidanceSeen: Boolean,
            configsError: String?,
        ): Pair<SpikeVerdict, String> = when {
            !enqueued -> SpikeVerdict.CANNOT_MEASURE to "test phrase was not enqueued"
            !configsReadable -> SpikeVerdict.CANNOT_MEASURE to
                "playback configurations unreadable (${configsError ?: "error"})"
            !ownSeen || !ownWhileSpeaking -> SpikeVerdict.CANNOT_MEASURE to
                "no own-UID playback configuration while the phrase spoke (scripted engine or clientUid not readable)"
            !guidanceSeen -> SpikeVerdict.CANNOT_MEASURE to
                "own TTS identified by UID; no navigation-guidance configuration in the window (run check 3 while Maps speaks)"
            else -> SpikeVerdict.PASS to
                "own playback separated by own UID; navigation-guidance configuration from another UID recognised"
        }
    }
}
