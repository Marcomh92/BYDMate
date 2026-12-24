---
description: Layer responsibilities, entry points, and data flow of the BYDMate Android app.
keywords: [dilink, foreground-service]
status: Current
related: [DESIGN_PRINCIPLES.md, TESTING.md, MASTER.md, features/SPLIT_SCREEN.md, features/ASSISTANT.md, features/TTS.md, 011-assistant-session-continuity.md, 014-pending-surface-two-step-calling.md, 016-assistant-v2-harness.md, 017-opencode-go-and-chirp-tts.md, 018-google-maps-multistop-and-business-phones.md, 019-single-request-online-tts.md, 020-stt-model-selection-and-routing.md, 021-phone-link.md, 022-assistant-v3-harness.md, 023-proposals-and-reminders.md]
---
# Architecture

Single-module Android app (`:app`) plus `:bydauto-stubs` (BYD framework stubs, compile-only). Kotlin 2.1, Compose Material3, Room, Hilt, WorkManager. Min/target/compile SDKs and ABI choices live in `app/build.gradle.kts`.

## Entry points

| Component | File | When it runs |
|---|---|---|
| `BYDMateApp` (`@HiltAndroidApp`) | `app/src/main/kotlin/com/bydmate/app/BYDMateApp.kt` | Process start: migrations, locale, osmdroid init, `DataThinningWorker` schedule, widget/split observers |
| `BootReceiver` | `.../app/service/BootReceiver.kt` | Boot / quickboot / package-replaced / `USER_PRESENT` / `RECOVER_START`: enqueues `ServiceStartWorker`, direct-start fallback |
| `ServiceStartWorker` | `.../app/service/ServiceStartWorker.kt` | WorkManager; gated start (screen / cold-boot / quickboot) then `startForegroundService` |
| `TrackingService` (`@AndroidEntryPoint`, foreground `location`) | `.../app/service/TrackingService.kt` | Always-on engine: GPS, pars loop, automation, voice, telemetry. Live vehicle state is exposed via its `lastSample` / `isRunning` statics |
| `MainActivity` (`@AndroidEntryPoint`) | `app/src/main/kotlin/com/bydmate/app/MainActivity.kt` | UI launch: permissions, Compose `AppNavigation`, starts `TrackingService` |
| System-bound services/receivers | manifest `application` block | `SteeringWheelKeyService` (a11y keys), `MediaSessionListenerService` (notification listener), `HelperBinderReceiver` (helper-binder delivery), `FidRecorderReceiver` (fid-record debug) |

`ForegroundActivityCounter.kt` is a helper (foreground/background edges for widget + split pill), not an entry point.

## Packages

