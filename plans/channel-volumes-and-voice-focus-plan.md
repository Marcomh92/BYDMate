# Channel volumes page and voice channel with audio focus (5.0.0-fork.13)

Follows `plans/audio-monitoring-and-pause-fallback-plan.md`. Work on top of the uncommitted fork.12 changes: never revert, stash or reset them.

## Evidence (export `bydmate_audio_monitor_20261231_141500`, BYD D50F_LC, Android 13)

- The output check sets media to 0 on purpose. All six methods played to the end and none was audible until the driver turned the knob.
- AudioFlinger showed every played stream at 0 dB, stream 17 included (level 19 of 24). The volume is applied in the external amplifier.
- The amplifier (`AudioPolicyClient setMCUVolume`) only got levels of streams 2, 3 and 12. The policy manager reported `mActiveStream 12` (FM) throughout.
- The only audio focus holder was the car's DAB service, with content type FM, which is stream 12. The active stream therefore probably follows the focus holder. NOT PROVEN.
- The firmware voice mode is unsupported on this car (`no setAutoVoiceActiveState`).
- No output method was saved. Answering "None" in the check removes the saved one.
- Gear stayed 1 (P) for the whole recording, so nothing is known about the parking beeps.
- Streams 0..17 on this car: 0 call, 1 system, 2 ring, 3 media, 4 alarm, 5 notification, 6 Bluetooth call, 7 enforced system, 8 DTMF, 9 TTS, 10 accessibility, 11 assistant, 12 FM, 13 AUX, 14 Bluetooth music, 15 navigation, 16 mute, 17 voice (BTTS, min 5). 2, 8, 10, 11 and 12 follow media.
- About 3,850 of 13,900 collected log lines are `getStreamVolume` lines caused by our own sampling; the collected log has gaps of 7 to 13 s.

## Task A: output methods that take audio focus as their own channel

Goal: let the output check try whether taking focus with the channel's own attributes gives speech its own volume, and use it for all speech and beeps when the driver picks it.

1. `AssistantOutputMethod`: new flag `usesFocus` and two methods: `focus_stream_17` (VOICE, stream 17, right after `STREAM_17`) and `focus_stream_15` (NAVIGATION, stream 15, right after `STREAM_15`). Existing pref values stay; the voice mode method stays last of its route.
2. A small class next to `CommunicationSpeechMode`, one shared instance for speech, beeps and the check. It holds `AUDIOFOCUS_GAIN_TRANSIENT` through an `AudioFocusRequest` built with the same attributes as the method's track, from before the first frame until the last registered sound ended plus a short tail that bridges clause gaps of one reply. Never requested while a call rings or runs; given back when a call starts. A refusal is not fatal: speech plays anyway. A change of method releases the old focus.
3. Used by the speech engines (normal and the check's) and `MethodBeeper`, in the places where communication mode is taken today. Methods without the flag behave exactly as before.
4. The check stops and releases between methods, so a focus never overlaps the next one. Its report gets the focus result per method. `AudioMonitor` events for request (result, stream), loss and release.
5. Our own focus must not make the assistant stop its own speech, and must not make `AssistantMediaCoordinator` resume, re-pause or change volumes. Its media policy stays as it is.
6. Texts (`values` Russian and `values-en`, same style as the neighbours): labels for both methods; the check's intro also says not to touch the volume knob; when the driver answers "None", a hint says that no method has its own volume on this car and that the assistant then uses the media volume.
7. Helper log collection (`AudioDiagText`/`AudioDiag`): drop our own polling lines (`getStreamVolume, streamType is`, `isSpeakerphoneOn()`, `isBluetoothScoOn()`) before the size cut. Lines with `setMCUVolume`, `setStreamVolumeIndex() stream` or `mActiveStream` must be kept.

## Task B: channel volumes in Settings

Goal: a tucked-away place that shows the level of every audio channel of the car and lets the driver change it.

1. Row "Channel volumes" directly after the monitoring rows (Settings, Assistant, Additional) with a button that opens a scrollable dialog like the output check's.
2. One entry per stream 0..20 with a maximum above 0: name, stream number, level of maximum, "muted" when muted, and minus/plus buttons (at least 48 dp). Names as in the evidence list; an unknown stream is "Channel N". On Android 10 units (`LegacyHeadUnit.isAndroid10`) stream 14 is navigation; other custom streams (12 and up) are "Channel N" there.
3. Levels refresh about once a second while the dialog is open and the app is visible; nothing is read otherwise.
4. A change writes one step within the stream's minimum and maximum through `AudioManager.setStreamVolume` without the system volume panel, then reads the level back. When the car refused or changed it differently, the entry says so. Stream 16 (mute) is shown but cannot be changed. No exception may reach the screen.
5. Changing never happens by itself: only a button press writes. Nothing is stored and nothing is restored later.
6. Each press reports an `AudioMonitor` event with stream, from, requested, result.
7. A short hint: several channels move together with media on some cars, and a level may only be heard while that channel plays.
8. Settings search entry; texts in new files `strings_channel_volumes.xml` (`values` Russian, `values-en`).
9. Reading and writing behind a small interface so the ViewModel is testable on the JVM.

## Task C (after A and B)

Version 550 / `5.0.0-fork.13`, tests, detekt, lint (separate from the tests), signed release APK.
