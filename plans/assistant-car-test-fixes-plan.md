# Assistant in-car test fixes (contacts, stops, home, route destination, place phone, dialing)

Status: PLANNED · base `main` @ `f8e0ce2a` · owner: orchestrator · offline-implementable (no keys, no live calls);
live checks are an optional final step for the owner.

## Why

First in-car test of the v2 assistant (owner report, 2026-12-20; voice language Dutch, Google Maps navigator):

1. A contact lookup took a long time, and then the agent reported that the tool timed out.
2. "Add a stop" restarted Google Maps, and the agent said it had added the stop. The new route had only the new stop,
   and the old destination was gone. Starting fresh with a stop plus a final destination also gave a single-stop route.
3. "Navigate home" reported `Hosterd 38, Puiflijk`, but Maps guided to the centre of Puiflijk.
4. "Where are we driving?" during an active Maps route: destination unknown, while ETA and distance were known.
5. A business found through the Brave place provider "had no phone number", although Brave shows one.
6. (Added by owner during planning) Calls dial numbers rewritten to `+7…`.

## Verified causes (code trace, file:line at `f8e0ce2a`)

APP = `app/src/main/kotlin/com/bydmate/app/`.

- **C1 Contacts timeout: budget arithmetic plus a cold Bluetooth phonebook.**
  - `ContactDetailsTool` has an 8 s policy (`capabilities/contacts/ContactDetailsTool.kt:68`). `CallTool` uses 10 s
    for the same chain (`CallTool.kt:130`).
  - `CompositeContactsProvider.search` (`agent/contacts/CompositeContactsProvider.kt:47-78`) runs its layers
    serially, all under that one budget:
    - the Android provider, with no bound of its own;
    - the vendor phonebook, always awaited, even when the provider already matched (`:61`), bound 2.5 s (`:255`);
    - PBAP, only when nothing ranked, bound 10 s inside an 11 s wrapper (`:261`, `PbapContactsSource.kt:296-299`).
  - A cold PBAP fetch therefore always loses to the 8 s tool timeout. The model gets
    `{"status":"timeout"}` (`tools/ToolResult.kt:68-71`).
  - The cancelled PBAP fetch writes no cache (`PbapContactsSource.kt:121-126`), so the next lookup is cold again.
  - Nothing prewarms: an ACL connect only clears the cache (`:80-84`). A vendor read slower than 2.5 s is
    discarded every time and never warms its 60 s cache (`VendorContactsSource.kt:54-65`).
  - A layer timeout becomes an empty list (`CompositeContactsProvider.kt:106-118`), so a slow-but-present contact can
    surface as NOT_FOUND.
- **C2 Stops: `waypoints` combined with `dir_action=navigate` is not honored by the phone Maps app.**
  - Start and add-stop both build one universal URL, destination + `waypoints` + `dir_action=navigate`, with no
    origin (`agent/nav/GoogleMapsUris.kt:45-93`, `GoogleMapsNavigationProvider.kt:41-78`).
  - Google documents `waypoints` as "ignored where unsupported" and says not to depend on `waypoints` or
    `dir_action=navigate` on every product. No documented phone-app form starts multi-stop guidance without a tap.
    The AAOS docs say multi-destination trips open the route overview without auto-start. Field reports
    (ABRP 2022/2025) show Maps keeping a single stop.
  - The car showed exactly that: one stop kept in both cases.
  - `RouteStarter.addStop` reports `StopAdded` on any provider `Ok` (`assistant/services/RouteStarter.kt:522-523`)
    without verifying the result.
- **C3 Home: the routed point and the spoken label come from different fields, and match precision is never recorded.**
  - `DestinationResolver.slotDestination` (`capabilities/navigation/DestinationResolver.kt:188-199`) and
    `RouteStarter.slotDestination` (`RouteStarter.kt:267-277`) route by the slot's lat/lon whenever they are set.
    The address only feeds the label `Home · <address>`.
  - Slot coordinates can come from:
    - a single `GeocodeChain` candidate (`memory/SetPlaceTool.kt:172-174`);
    - the Settings memory dialog pick (`ui/settings/SettingsAssistantMemory.kt:689-742`);
    - a linked Places row, which overrides the slot on read (`memory/MemoryStore.kt:143-153`);
    - a live fix.
  - `GeocodeChain` never reads `subThoroughfare`/`thoroughfare`/`locality` or Places `types`
    (`services/GeocodeChain.kt:152-155, 301-311`). `approximate` is derived from the query text only (`:187`), so a
    house-number query matched at town level saves silently as exact.
  - The same weakness reaches the tracked-destination anchor (`RouteStarter.kt:566-616`), which drives the 80 m
    arrival gate.
