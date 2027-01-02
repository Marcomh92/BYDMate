# Audio monitoring and Pause fallback (5.0.0-fork.12)

## What happened in the car

Owner settings: `Output channel` = Voice with a method saved by the output channel test, media handling
`Pause` for both listening and speaking.

1. Speech first played on its own channel with media paused.
2. A Bluetooth phone call came in. The assistant announced it and asked whether to answer while the head
   unit rang. The owner probably turned the volume down while it rang.
3. From then on every reply set the media volume to 0 or 1 and speech followed the media volume.
4. Later the car's own parking beeps were silent, although the reverse camera worked. Only a head unit
   restart fixed that, and it had happened once before.

Confirmed in code:

- With `Pause`, `AssistantMediaCoordinator.reconcilePauseLocked` falls back to DUCK (media index 1) when
  `MediaSessionPauser.pause()` returns false. It returns false whenever nothing is PLAYING, for example
  because the call already paused the player. `AudioManager.isMusicActive` is then true because of our own
  beep, our own speech or the ringtone, so the level really is lowered.
- Every other duck owner (`VoiceController` syncDuck, the session lease, the capture window,
  `VoiceAutomationActions`) also lowers media to 1 in that case: only a claimed paused-media hold stops them.
- During a call the head unit itself changes or mutes STREAM_MUSIC. A hold open at that moment takes that
  for the driver's knob and adopts it as the level to restore; a hold taken then stores it as the original.
- `resume()` is sent when a phase ends, also while a phone still rings or a call runs.

Not provable from the code: why the saved method stops working, and why the parking beeps go silent. The
monitoring must show that.

## Part A: Pause fallback and calls

Behaviour:

- **A1.** While the action of the current phase is PAUSE, no code of ours lowers STREAM_MUSIC, whether or not
  a player could be paused. The paused-media hold of `AudioCapture` is claimed in both cases, so all duck
  owners stay no-ops.
- **A2.** If nothing could be paused but something plays on, transient media focus is requested so other
  players stop; it is given back when the phase ends. The level rules stay as they are: speech that follows
  the media volume gets `PAUSED_MEDIA_VOLUME` (20) once the player is silent (or at once when speech shares
  the media stream), a player that never falls silent keeps its level, and speech with its own volume leaves
  the stream alone. The original level is back before anything resumes.
- **A3.** While a call rings or runs, and for 2 s after it, STREAM_MUSIC belongs to the car: no duck, no
  hold and no level write starts, and no baseline is read. A hold or duck that was open when the call
  started still gives back the level from before it, once, and never adopts a level seen during the call.
  An explicit volume command of the user keeps working.
- **A4.** A player we paused is not resumed while a phone rings, nor during a call that began after we paused
  it; it resumes once the call is over (plus the 2 s). A player we paused while a call already counted as
  active resumes at the end of the phase as today, because a left-behind call state must not keep media
  paused. A ringing state lasting more than 2 minutes counts as left behind.
- **A5.** An automation's speech (`VoiceAutomationActions`) does not duck media when the speaking action is
  PAUSE; the coordinator handles it.
- DUCK and MUTE keep their behaviour outside calls.

Constraints: lock order coordinator stateLock → AutoVoiceDuck.state → AudioCapture.duckLock; nothing blocks
under a lock; framework calls fail soft; call state comes from `CallActivityProbe` through an injectable lambda.
The class KDoc must describe the new rules.

Files: `voice/AudioCapture.kt`, `voice/AssistantMediaCoordinator.kt`, `voice/VoiceAutomationActions.kt`, the
matching providers in `di/VoiceModule.kt`. Not `VoiceController.kt` unless A1/A3 cannot be met otherwise.

## Part B: monitor core

New files under `app/src/main/kotlin/com/bydmate/app/diagnostics/`. Off by default, near-zero cost when off.

API (other parts code against exactly this):

```kotlin
/** Process-wide entry point, usable from any class without injection; a no-op until switched on. */
object AudioMonitor {
    val isOn: Boolean
    /** [fields] is only evaluated while the monitor is on. Never blocks, never throws. */
    fun event(area: String, what: String, fields: () -> List<Pair<String, Any?>> = { emptyList() })
    /** Asks for the system-side audio dumps around this moment; throttled. */
    fun requestSystemDump(reason: String)
}

@Singleton
class AudioMonitorRecorder {
    data class State(val isOn: Boolean, val storedBytes: Long)
    val state: StateFlow<State>
    fun setEnabled(isEnabled: Boolean)       // persisted; survives process death and reboot
    fun resumeIfEnabled()                    // called at service start
    suspend fun export(): Export             // zip in Downloads; works while on and after switching off
    sealed interface Export { data class Saved(val path: String, val bytes: Long) : Export
                              object Empty : Export
                              data class Failed(val reason: String) : Export }
}
```