| Package | Responsibility |
|---|---|
| `assistant/` | Assistant v3 harness (ADR-016, ADR-022/023): `AssistantEngine`/`TurnRunner` over a typed 33-tool framework (`tools/`, DI multibinding in `di/AssistantToolsModule.kt`), capabilities over ports (`ports/`, implemented in `services/` and `capabilities/{calendar,reminders,messages,phone,session}`), entities/refs (`entities/`, kinds `p/c/a/w/e/r/t`), sensitive-action gate + proposals/`confirm` + memory guard (`safety/`), SYSTEM turns + initiative engine (`initiative/`), car signals (`signals/`: `CarSignalsFeed`, `IgnitionSource`, call/audio ports), memory v3 (`memory/`), the Stage speech/screen timeline (`stage/`) rendering native cards in the single non-focus-stealing `ui/assistant` card window and notification strips in `ui/assistant/strip/`, and the LLM wire policy (`llm/`: per-protocol codecs selected by `LlmWireCodecs`, provider extras, strip-on-commit, `RecordingLlmClient`) for the four connection slots including OpenCode Go with native per-model protocol routing (ADR-017); debug session transcripts (`core/SessionTranscript*`: redacted 10-chain ring in `filesDir/session_transcripts.json` with JSON export, `ui/debug/SessionTranscriptsScreen.kt`); card images via opaque in-memory refs (`cards/ImageRefStore.kt`; raw URLs never reach the model, fetch/decode in `ui/assistant/CardImage.kt`); draggable listening overlay and cards clamped to the safe area (`ui/overlay/OverlayClamp.kt`, pill position persisted in `core/AssistantSettings.kt`, NOT model-facing). Google Maps is the default navigator, honored through `services/RouteStarter.kt` for every route start (offline slot routing applies the same Google-only house-number text-routing precision rule as `DestinationResolver`; tracked/leg anchors commit only at HOUSE/STREET precision via `services/RouteAnchorPrecision.kt`); route destination resolution is shared by `route_status` and `<context route>` (`services/RouteDestinationResolution.kt`, unknown destinations omitted per INV-308); `RouteStarter` also owns the Google Maps multi-stop strategies (`legs`/`native` behind `google_multistop_mode`, `services/GoogleRoutePlan.kt` + `RouteLegAdvancer.kt`, native Start press via `media/GoogleMapsStartButton.kt`); every plan mutation runs under the shared `services/RoutePlanLock.kt` mutex (re-read under lock; DI singleton), passed native stops are dropped by `services/NativeStopProgress.kt`, contacts prewarming is gated by `services/ContactsPrewarmGate.kt`, and the tracked route plan persists app-privately (`agent/nav/RoutePlanPersistence.kt`). The v1 `agent/` package retains only survivor helpers (`LlmProviderExtras.kt`, `contacts/`, `place/`, `poi/`, `nav/NavigationStateStore.kt`); the old LLM orchestration, cards, choice and contributor code — including the unused v1 agent backend and `di/AgentModule.kt` — is deleted (Phase C direct-replacement cleanup). Full contract in `docs/features/ASSISTANT.md` |
| `camera/` | Head-unit camera probes (reflective `PathClassLoader`) and blind-spot overlay |
| `cluster/` | Instrument-cluster projection and steering-key capture |
| `data/` | Persistence + vehicle access: `local/` (Room), `repository/`, `vehicle/`, `nativestack/`, `automation/` (incl. shared reminder detectors in `automation/triggers/`), `reminders/` (`ReminderEngine`, repository, recurrence, time index — car/place reminders, Room v26) |
| `di/` | Hilt modules; `AppModule.kt` wires Room (v26, 25 migrations), DAOs, `VehicleApi`; `PhoneLinkModule.kt` wires the link |
| `phonelink/` | Phone link car role (ADR-021, `docs/LINK_PROTOCOL.md`): `protocol/` (no Android imports — framing, strict JSON, P-256/HKDF/AES-GCM, CarPairing/CarHandshake/CarSession, codecs) and connection layer (`LinkConnectionManager`, `BtChannelArbiter` serializing PBAP and link setup, `LinkKeyStore` in `phonelink_secure`, persisted `LinkState`/`LinkCapabilities`, pairing UI). Full contract in `docs/features/PHONE_LINK.md` |
| `diagnostics/` | Crash/trace/log pipeline: `Trace`, `TraceJournal`, `LogRecorder`, `CrashLog` |
| `domain/` | Pure logic: tracker, range/consumption calculators, cost, trips, battery |
| `helper/` | Privileged-daemon side: daemon, binder receiver/holder, shell exec |
| `hud/` | HUD push: controller, SOME/IP bridge, Amap/CAN channels |
| `keypage/` | LAN key-intake web server (raw sockets) for phone-to-car key transfer |
| `media/` | Notification/media bridging: media-session listener, navi-notification parsers, cluster music sync, accessibility Start-button finders (`NaviGoButton.kt`, `GoogleMapsStartButton.kt`), and the opt-in Google-Maps-only navigator text capture hook (`NavigatorTextCaptureHook.kt`, feeds the in-memory ring in `navdata/`; off by default, local diagnostic dump only) |
| `navdata/` | Single guidance truth (`NavGuidanceHub`), fed by a11y + notification listener, consumed by HUD and agent. Google Maps is parsed from a11y text (`GoogleMapsA11yExtractor`, `GUIDANCE_SOURCES` in `NavPackages.kt`) for maneuver guidance and separately for route facts (`NavRouteFacts`), and from Google Maps media-lane notifications (`media/GoogleMapsNotificationParser.kt`) for route facts only; the hub keeps Yandex/Google family isolation, route facts expire after 90 s (`ROUTE_FACTS_TIMEOUT_MS`), and tracked-route freshness remains 4 h (`NavigationStateStore.MAX_ROUTE_AGE_MS`). Route-fact language words are table-driven per language (`NavLanguageWords.kt`: EN/RU/NL; NL candidates unverified until a real capture validates them); `NavigatorTextCapture.kt` is the bounded (≤200, 15-minute auto-off) in-memory opt-in capture ring (exact per-source dedup; first 10 entries per source pinned, full ring evicts oldest unpinned a11y-panel entry, then oldest unpinned, then oldest overall only when all pinned), and guidance confirmation evidence accepts hub-a11y activity or notification-only route facts via `NavGuidanceEvidence.kt` |
| `platform/` | Head-unit version switch (`LegacyHeadUnit`: Android ≤ 29, DiLink 3/4) |
| `service/` | Background engine: `TrackingService`, `BootReceiver`, workers, telemetry senders, update checker |
| `split/` | Split-screen sessions: `SplitSessionManager` state machine (`Idle`/`Active`/`Dormant`, single user gesture `toggleByUser`), overlay controller (pill + restore affordance), stage activity, popup-menu builders in `split/SplitPillMenu.kt` (extracted from `SplitPillView.kt` so the file stays under the detekt file-level `TooManyFunctions` signature). Full contract in `docs/features/SPLIT_SCREEN.md` |
| `ui/` | Compose screens per feature (`dashboard/`, `trips/`, `charges/`, `settings/`, `setup/` …), `navigation/` (adaptive rail at `VERTICAL_RAIL_MIN_WIDTH_DP = 720`, Settings graph over `SettingsSection`/`SettingsDestination`), `widget/`, `theme/` (`BydColors`/`BydTheme.colors`, `BYDMateTheme`, `BYDMateOverlayTheme`, Day/Night switching via `ThemeModeController`) |
| `util/` | Small helpers: locale, strings, GCJ-02 coords, crash log, autostart screen |
| `voice/` | Offline speech stack (controller, continuous ASR, NLU, Sherpa TTS/ASR) plus `voice/online/` cloud streaming: single-request router with unheard/heard failure policy (`TtsRouter`, `PcmChunkQueue`; ADR-019 — no clause splitting, no resume), catalog-driven providers (Gemini Google-direct/OpenRouter, Chirp 3: HD over Cloud Text-to-Speech REST, Seed, MiniMax, ElevenLabs in `OnlineProviderCatalog`) plus on-device TTFA stats (`TtsLatencyStats`, ADR-017); assistant output/media policy: `VoiceAudioPrefs`, `AssistantMediaCoordinator`, `MediaSessionPauser` (contracts in `docs/features/TTS.md`, `docs/features/ASSISTANT.md`). Speech recognition resolves through one pure resolver and per-language offline/online catalogs (`SttRouteResolver` in `voice/SttRoute.kt`, `voice/AsrModelSpec.kt`, `voice/online/SttProviderCatalog.kt`; ADR-020), with a configurable VAD silence endpoint and live pseudo-streaming partials for local CTC models (`voice/LivePartialDecoder.kt`) |