- **C4 Route destination: only the assistant's own in-memory route ever knows it.**
  - `NavigationStateStore` (`agent/nav/NavigationStateStore.kt`) is a single in-memory field with no persistence, so
    a process restart loses it.
  - `NavRouteFacts.Facts.destination` is never set by the summary parser (`navdata/NavRouteFacts.kt:53, 134-143`).
    The a11y extractor copies that blank value (`navdata/GoogleMapsA11yExtractor.kt:176`).
  - The notification parser only reads an extra whose key contains "destination"
    (`media/GoogleMapsNotificationParser.kt:59-72`).
  - So a route started in Maps (or after a restart, or after a watcher end gate,
    `services/RouteStatusService.kt:297-351`) has ETA/distance but no destination.
  - `route_status` returns a raw `lat,lon` label for a coordinate-only route (`RouteStatusService.kt:207`), while the
    context reports "unknown destination" (`services/DeviceLiveContextProvider.kt:101-105`).
  - Both emit "unknown destination" as a value rather than omitting it, which is in tension with INV-308.
  - The Dutch route-fact units/arrival words are missing: hours/minutes are EN/RU only (`NavRouteFacts.kt:70-71`),
    "aankomst" is absent (`:91-92`), and `NavManeuverCodes.kt` has no NL arrival words.
  - There is no facility to capture raw Maps notification/a11y text (traces are text-free by design,
    `diagnostics/TraceSanitizer.kt`).
  - `add_stop` without a tracked route fails `NO_ACTIVE_ROUTE` even while Maps is guiding.
- **C5 Place phone: the Brave mapping matches the documented schema, but the number is hidden or lost downstream.**
  - `contact.telephone` (`agent/poi/BravePlacePoiClient.kt:207`) is the documented LocationResult path for
    `place_search`, `pois` and web `locations`.
  - The drop points are elsewhere:
    - The model only ever sees `has_phone` (`assistant/entities/ModelViews.kt:9, 40`), so it cannot say the number.
      The place card shows no number line (`assistant/cards/EntityCardFactory.kt:168`).
    - Only `results[]` is parsed (`BravePlacePoiClient.kt:191`). Brave can return address-like matches under
      `addresses[].pois` / `streets[].pois`.
    - There is no `/res/v1/local/pois?ids=` fallback when a `place_search` item lacks `contact`.
    - `place_details{ref}` on a summary always re-looks up the place. On a miss or a same-name ambiguity it returns a
      failure and discards the stored record and its phone (`capabilities/places/PlaceDetailsTool.kt:127-146`,
      `services/PlaceSearchService.kt:438-440`).
- **C6 `+7` dialing.**
  - `DialerService.preflight/dial` (`assistant/services/DialerService.kt:55, 65, 164-165`) hands the call starter
    `ContactNormalizer.normalizeNumber(raw)`.
  - That function turns every 10-digit number into `+7<digits>` (`agent/contacts/ContactNormalizer.kt:49-58`), so a
    Dutch `06-12345678` dials `+70612345678`, and `0031…` dials `+0031…`.
  - `DialerService` is the only dial path (`agent/call/AndroidCallStarter.kt:40`, `BydBtCallStarter.kt:39` receive
    the result).

## Decisions

### D1 Contacts lookup never ends in a framework timeout

- D1.1 `contact_details` uses `AssistantBudgets.TOOL_TIMEOUT_MS` (10 s), the same as `call`.
- D1.2 The contact search is deadline-aware.
  - The tool passes the port a deadline: its own budget minus a 1 s margin, or less when the executor granted less.
  - The provider and vendor layers run concurrently. The provider layer gets its own bound,
    `PRIMARY_TIMEOUT_MS = 3_000`.
  - PBAP is still consulted only when nothing ranked. It is awaited only until the deadline.
- D1.3 The vendor read and the PBAP fetch run as **app-scoped single-flight jobs** (PAT-002 app scope, `@Named("io")`).
  - A caller that times out or is cancelled stops waiting, but the fetch continues, fills the cache, and later
    callers join the same job.
  - Only an ACL change or a cache clear cancels the job.
  - The vendor success TTL rises to the PBAP TTL (5 min).
