---
description: Repo-wide code patterns and conventions a new contributor must follow.
keywords: [viewmodel, stateflow, detekt, toast]
status: Current
related: [ARCHITECTURE.md, TESTING.md]
---
# Patterns

Sampled from current source; each pattern cites where it is demonstrated.

- **PAT-001 Screens are stateless; ViewModels own state.** `@HiltViewModel` + `@Inject` constructor, `MutableStateFlow`/`StateFlow` (`_uiState`/`uiState`), consumed via `collectAsStateWithLifecycle()` with a `hiltViewModel()` default parameter. Navigation is navigation-compose inside `app/.../ui/navigation/AppNavigation.kt`. Example: `app/.../ui/trips/TripsViewModel.kt`.
- **PAT-002 Room owns threading; scopes match lifetimes.** UI work uses `viewModelScope` collecting DAO flows (`combine`, `flatMapLatest`). Long-lived background loops must NOT hang off `viewModelScope` — `diagnostics/LogRecorder.kt` owns an app-scoped `CoroutineScope(SupervisorJob() + Dispatchers.IO)` because the owning `SettingsViewModel` dies when the window closes. The only injectable dispatcher is `@Named("io")` (`di/CoroutineDispatcherModule.kt`).
- **PAT-003 Errors are per-domain sealed types surfaced via Toast.** No global `AppError`: each subsystem declares its own sealed result (`VehicleWriteError : RuntimeException` in `data/vehicle/VehicleWriteError.kt`, plus `AgentResult`, `SendResult`, `ParseResult`). Boundaries `try/catch` with graceful fallback (`util/CrashLog.kt`). The user-visible channel is `Toast.makeText` — there is no Snackbar infrastructure; new screens use Toast + string resources.
- **PAT-004 Plain `android.util.Log`; no Timber.** Persistent diagnostics are user-triggered: `LogRecorder` singleton (logcat capture from Settings), `CrashLog` (last 5 crashes in SharedPreferences, survives logcat rollover), `Trace`/`TraceArea` for in-app tracing. See `diagnostics/`.
- **PAT-005 Russian `values/` is the source of truth; English is mandatory.** Locales: default (ru), `values-en`, plus partial `be/pl/es/pt/zh`. Per-app language via `AppCompatDelegate.setApplicationLocales` + `LocalePreferences` (`util/AppLanguage.kt`), applied without `recreate()`; new strings need ru + en minimum.
- **PAT-006 Detekt is defaults plus a small overlay.** `config/detekt/detekt.yml`: complexity rules ignore `@Composable`; `MagicNumber`, `MaxLineLength`, `ReturnCount` are off (fid/protocol noise); `FunctionNaming` ignores `@Composable` (PascalCase screens). Findings frozen in `config/detekt/baseline.xml` — only new findings fail.
- **PAT-007 Tests mirror source with behavioral names.** `app/src/test/kotlin/com/bydmate/app/...` mirrors main; `*Test` suffix; backtick test names stating behavior (example: `util/AppStringsTest.kt`). Coroutine tests use `StandardTestDispatcher` + `runTest` + `setMain`/`resetMain`; Android-dependent tests use Robolectric `@Config(sdk = [29])`.