## Data layer

- Room database `data/local/database/AppDatabase.kt` (v26, 17 entities: trips, charges, rules, places, tariffs, reminders (`ReminderEntity`/`ReminderDao`, migration 25→26)…). Schemas are versioned in `app/schemas/` and exposed to tests via `assets.srcDirs` (see `docs/TESTING.md`). Link content (messages, calendar details, call logs) is never persisted to Room (AV-16); car reminders are the driver's own backed-up data.
- Phone link data flow: capabilities (`assistant/capabilities/**`, `assistant/services/`) → ports → `phonelink/` → RFCOMM to the paired phone; `assistant/**` never imports `phonelink/protocol` internals (guarded by `AssistantArchitectureTest`). Session-start tool/System[0] availability comes from persisted `LinkCapabilities` + settings + permissions (AV-22).
- Repositories in `data/repository/` (`TripRepository`, `ChargeRepository`, `SettingsRepository`, …). Screens observe repository/DAO flows; live vehicle readings come from `TrackingService` statics, not from the database.

## Dependency injection

- Hilt owns app-scoped wiring: `@HiltAndroidApp` on `BYDMateApp`, `@AndroidEntryPoint` on `MainActivity`, `TrackingService`, `SplitStageActivity`, `@Module @InstallIn(SingletonComponent)` in `di/`.
- Manual singletons exist alongside Hilt (`HelperBinderHolder` object, `ClusterProjectionManager` statics, `TrackingService` companion state). New code follows Hilt unless it must survive outside the Hilt lifecycle.