- D1.4 New typed outcome: the deadline passes while PBAP is still in flight and no other layer matched.
  - `contact_details` and by-name `call` return status `contacts_loading`.
  - English hint: "The phone's contacts are still loading over Bluetooth. Tell the driver and offer to try again in a
    few seconds. Do not say the contact does not exist."
  - Not retried by `ToolAttemptRunner`, because it is not `timeout`.
- D1.5 Prewarm (single-flight, no persistence, contacts stay in memory on the device). Triggers:
  - when an assistant voice session starts listening while a phone is connected and the caches are absent or
    expired;
  - `PBAP_PREWARM_DELAY_MS = 30_000` after an ACL connect, leaving the head unit's own phonebook sync room first.
  - `PbapContactsSource` must exist from app start so its ACL receiver is registered. Verify whether DI constructs it
    lazily (`di/AssistantPortsModule.kt:201-203`), and make it eager if so.
- D1.6 Diagnostics: one line per layer per lookup with duration in ms and hit count. No names, no numbers. Use the
  existing tags captured by `LogRecorder`.

### D2 Multi-stop routes on Google Maps: two strategies behind a setting (owner decision, 2026-12-20)

- D2.0 Setting `google_multistop_mode`: `legs` (default) | `native`.
  - Stored with the other assistant settings and read through `AssistantSettings`; blank or unknown means `legs`.
  - Shown under the navigator row in `ui/settings/SettingsAssistant.kt` (~868), only when Google Maps is the
    navigator. RU+EN strings (PAT-005).
  - Printed by `DiagnosticDumpWriter` (~348). Added to `SetupPreset` next to `SYSTEM_ROUTE_NAVIGATOR`.
  - Other navigators are unchanged.
- D2.1 **Invariant:** no code path ever sends `waypoints` together with `dir_action=navigate`.
  - A single destination without stops keeps today's documented auto-start form in both modes. It is verified in the
    car.
- D2.2 The tracked route becomes a **route plan** in `NavigationStateStore`:
  - the ordered remaining stops, each with label, routing text, and coordinates when known;
  - the final destination, in the same shape;
  - the target Maps is currently guiding to;
  - the strategy used;
  - `startedAtMs` (the existing field).

  `route_status` and `<context route>` report the final destination, the current target, and the remaining stops.
  When the current target is not the final destination, ETA and distance are marked `eta_scope: "next_stop"`.
- D2.3 `legs` mode:
  - Start with `via` [s1..sn] + destination: launch single-destination guidance to s1 and record the full plan.
    The result says Maps guides one stop at a time and the next leg starts automatically.
  - `add_stop` X:
    - When the plan still has stops, X is appended after them, before the final destination. There is no relaunch;
      the result has `relaunched:false`.
    - When Maps is already heading to the final destination, guidance relaunches to X; the plan becomes
      [X, final] and the result has `relaunched:true`.
  - Leg advance: a new `RouteLegAdvancer` (`assistant/services/`) is driven by the route watcher.
    - It fires on positive signals only: a Google arrival signal, or guidance removal, while the car is within
      `LEG_ARRIVAL_RADIUS_METERS = 300` of the target's coordinates, or the last route facts showed ≤ 300 m or
      ≤ 1 min remaining.
    - On firing, it launches the next leg through the same split-aware `RouteStarter` launch path, advances the plan,
      and queues the conversation event "arrived at <stop>, guiding to <next>" for the next turn. Proactive speech
      stays off.
    - Guidance that disappears far from the target (the driver cancelled) ends the plan, using the existing
      route-ended event.
  - Watcher gates on a non-final leg:
    - The "parked 5 min after driving" gate counts driving since the *current leg's* launch, so a charging stop
      cannot end the plan.
    - The 80 m arrival gate applies to the final destination only. Intermediate stops advance through
      `RouteLegAdvancer`.