- **Storage:** `filesDir/audio_monitor/`: rolling text segments (at most 16 MB in all) plus the system dumps
  as separate files (at most 24 MB, oldest dropped). Written within 1 s, because the owner restarts the head
  unit when the fault occurs. A restart of the app or the head unit continues the recording and writes a
  line saying so. Never in a backup, including the on/off setting. Switching off keeps what was collected.
- **Line format:** wall time with ms, elapsed-realtime ms, area, event, `key=value` fields.
- **Sampler** (own app scope, not the `TrackingService` tick), about once a second, logging only changes and
  a full state line every minute: audio mode; speakerphone, SCO and communication device; ringer mode;
  volume, maximum and mute of every stream 0..20 that exists; `isMusicActive`; active playback
  configurations (usage, content type, flags, device); active recording configurations (source, device,
  silenced); output devices; media sessions (package and playback state); call state
  (`CallActivityProbe`); gear and speed. Use the platform callbacks where they exist (playback, recording,
  devices, mode and communication device on API 31+) so short events are not missed.
- **System dumps** through the helper (Part C), one part at a time so car commands are not held up: when the
  monitor starts, when a call starts ringing, is answered and ends (and 5 s after it ends), when the audio
  mode changes to or from a call mode, when gear goes to R (and 5 s later), when speech did not play through
  the saved method, when media could not be paused, and on export. At most one series per 15 s, except the
  call-end, gear-R and export ones. Audio log lines are read every minute as well, only new ones kept.
- **Export:** `bydmate_audio_monitor_<yyyyMMdd_HHmmss>.zip` in Downloads, written to a temporary file and
  renamed, never overwriting. Holds the segments, the dumps, and a header: app version, Android and firmware
  build, output channel, saved methods, media handling, assistant volume, speaker detection setting, voice
  mode marker and last answer, last output check report.
- **Privacy:** no recognised or spoken text, no contact names, numbers, message content, locations, keys or
  audio. App package names are allowed. Digit runs that can be phone numbers are masked in system dumps and
  log lines.

## Part C: helper reads

Extends TX 79 (`TX_READ_AUDIO_DIAG`) with fixed, bounded, read-only parts: full `dumpsys audio` (mode owner,
focus stack, communication route, volume history), `dumpsys media.audio_policy`, `dumpsys
media.audio_flinger`, and the recent audio log lines (audio service, policy, flinger, HAL, MCU volume, voice
mode; no telephony or Bluetooth profile tags). No caller-supplied command text. Each reply stays well under
the binder limit. Client side: `suspend fun readAudioSystemDump(part: AudioDumpPart): String?` on
`HelperClient`, null when the daemon is unreachable or too old. The output check keeps working unchanged.

Files: `helper/AudioDiag.kt`, `helper/HelperBinderProtocol.kt`, `data/vehicle/HelperClient.kt`.

## Part D: settings

Settings → Assistant → the "Additional" page (`SUBPAGE_ASSISTANT_MORE`), next to the session transcripts: a
toggle "Audio and voice monitoring" (off by default) with a description that says what is and is not recorded
and that it stays on until switched off, and beneath it a "Save logs" button that writes the zip to Downloads
and shows the path, "nothing recorded yet", or the failure. The button also works after switching off. Own
ViewModel and composable file, RU + EN strings, search index entry.

## Part E: events from existing code (after A and B)

- `AudioCapture`: every STREAM_MUSIC write (reason, from, to, accepted), hold and duck begin/end, adopted
  driver changes, focus requests; microphone opened (source, pair or single, why the pair was refused) and closed.
- `AssistantMediaCoordinator`: every reconcile snapshot, resume held back by a call.
- `MediaSessionPauser`: result and reason of every pause and resume, with all sessions and their states.
- `AutoVoiceDuck`: every daemon call with its answer and duration, level taken and given back.
- `SherpaTtsEngine`: track opened (saved method, method in use and why they differ, candidate, granted stream
  and usage, fallback, routed device); at the end of each utterance frames written against frames played,
  underruns and routed device, so a track that plays into nothing shows.
- `CommunicationSpeechMode`: engaged, refused (why), released. `MethodBeeper`/`VoiceEarcon`: route of each beep.
- `AndroidCallStatePort`: every change with what link, telecom and audio mode each said.
- `VoiceController`: session start and stop with reason, phrase outcome codes and lengths, playback edges.
- Speaker detection: session start (two microphones or one, setting); per phrase the full reading, balance,
  thresholds, owner, decision and why, duration; claim taken, dismissed, ended; what the filters learned; and
  per 100 ms frame while speech is heard the raw evidence (both energies, the cross products per lag, the
  noise estimate), so a decision can be recalculated with other constants.

## Done when

- No path lowers media while the action is PAUSE; the call rules A3/A4 hold; tests cover them.
- The monitor survives restarts, stays within its size limits, exports, and costs nothing when off.
- detekt and lint show no new findings; the affected suites pass.
- versionCode 549, versionName 5.0.0-fork.12 (the helper only restarts on a new versionCode).
