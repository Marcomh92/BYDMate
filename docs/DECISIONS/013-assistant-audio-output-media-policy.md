---
description: Why assistant speech gets its own output route/gain and why media handling is a per-phase DUCK/MUTE/PAUSE policy.
keywords: [assistant-volume, media-policy, pause, duck, output-route]
status: Accepted
related: [010-dutch-assistant-language.md, 012-online-tts-live-streaming.md, ../features/TTS.md, ../features/ASSISTANT.md]
---
# ADR-013 Assistant audio output route and media policy

Status: Accepted

## Context

Assistant speech shared the media channel and the system volume, competing with music. Users needed an independent configurable output channel/gain and separate configurable media behaviour while the assistant listens vs speaks — without breaking audio-focus safety, firmware duck coordination, or fail-closed defaults.

## Decision

1. **Separate output route + gain over the `voice` prefs file (no Room change).** `assistant_volume` (0..100, default 100) and `assistant_output_route` (`auto|voice|nav|notifications`, default `auto`) live in SharedPreferences `"voice"` (ADR-010/012). `SherpaTtsEngine` resolves ordered `AudioTrack` candidates — AUTO keeps the BYD voice stream 17 (non-legacy) / navigation stream 14 (Android 10 build) primary plus the accessibility fallback; explicit routes prepend their candidate and append the AUTO chain deduped. Gain applies once per track via `AudioTrack.setVolume`; `VoiceEarcon` scales its tone volume by the same gain and picks the earcon stream from the route. Volume/route commits call `ttsEngine.reload()`.
2. **Per-phase media policy: DUCK/MUTE/PAUSE for listening and speaking separately.** `AssistantMediaCoordinator` (app-scoped singleton) derives LISTEN = session active, SPEAK = `ttsEngine.speaking` with ~400 ms release grace; prefs `media_on_listen` / `media_on_speak` (default `duck`). DUCK lowers media to index 1, MUTE to index 0 — both through the existing hardened `AudioCapture` duck stack. PAUSE pauses the `KnobPlayPause.pickTarget` PLAYING session and resumes only the exact remembered session/token, degrading to DUCK on failure. No pause state is persisted.
3. **Firmware `AutoVoiceDuck` stays orthogonal.** It is activated as before; while its lease is active the coordinator skips volume actions but PAUSE still applies. Entering a session while the lease may apply defers volume until the lease settles; leaving PAUSE settles volume before resume.
4. **Fail closed everywhere.** Unknown pref values fall back to AUTO/DUCK; gain is clamped with non-finite values sanitized; volume adjustments never raise media above the saved restore level.

## Consequences

- Assistant speech has its own channel and independent volume; users configure output, gain, and listen/speak media behaviour in the Assistant Voice settings page (RU+EN strings, search-indexed).
- Pause/resume is best-effort against a live media session; the narrow stale-paused race is tracked as `known_issues/BUG-007-assistant-media-pause-resume-race.md`.
- No new car commands, no per-model gates (capability-based AUTO per DPP-005), no Room/BackupManager/SetupPreset/diagnostics-schema changes; frozen lint/detekt baselines untouched.

## Compliance

- No new write-to-car commands (DPP-002 untouched); capability detection, not model branches (DPP-005).
- RU+EN strings only, new strings carry `tools:ignore="MissingTranslation"`; the old `settings_voice_volume_hint` string is retained.