- D2.4 `native` mode (multi-stop only):
  - Launch `GoogleMapsUris.route(dest, stops, startGuidance = false)`. This opens the directions preview with all
    stops and no `dir_action`.
  - Then press Maps' Start button through the accessibility service, using the existing split-aware auto-go flow.
    Today `launchWithSplit(go, autoGoSupported)` / `NavigateSplitFlow` is Yandex-only; generalize its
    `goButtonVisible`/`clickGo` per provider.
  - New finder `media/GoogleMapsStartButton.kt`, a sibling of `NaviGoButton`. It matches a visible, clickable node in
    a Google Maps package window by:
    - a view-id candidate list, or
    - a localized "Start" text/contentDescription set: en `Start`; nl `Start`, `Starten`; de `Starten`; fr
      `Démarrer`; ru `Начать`, `Поехали`, `В путь` (as `\u` escapes, AV-11).

    Kept as constants. It never taps anything else.
  - Success means Google guidance becomes active in `NavGuidanceHub` within `NATIVE_START_CONFIRM_MS = 8_000` of the
    press. The result is then `started` / `stop_added`.
  - Button not found, press refused, a11y not connected, or start not confirmed: status `preview_shown` with the stop
    count and the hint "The route with all stops is shown in Google Maps; tell the driver to tap Start."
    - Never a failure (the preview is real), never a claimed start.
    - The plan is still recorded and is dropped by the watcher when no guidance appears within
      `PREVIEW_CONFIRM_WINDOW_MS = 120_000`.
  - Diagnostics: one line saying whether the button was found (by id or by text), pressed, and confirmed. No
    addresses.
- D2.5 Both modes: `started` / `stop_added` is reported only after the provider launch succeeded (`legs`) or after
  guidance was confirmed (`native`).
  - The payload names the mode and what the driver will see: `legs`, `guiding_to`, `relaunched`. The model should
    describe it correctly.
  - Tool schema and description changes stay inside `AssistantSchemaBudgetTest` (≤ 20,000 bytes).
- D2.6 `add_stop` with Google guidance active but no tracked plan (route started in Maps; see D4): status
  `needs_final_destination`, with no launch.
  - Hint: "Google Maps does not expose this route's destination. Ask the driver for the final destination, then call
    navigate with mode=start, destination=<final>, via=[<stop>]."
  - The resolved stop stays registered as a ref so the follow-up reuses it.

### D3 Home and saved places route to the address the driver hears

- D3.1 `GeocodeChain` candidates and resolutions carry `AddressPrecision` = `HOUSE` | `STREET` | `AREA` | `UNKNOWN`.
  - Android `Address`: `subThoroughfare` set → HOUSE; else `thoroughfare` set → STREET; else AREA.
  - Google Places, from `places.types`:
    - `street_address` / `premise` / `subpremise` → HOUSE;
    - `route` → STREET;
    - `locality` / `sublocality*` / `postal_code` / `administrative_area_*` → AREA;
    - else UNKNOWN.
  - Add `places.types` to the geocode request's field mask only if that request already bills at Places Pro or
    higher; otherwise Google results stay UNKNOWN.
  - `AddressCandidate` (`ports/PortTypes.kt:52-56`) gains the field.
- D3.2 `approximate` is true unless the query has a house number and the match precision is HOUSE.
- D3.3 Slot writes (`set_place` by address, the Settings memory dialog pick): a house-number address whose match is
  not HOUSE is saved as **address text only** (no lat/lon). The `set_place` reply then has `has_coordinates:false` and
  `approximate:true`.
  - Slots gain an optional `coord_precision`. It is stored in memory v3 JSON, and absent means legacy/unknown.
  - Values: `EXACT` for a live fix, a map pick, or a Places-screen row; `HOUSE` for a house-level geocode.
- D3.4 Routing rule for Home/Work and other slots (`DestinationResolver.slotDestination` and
  `RouteStarter.slotDestination`):
  - Applies when the navigator is Google Maps, which geocodes full addresses itself, and the slot address contains a
    house number, and the slot's coordinates are not `EXACT`/`HOUSE`. This includes legacy slots.
  - Then route by the address text. Otherwise keep coordinates-first, as today. Non-Google navigators are unchanged.
  - This fixes the owner's existing Home slot without re-saving it.
- D3.5 The tracked-destination anchor (`RouteStarter.destinationAnchor` / `commitTrackedDestination`) and the leg
  targets (D2.3) accept re-geocoded coordinates only at HOUSE or STREET precision. A town-centre point can never arm
  the 80 m arrival gate or advance a leg.
- D3.6 Diagnostics: `GeocodeChain` logs the backend and precision per resolution. Navigate logs the slot shape
  (`has_coords`, `coord_precision`, `has_house_number`). No address, no coordinates.

### D4 Route destination: keep what the assistant knows, say honestly what Maps hides

- D4.1 The route plan (D2.2) persists in app-private SharedPreferences.
  - It is restored at process start when younger than `NavigationStateStore.MAX_ROUTE_AGE_MS`.
  - A restored plan is kept only if Google guidance of the same family is seen within
    `RESTORED_ROUTE_CONFIRM_MS = 180_000`; otherwise it is cleared.
  - Every existing clear path also clears the stored copy.
