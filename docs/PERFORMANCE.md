---
description: Performance-relevant build choices, known costs, and telemetry cadences.
keywords: [apk-size, arm64, telemetry-cadence]
status: Current
related: [ARCHITECTURE.md, 020-stt-model-selection-and-routing.md, 022-assistant-v3-harness.md]
---
# Performance

There are no enforced performance budgets (kover is report-only; no size or timing gate). The numbers below are known costs to preserve, not limits to test against.

- **PER-001 One ABI: `arm64-v8a` only.** DiLink head units are arm64-only; a single ABI keeps the sherpa-onnx native libs small (`app/build.gradle.kts`).
- **PER-002 Release is minified but not resource-shrunk.** `isMinifyEnabled = true`, `isShrinkResources = false` (`app/build.gradle.kts`). Reference point: v4.7.1 release APK is 41,091,376 bytes (`docs/FORK_SYNC.md` §4); that reference predates the v5.0.0 merge, which added four generated docs assets to the APK. Growth far beyond that deserves a look at bundled assets.
- **PER-003 Offline voice models are large downloads, fetched once.** GigaAM v4 153 MB (Russian + English offline recognition), 2 MB speech detector (other languages), Canary 180M 147 MB on Spanish selection, Parakeet TDT 0.6B v3 int8 466 MiB archive (~671 MB extracted, 1.4 GB free-space check; RU/EN/ES/PL/RO/UK/DE/NL), Whisper large-v3-turbo int8 538 MiB archive (~1,036 MB extracted, 1.93 GB free-space check; Dutch accuracy tier), Whisper tiny 111 MB (legacy Dutch stopgap for existing installs only). Specs, sha pins and free-space checks live in `voice/AsrModelSpec.kt`. Offline TTS: Russian standard voices 18–21 MB, Mark/Sofia share one 145 MB download; Dutch adds Pim/Nathalie/Alex/Ronnie at 21 MB each plus Flemish Rdh at 67 MB. Download over Wi-Fi; never bundle into the APK (the TTS runtime itself ships as a local AAR, `app/libs/sherpa-onnx-*.aar`, strictly ≥ 1.13.3).
- **PER-004 Telemetry and retention cadences are fixed by design.** Webhook/ABRP telemetry: every 1 s driving, 8 s charging, 30 s parked. Route points are kept in full for 30 days, then thinned to one point per 5 s (`README.md`, trip details). Trip-list medians ignore trips under 5 km. A periodic `DataThinningWorker` (scheduled in `BYDMateApp.kt`) enforces retention.
- **PER-005 Test-suite speed is a CI constraint, not an app metric.** The unit suite (11,334 tests in the 2026-12-18 Windows full run) needs the 2g worker heap and is PR-only in CI (see `docs/TESTING.md`); keep new tests JVM-local where possible instead of adding device-dependent ones.
- **PER-006 Reminder/initiative tick budget.** Reminder evaluation (`data/reminders/ReminderEngine.kt`, shared detectors in `data/automation/triggers/`) plus initiative evaluation (`assistant/initiative/`) must add less than 2 ms per `TrackingService` tick at p95 (Assistant v3 SC-19 design budget). Detectors scan only pending reminders and cheap signal edges — no GPS recomputation, no I/O on the tick path; a detector that needs history keeps bounded in-memory state. Rationale: the tick also owns GPS, the pars loop and telemetry; proactive features are off by default and must stay invisible when disabled.