## Car bridge

- Reads: `ParsReader` / `NativeParsReader` + `FidCatalogManager` (`data/nativestack/`); `HelperClient` (`data/vehicle/`, raw Binder parcels via `helper/`).
- Writes: `VehicleApiImpl` (allow-list-gated; see `docs/DESIGN_PRINCIPLES.md` DPP-002).
- Bootstrap/ADB: `HelperBootstrap`, `AdbOnDeviceClient` / `AutoserviceClient`; daemon side in `helper/`; firmware compat in `platform/LegacyHeadUnit.kt`.

## Data flow

Car FIDs → `NativeParsReader` / `FidCatalogManager` → shared adaptive loop → `TrackingService` (poll loop, `lastSample`) → `TripRecorder` / repositories → Room (`bydmate.db`) → Compose screens via repository flows. Writes travel the reverse path (`VehicleApi` → `HelperClient`/ADB → helper daemon), gated by DPP-002/DPP-003.

## Navigation

- Adaptive layout: a left rail replaces the bottom bar at or above `VERTICAL_RAIL_MIN_WIDTH_DP = 720` (`ui/navigation/NavigationHandoff.kt`).
- Settings is organised into seven visible sections (`SettingsSection` in `ui/settings/SettingsSearchIndex.kt`: Status & Monitor, Appearance, Car & Tariffs, Assistant, Screens & Widget, Data & Services, Help & About; hidden `SMART_HOME` excluded from search) with instant search over `SettingsSearchIndex.entries` (`SettingsDestination(section, subpageId)` addresses subpages; split lives at `SCREENS_WIDGET` → `SUBPAGE_SPLIT`). The fork adds one extra nav route, `split_switcher` (`AppNavigation.kt`), and threads its callback `SettingsScreen` → `SettingsDetailCard` → `ScreensWidgetSection` → `SplitSection` (`ScreensWidgetSection` deliberately declares no default for that parameter, so the chain is compile-enforced).

## Theme system

- Single source of truth: `BydColors` / `BydTheme.colors` (`ui/theme/Color.kt`, `ui/theme/Theme.kt`); `BYDMateTheme` for in-app content, `BYDMateOverlayTheme` for standalone `ComposeView` system overlays (widget, voice pill/dialog, banner, split pill/picker, automation confirm overlay). Overlay windows must use `BYDMateOverlayTheme` — `LocalBydColors` falls back to a static dark palette, so an unwrapped overlay compiles but silently ignores appearance modes. Day/Night switching is owned by `ThemeModeController` (`AUTO` / Light / Dark) with `DayNightResolver` signals. Legacy top-level colour vals are gone — replaced by fields on `BydColors` (the merge notes name `TextPrimary`, `TextSecondary`, `TextMuted`, `AccentGreen`, `CardSurfaceElevated`, `NavyDark`, `NavyDeep`; the authoritative list is `LEGACY_COLOR_NAMES` in `ThemeColorGuardTest.kt`). Chip-label `onAccent` is numerically identical to the old `NavyDark` in the dark palette. Guarded by `ThemeColorGuardTest` and `CodexR1Batch2ThemeAndBgTest` (see `docs/TESTING.md`); `split/SplitPillView.kt` is allowlisted there for physical white/black only.

## Build-time in-app docs

- `buildSrc` (`docs/InAppDocsGenerator.kt`, `GenerateInAppDocsTask.kt`) turns the root Markdown into `assets/docs/guide_{ru,en}.json` and `changelog_{ru,en}.json` (four files, shipped inside the APK) with anchor validation on every variant — a broken internal anchor fails the build. Its own tests run under `:buildSrc:test`, never under `:app:testDebugUnitTest` (see `docs/TESTING.md`).