- D4.2 `route_status` and `<context route>` agree on the destination.
  - Source order: the tracked plan (final destination + current target + remaining stops), then any live-fact
    destination, then nothing.
  - When nothing is known, the destination is **omitted** (INV-308) and the result carries
    `destination_known:false` and `destination_reason: "not_exposed_by_navigator"`.
  - Hint: "Google Maps does not expose the destination of a route started in Maps; ask the driver if it matters."
  - Raw `lat,lon` labels are never returned (label, or omitted).
- D4.3 Dutch route facts:
  - Add nl units to `NavRouteFacts`: hours `uur`, `u`; minutes `min`, `minuten`. A unit only matches directly
    after a number, so the Dutch word "u" in running text never matches.
  - Add the labelled arrival word `aankomst`.
  - Add nl arrival phrases to `NavManeuverCodes` as candidates. They are unverified until the D4.4 capture.
  - Keep the per-language word lists table-driven so later languages are data-only.
- D4.4 Opt-in **navigator text capture** (diagnostics), for Google Maps only. It answers whether this Maps build
  exposes the destination anywhere, and collects real Dutch strings.
  - A Settings toggle "Capture navigation texts (15 min)", off by default, auto-off after 15 min, labelled as
    recording addresses.
  - It records the notification extras (keys and string values) and the text of the inflated
    `contentView`/`bigContentView` TextViews (`RemoteViews.apply` inside the listener).
  - It also records the a11y summary-panel texts.
  - Storage is an in-memory ring (≤ 200 entries) written into the diagnostic dump only. It is never sent anywhere.
  - A destination parser, if the capture shows one, is a follow-up plan and out of scope here.

### D5 Place phone numbers reach the driver

- D5.1 The Brave parser keeps `contact.telephone`, which is the documented path. For named lookups whose `results[]`
  is empty, it also reads `addresses[].pois` and `streets[].pois`, but not `pois_nearby`.
- D5.2 Enrichment applies when a single match from `poi_source=brave`, or a ref detail upgrade, has no phone but has
  an id.
  - One `/res/v1/local/pois?ids=<id>` request inside the detail budget (2 s). A positional `null` is handled.
  - Never for lists or corridor searches.
- D5.3 The model may read business numbers. The single-match/detail view (`ModelViews.placeDetail`) adds `phone` (the
  backend string, trimmed) next to `has_phone`. `multiple` summaries keep `has_phone` only.
  - Calls stay ref-only, and the sensitive-action gate still refuses model-supplied numbers (AV-04 unchanged).
  - Contact numbers stay masked (AV-05 unchanged for contacts).
  - Update the `ModelViews` doc comment.
- D5.4 The place card shows the phone as a display line when it is dialable (`EntityCardFactory.placeLines`).
- D5.5 `place_details{ref}` on a summary whose re-lookup fails or is ambiguous returns the stored entity as the detail,
  with a hint that the details could not be refreshed. It never returns a failure that discards the phone already
  found.
- D5.6 Diagnostics: the Brave place log line adds `with_phone=<k>/<n>` and the source bucket. No values.

### D6 Calls dial the number as stored, never a rewritten country code

- D6.1 New `PhoneNumbers.dialString(raw)` (`assistant/core/PhoneNumbers.kt`), used by `DialerService.preflight` and
  `dial` in place of `ContactNormalizer.normalizeNumber`.
  - Keep a leading `+`; convert a leading `00` to `+`.
  - Keep digits, `*` and `#`; drop spaces, dashes, dots and parentheses.
  - Return null when there are no digits.
  - **Never add or replace a country code.**
- D6.2 Check every hop that feeds `DialerPort`: `CallTool` (contact by name, by ref, `choose_number`, place),
  `CardActionRunner`, and the confirmation flow. Each hop passes the source's raw stored number, never
  `normalized`/matching keys.
  - The confirmation card displays exactly the string that will be dialed, formatted for display only.
- D6.3 `ContactNormalizer.normalizeNumber` stays a matching/dedup key only. Document it as never dialed. Its `+7` rule
  is unchanged (upstream-derived RU matching).
  - Update the `CallStarter.start` doc (`agent/call/CallStarter.kt:13`).
  - Cross-format NL matching (`06…` vs `+316…` dedup) is out of scope; record it as a follow-up.

