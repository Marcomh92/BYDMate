---
description: Layer responsibilities, entry points, and data flow of the BYDMate Android app.
keywords: [dilink, foreground-service]
status: Current
related: [DESIGN_PRINCIPLES.md, TESTING.md, MASTER.md, features/SPLIT_SCREEN.md]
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
| `agent/` | LLM voice-agent loop: orchestration, tool set, charger/weather/search clients |
| `camera/` | Head-unit camera probes (reflective `PathClassLoader`) and blind-spot overlay |
| `cluster/` | Instrument-cluster projection and steering-key capture |
| `data/` | Persistence + vehicle access: `local/` (Room), `repository/`, `vehicle/`, `nativestack/`, `automation/` |
| `di/` | Hilt modules; `AppModule.kt` wires Room (v25, 24 migrations), DAOs, `VehicleApi` |
| `diagnostics/` | Crash/trace/log pipeline: `Trace`, `TraceJournal`, `LogRecorder`, `CrashLog` |
| `domain/` | Pure logic: tracker, range/consumption calculators, cost, trips, battery |
| `helper/` | Privileged-daemon side: daemon, binder receiver/holder, shell exec |
| `hud/` | HUD push: controller, SOME/IP bridge, Amap/CAN channels |
| `keypage/` | LAN key-intake web server (raw sockets) for phone-to-car key transfer |
| `media/` | Notification/media bridging: media-session listener, navi-notification parsers, cluster music sync |
| `navdata/` | Single guidance truth (`NavGuidanceHub`), fed by a11y + notification listener, consumed by HUD and agent |
| `platform/` | Head-unit version switch (`LegacyHeadUnit`: Android ≤ 29, DiLink 3/4) |
| `service/` | Background engine: `TrackingService`, `BootReceiver`, workers, telemetry senders, update checker |
| `split/` | Split-screen sessions: `SplitSessionManager` state machine (`Idle`/`Active`/`Dormant`, single user gesture `toggleByUser`), overlay controller (pill + restore affordance), stage activity. Full contract in `docs/features/SPLIT_SCREEN.md` |
| `ui/` | Compose screens per feature (`dashboard/`, `trips/`, `charges/`, `settings/`, `setup/` …), `navigation/`, `widget/` |
| `util/` | Small helpers: locale, strings, GCJ-02 coords, crash log, autostart screen |
| `voice/` | Offline voice stack (controller, continuous ASR, NLU, Sherpa/GigaAM TTS/ASR) plus `voice/online/` cloud fallback |

## Data layer

- Room database `data/local/database/AppDatabase.kt` (v25, 16 entities: trips, charges, rules, places, tariffs, …). Schemas are versioned in `app/schemas/` and exposed to tests via `assets.srcDirs` (see `docs/TESTING.md`).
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