## Ground rules

- No new dependencies. targetSdk 29 (ADR-001).
- Frozen detekt/lint baselines (ADR-003): fix code, never regenerate. Split files before tripping `TooManyFunctions`
  (PAT-009).
- Strings and localization:
  - Model-facing text is English. User-facing strings are RU+EN minimum (PAT-005).
  - No Cyrillic literals in `assistant/**`, `agent/**`, `voice/**`, `ui/settings/**`, `di/**`; use `\u` escapes as
    `RouteStarter.APP_ALIASES` does (AV-11, `AssistantNoCyrillicTest`).
- Tool behavior:
  - Tools return typed envelopes plus English hints; no localized literals; lookup tools draw no cards (PAT-011).
  - Timeouts and failures stay in the `ToolExecutor` choke point.
  - Every route start goes through `RouteStarter` (AV-10). Route state commits only on a launch (INV-327), plus the
    D2.4 preview window.
- Background jobs use an app-scoped `CoroutineScope(SupervisorJob() + Dispatchers.IO)`; the only injectable
  dispatcher is `@Named("io")` (PAT-002).
- Privacy: contacts stay on the device. No names, numbers, addresses or coordinates in logs. The only exception is the
  opt-in D4.4 capture, and it goes only into the local dump.
- Tests: JVM-local where possible (PER-005). PAT-007 conventions: `*Test`, backtick names, `StandardTestDispatcher` +
  `runTest`, Robolectric `@Config(sdk = [29])`.
- Gradle runs with `JAVA_HOME` = JDK 21 (`jbr-21`), per `docs/TESTING.md`.
- GitNexus steps are skipped (owner instruction). No commit until the owner asks.

## Units

Waves run in order; units inside a wave can run in parallel. Each code unit is paired with a `test-creator` unit
covering its listed cases.

**Wave A** (independent files)

- **U1 Contacts lookup (D1).**
  - Files: `assistant/capabilities/contacts/ContactDetailsTool.kt`, `assistant/capabilities/phone/CallTool.kt`
    (by-name `contacts_loading` mapping only), `assistant/services/ContactsService.kt`, `assistant/ports/ContactsPort.kt`.
  - Also: `agent/contacts/CompositeContactsProvider.kt`, `PbapContactsSource.kt`, `VendorContactsSource.kt`.
  - New prewarmer class; the voice-session-start hook (find where listening starts in `assistant/voice/`);
    `di/AssistantPortsModule.kt`; `assistant/core/AssistantBudgets.kt` (constants).
  - Tests:
    - a cold PBAP slower than the deadline gives `contacts_loading`, not `timeout`;
    - the same lookup after the fetch completes hits the cache, with no second fetch;
    - a caller cancellation does not cancel the fetch;
    - concurrent callers share one fetch;
    - provider and vendor run concurrently (total ≈ max, not sum);
    - the provider is bounded by 3 s;
    - the prewarm fires on session start and on ACL connect + 30 s, once per TTL;
    - an ACL disconnect cancels and clears.
- **U2 Dialing (D6).**
  - Files: `assistant/core/PhoneNumbers.kt`, `assistant/services/DialerService.kt`, the hops in D6.2 as needed,
    `agent/call/CallStarter.kt` (doc).
  - Tests, as raw stored number → string the starter receives:

    | Raw stored number | Starter receives |
    |---|---|
    | `06-12345678` | `0612345678` |
    | `+31 6 1234 5678` | `+31612345678` |
    | `0031 6 1234 5678` | `+31612345678` |
    | `8 (916) 123-45-67` | `89161234567` |
    | `+7 916 123-45-67` | `+79161234567` |
    | `*123#` | kept |
    | no digits | `Failed` |

  - Also tests: the contact-call and place-call paths end to end via fakes (the starter sees the raw form); the
    confirmation card text equals the dialed string.
- **U3a Home precision, part 1 (D3.1–D3.3, D3.4 in `DestinationResolver`, D3.6).**
  - Files: `assistant/services/GeocodeChain.kt`, the Google Places geocode client it uses (field mask),
    `assistant/ports/PortTypes.kt`, `assistant/memory/SetPlaceTool.kt`, `MemoryStore.kt` and the slot model,
    `ui/settings/SettingsAssistantMemory.kt` / `SettingsViewModel.kt` (save path),
    `assistant/capabilities/navigation/DestinationResolver.kt`.
  - Tests:
    - each Android/Google precision mapping;
    - a house-number query with a town-level match saves text only and is approximate;
    - a house-level match saves coordinates with HOUSE;
    - a legacy slot (no precision) with a house-number address routes by text on Google, and by coordinates on
      Yandex;
    - an `EXACT` slot routes by coordinates;
    - memory JSON without `coord_precision` still loads.
- **U4 Place phone (D5).**
  - Files: `agent/poi/BravePlacePoiClient.kt`, `agent/place/PlaceDetailsResolver.kt`,
    `assistant/services/PlaceSearchService.kt` (only if enrichment hooks there),
    `assistant/capabilities/places/PlaceDetailsTool.kt`, `assistant/entities/ModelViews.kt`,
    `assistant/cards/EntityCardFactory.kt`.
  - Tests:
    - bucket parsing when `results[]` is empty;
    - pois enrichment fills a missing phone, skips when present, and handles a `null` entry and a timeout;
    - the detail view exposes `phone` while the summary does not;
    - a ref re-lookup failure returns the stored entity with its phone;
    - the card shows the number line;
    - a Dutch national number survives to the view unchanged.

**Wave B** (after Wave A; `RouteStarter`/`RouteStatusService` have a single owner per wave)

- **U5 Route plans and multi-stop strategies (D2, D4.1, D2.6).**
  - Files: `agent/nav/NavigationStateStore.kt` (+ persistence), `agent/nav/GoogleMapsUris.kt`,
    `agent/nav/GoogleMapsNavigationProvider.kt`, `assistant/services/RouteStarter.kt`,
    `data/automation/NavigateSplitFlow.kt` (per-provider auto-go env), new `assistant/services/RouteLegAdvancer.kt`,
    new `media/GoogleMapsStartButton.kt`.
  - Also: `assistant/services/RouteStatusService.kt` (watcher gates, leg advance hook, restore confirm),
    `assistant/capabilities/navigation/NavigateTool.kt` (result fields and statuses, description),
    `assistant/core/AssistantSettings.kt`, `data/automation/RouteNavigatorUris.kt` or a sibling for the key,
    `ui/settings/SettingsAssistant.kt`, strings, `ui/settings/DiagnosticDumpWriter.kt`, `data/setup/SetupPreset.kt`
    and `ui/settings/SetupPresetLabels.kt`.
  - Tests:
    - no URL ever contains both `waypoints` and `dir_action`;
    - `legs` start with via launches a single destination to s1 and records the plan;
    - `add_stop` with pending stops gives no relaunch, and while heading to the final gives a relaunch to X;
    - leg advance on arrival near the target launches the next leg, and guidance removed far away ends the plan;
    - the parked gate does not end a plan during a stop;
    - `native` press + confirm gives `started`; no button, a11y off, or no confirm gives `preview_shown` and never a
      failure;
    - a preview plan expires after 120 s without guidance;
    - persistence: restore → confirm → keep; restore → no guidance → clear;
    - `add_stop` with hub guidance and no plan gives `needs_final_destination` and no launch;
    - the setting defaults to `legs`, an unknown value gives `legs`, and the row is shown only for Google;
    - the schema budget passes.

**Wave C** (after Wave B)

- **U6 Route status honesty, Dutch facts, capture (D4.2–D4.4).**
  - Files: `assistant/services/RouteStatusService.kt` (output only),
    `assistant/capabilities/navigation/RouteStatusTool.kt`, `assistant/services/DeviceLiveContextProvider.kt`,
    `assistant/core/ContextAssembler.kt` (only if it prints the destination), `navdata/NavRouteFacts.kt`,
    `navdata/NavManeuverCodes.kt`.
  - Capture hooks: `media/GoogleMapsNotificationParser.kt` / `MediaSessionListenerService.kt`,
    `navdata/NavA11yFeed.kt`; new capture ring class; `ui/settings/DiagnosticDumpWriter.kt`, the settings toggle,
    strings.
  - Tests:
    - the plan destination wins;
    - no plan and no facts means the destination is omitted with `destination_known:false`;
    - context and `route_status` agree;
    - a coordinate-only label is never returned;
    - Dutch summaries parse: `12 min · 5,4 km · 19:42`, `1 u 5 min`, `1 uur 20 minuten`, `aankomst 19:42`;
    - "u" in running text does not match;
    - capture is off by default, auto-off after 15 min, the ring is capped, and it appears only in the dump.
- **U3b Home precision, part 2 (D3.4 offline path, D3.5).**
  - File: `assistant/services/RouteStarter.kt` (`slotDestination`, `destinationAnchor`/`commitTrackedDestination`).
  - Tests: the offline home path follows the D3.4 rule; an AREA/UNKNOWN re-geocode leaves anchor coordinates unknown;
    a STREET/HOUSE re-geocode sets them.

**Close-out**

- **U-D Docs.** Apply the Docs Update Overview below.
- **U-R Review.** One `code-reviewer` pass over all units against this plan. Gates:
  `./gradlew :app:testDebugUnitTest :app:lintDebug :app:detekt`. Only the documented BUG-004 Windows baseline
  failures may remain.

## Acceptance (offline)

- No contact lookup returns framework `timeout` because of the PBAP layer. A slow cold phonebook yields
  `contacts_loading` once, and the next lookup hits.
- Every dialed number equals the stored number in dialable form. No `+7` is ever invented.
- No Google Maps launch carries `waypoints` with `dir_action=navigate`.
- `legs` delivers every stop in order. `native` either confirms guidance or says `preview_shown`.
- `add_stop` on a Maps-started route asks for the final destination instead of replacing the route.
- A house-number Home address with unverified coordinates routes by its text on Google Maps.
- `route_status` never fabricates or emits a raw coordinate destination.
- A Brave business phone, when Brave has one, reaches the model's detail view and the card.

## Optional live check (owner, after implementation)

1. Shortly after connecting the phone, ask for a contact that exists only on the phone. Expect at most one
   "contacts are loading", then a hit. Read the layer timings in the diagnostic dump.
2. Call a contact stored as `06…`. The phone dials `06…`.
3. `legs` mode: "navigeer naar <X> via <Y>". Maps guides to Y, then continues to X on arrival.
4. `native` mode: same request. Check that the preview shows both stops and Start is pressed. If the result is
   `preview_shown`, the dump line says why.
   - For a deeper check, use the researcher's adb matrix on the same Maps build: preview URL with/without
     `dir_action`, `%7C` vs `|`, text vs `lat,lon`.
5. "Navigeer naar huis": Maps shows Hosterd 38. Optional: re-save Home via "set home here" while parked at home.
6. Start a route in Maps by hand, then ask "waar rijden we heen?". Expect the honest "not exposed" answer. Turn on the
   capture for one drive and share the dump's Maps texts. They decide the D4.3 Dutch strings and whether a
   destination parser is possible.
7. Find a business with Brave. The assistant can read its number. The dump shows `with_phone` counts.
8. Optional G3 eval (`scripts/agent-eval.sh v2 g3`) needs OpenRouter routes; live-only.

## Docs to update (U-D)

- `docs/features/ASSISTANT.md`
  - §tool harness (~19, 25): per-tool budgets; `contact_details` is now 10 s; the 2 s "detail upgrade" cap
    explained; the new statuses `contacts_loading`, `needs_final_destination`, `preview_shown` for multi-stop.
  - §contacts (~57): concurrent layers, single-flight app-scoped fetches, prewarm triggers, `contacts_loading`.
  - §navigation (~55):
    - the route plan;
    - `google_multistop_mode` `legs`/`native`, plus the invariant "never `waypoints` with `dir_action=navigate`";
    - leg advance rules;
    - persistence and restore confirm;
    - home routing precision rule (D3.4);
    - destination omitted with `destination_known:false` for Maps-started routes;
    - Dutch route facts;
    - navigator text capture.
  - §places (~56): Brave buckets and pois enrichment; the business phone visible in the detail view; summaries
    `has_phone` only.
  - §refs/numbers (~35): `dialString` dial rule; `normalizeNumber` is matching-only.
  - §memory (~49): `coord_precision`.
- `docs/ARCHITECTURE.md`: assistant row (`RouteLegAdvancer`, multi-stop strategies, setting); media/navdata rows
  (`GoogleMapsStartButton`, capture ring); the `NavigationStateStore` persistence note.
- New ADR-018 "Google Maps multi-stop strategies, business phones to the model, dial string never rewritten". It
  records the owner decision for both strategies plus the setting, the research evidence on `waypoints` +
  `dir_action`, and the AV-05 scope clarification (contacts masked, business numbers visible).
- `docs/TESTING.md`: new test classes for the sections above. Note that the NL fixtures come from the owner capture
  once available.
- `docs/known_issues/`: NL cross-format number matching (dedup) and the Maps-started destination limit, if the capture
  shows nothing.
