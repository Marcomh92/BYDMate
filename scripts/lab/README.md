# Bench lab (W-01)

`lab.ps1` attaches to one Android emulator that is already online, installs the car app's
debug APK and the BYDMate Link phone companion's debug APK on it, and runs named scenarios
with `PASS` / `FAIL` output.

Run from the repository root:

```powershell
pwsh scripts/lab/lab.ps1 install              # install both debug APKs and prepare the emulator
pwsh scripts/lab/lab.ps1 run pair-car-first   # reset to a clean bench, run one scenario
pwsh scripts/lab/lab.ps1 all                  # all scenarios and a summary
pwsh scripts/lab/lab.ps1 list                 # scenario names, descriptions and expected state
pwsh scripts/lab/lab.ps1 status               # adb devices, resolved APKs, installed packages
pwsh scripts/lab/lab.ps1 help                 # usage and environment overrides
```

`run <scenario>` resets both apps to a clean bench, prints `PASS` or `FAIL` and exits 0 or 1.
`all` runs every scenario in order and exits 1 when any scenario fails. `-Serial
<adb-serial>` targets one emulator when several are online; `lab.ps1` itself never starts or
stops an emulator.

The lab only runs on an emulator. It uninstalls a differently signed app and clears app data,
so it refuses any other device (a serial that isn't `emulator-*` and doesn't report
`ro.kernel.qemu` or `ro.boot.qemu` as 1), also when named with `-Serial` or `LAB_SERIAL`.

A reset clears both apps' data (`pm clear`), which also resets granted runtime permissions and
the `voice` prefs, so the lab re-grants the runtime permissions of both apps, grants the car
app the `SYSTEM_ALERT_WINDOW` app-op (the notification strip is a `TYPE_APPLICATION_OVERLAY`
window) and writes `tts_enabled=true` into the car's `voice` prefs (the incoming-call
announcement is only spoken when "Speak replies aloud" is on). A scenario that writes its own
`voice` prefs replaces that file, so it carries `tts_enabled=true` itself (see `switch-off`).

`run` and `all` install the APKs only when either package is missing. After rebuilding an
APK, rerun `install`, or set `LAB_REINSTALL=1` to reinstall on every reset.

Pairing retries once when the car never shows the pairing code: the car gives up waiting for
the phone's pairing response after its 10 s pairing step timeout, which an emulator stall can
exceed even when both apps behave. The retry resets the car's pairing prompt, taps `Try again`
(or `Pair with car`) on the phone and dials again; a second failure fails the scenario.

Environment overrides: `LAB_SERIAL` (same as `-Serial`), `LAB_CAR_APK`, `LAB_PHONE_APK`,
`LAB_SCENARIO_TIMEOUT_S` (default `120`, message scenarios and `drive` `300`, `pair-repeat` `7200`), `LAB_OUTPUT_DIR` (screenshots, logs and
the sender app of the message scenarios, default `.opencode/temp/bench-lab`), `LAB_REINSTALL=1`, `LAB_DEBUG=1` (prints the
failure stack trace), and `ANDROID_HOME` / `ANDROID_SDK_ROOT` (otherwise `adb` from `PATH`).

## What it needs

- A running Android 14 (API 34) emulator with at least 3 GB memory (`-memory 3072`, the
  plan's 3 GB). Start it before running the lab. `lab.ps1` picks the single online emulator;
  pass `-Serial` or set `LAB_SERIAL` when several are online.
- Keep the phone app's virtual Bluetooth radio on. The phone app refuses to pair while
  Bluetooth is broken; `lab.ps1` tries to turn it on and stops with an error when the
  emulator's Bluetooth state does not become `ON`. Enable Bluetooth in the emulator's
  Settings if the radio is stuck.
- If another emulator lab is already running, give this emulator its own port and its own
  `TEMP` directory on a drive with enough space. Leave `LOCALAPPDATA` alone: with a separate
  one the emulator failed to start.
- Keep the normal phone screen size while the lab runs; at 1920x1080 it cannot find the TCP
  listener button on the phone's Diagnostics page.
- Turn the phone's heads-up notifications off: on a shared screen they cover the strip.
  `lab.ps1` also sets `heads_up_notifications_enabled 0` during its device preparation.
- Car debug APK: `bash ./gradlew :app:assembleDebug` (default: newest APK in
  `app/build/outputs/apk/debug/`; override with `LAB_CAR_APK`). The debug APK must contain
  the bench receiver; the lab checks this before installing.
- Phone debug APK: the sibling `BYDMate-Phone-Companion` checkout built with
  `:app:assembleDebug` (the TCP listener exists only in its debug build, package
  `com.bydmate.link.debug`; override with `LAB_PHONE_APK` when the checkout lives elsewhere).
- `adb` from `ANDROID_HOME`, `ANDROID_SDK_ROOT` or `PATH`.
- `sms-strip` needs an emulator whose default SMS app is in the car's message allowlist
  (for example `com.google.android.apps.messaging` on a Google APIs image).

## How it drives the two apps

Both apps run on the same emulator and speak the debug TCP transport over loopback
(`127.0.0.1:47820`, LP.2 T2): the phone app listens (debug build only; the lab enables its
listener on the Diagnostics screen) and the car app dials it. Nothing here needs Bluetooth
bonding or a real car.

The car app is driven through the debug-only bench receiver in
`app/src/debug/kotlin/com/bydmate/app/bench/`:

```text
adb shell am broadcast -a com.bydmate.app.bench.CONTROL -n com.bydmate.app/.bench.BenchControlReceiver --es cmd <command> [extras]
```

A debug build behaves like a normal app until bench mode is armed: the scripted speech
engine, recognizer and navigation seam are installed only when the persisted bench flag is set
at process start. The lab arms it (`--es cmd bench-arm`) before launching the car app;
`bench-disarm`, or clearing the app's data, returns to the real voice and microphone. The
receiver requires `android.permission.DUMP`, which the adb shell holds and ordinary apps do
not.

`BENCH ...` lines on logcat tag `BenchControl` are the lab's observables (pairing state, link
state, strip shown/hidden, scripted speech, dump). The phone app is driven through its real UI
with `uiautomator`.

## Scenarios

| Scenario | What it checks |
|---|---|
| `pair-car-first` | Pairing over the bench TCP link with the car confirming the code first, then the phone; the link reaches `Connected` and the bench dump reports `link=Connected`. |
| `pair-phone-first` | The phone confirms the code first, then the car (LNK-2); the link reaches `Connected` and the dump reports `link=Connected`. |
| `reconnect` | A connected, paired car is asked to drop and redial (`reconnect` bench command); the link reaches `Connected` again and the dump reports `link=Connected`. |
| `sms-strip` | An emulator SMS (`adb emu sms send`) produces the car's `message` strip (`BENCH strip shown kind=message`). |
| `missed-call` | An unanswered emulator call (`adb emu gsm call` then `cancel`) produces the `missed call` strip. |
| `incoming-call` | A ringing emulator call is announced by the car through the scripted speech engine (`BENCH speech ...` carrying the caller number or the calling phrase). |
| `switch-off` | With Messages and Calls switched off in the car's voice prefs before launch, an SMS and a ringing call produce no strip and no announcement, while the link stays connected (SET-01, SET-03). |
| `drive` | One whole drive: a message with navigation active, a call that rings during a navigation prompt and is missed, park, car off (nothing is spoken), and a second start an hour later with a new message. |
| `link-lost-call` | The phone app is killed during an active call: nothing is spoken into the call, the link recovers and the next caller is announced. |
| `car-killed` | The car app is killed mid-drive: it reconnects without pairing and a new SMS still gives a strip. |
| `phone-killed` | The phone app is killed mid-drive: the car notices, reconnects when it is back, and a new SMS still gives a strip. |
| `pair-repeat` | Pairs `LAB_PAIR_COUNT` times (default 5) from fresh apps, car first and phone first in turn; every failed round is reported and its log saved. |

The message scenarios (`msg-*`) run the message queue, the message card and message media of
link contract v1.1 (LP.9 `messages`):

| Scenario | What it checks |
|---|---|
| `msg-offer` | "Message from Anna. Shall I read it?", yes, read-out with its card and without a model round, "Reply?", no, card gone. |
| `msg-offer-no` | "No" drops the message without a model round; a newer message is offered again and read alone. |
| `msg-reply` | The driver dictates and confirms a reply; the messaging app gets it exactly once. |
| `msg-long` | "Read up to" 300: "Shall I continue?", once yes (reads on) and once no (goes to "Reply?"). |
| `msg-photo` | A photo with and without a caption: fetched over the link and shown on the card. |
| `msg-voice` | A voice message: the phone app finds the recording in the voice notes folder, the car fetches, decodes and plays it. |
| `msg-voice-denied` | The folder was never allowed: the car says why and goes on to "Reply?". |
| `msg-voice-unsure` | Two recordings fit: no guess, the car says that it couldn't find the voice message. |
| `msg-queue` | A writes three times and B once during another request: A's messages together, "Reply?", then B; the model never hears of B before. |
| `msg-play-busy` | Play during an answer: the answer is finished first. |
| `msg-early-yes` | Voice button and "yes" while "Shall I read it?" is spoken: read at once, no model round. |
| `msg-voice-two` | Two voice messages: both recordings in order, then "Reply?" once. |
| `msg-switch` | Ben is asked for during Anna's "Shall I continue?"; afterwards the question names Anna. |
| `msg-no-speech` | Spoken output off: strip only with Play greyed out, no question, microphone closed. |
| `msg-dutch` | In Dutch: a group photo names the group; a message that comes during a long text is read after the rest. |
| `msg-before-link` | Unread messages from before the link: summary strip; Play reads one chat after the other. |

They save screenshots (`<scenario>-<name>.png`), the full log (`<scenario>.log`) and the spoken steps
with the pauses between them (`<scenario>-times.txt`) in
`LAB_OUTPUT_DIR`. A scenario can't judge the layout, so look at the screenshots. After pairing they
switch the emulator to 1920x1080 at 240 dpi, the size of a head unit, and back at the end.

### The message sender

`sender/` is a small app that posts messages as real `MessagingStyle` notifications with a reply and
a "mark as read" action, serves pictures through a content provider and writes Ogg Opus recordings to
`Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Voice Notes/<week>`. `sender/build.ps1` builds it
with the SDK build tools (needs `platforms/android-34`, a JDK and the debug keystore); `lab.ps1` does
that and installs it when a message scenario runs.

It must have the package name `com.whatsapp`, because the phone app looks for voice notes of exactly
that app. **Never install it on a real device**: the lab refuses anything but an emulator, and an
emulator with a real WhatsApp.

### The scripted driver and model

- `say` queues what the driver says; it is heard with the next microphone frame, so a line sent
  while the app speaks is heard right after it. `ptt` presses the push-to-talk button.
- `llm-on` points the custom model connection to a loopback server in the car app's process;
  `llm-reply` queues its answers (a text, or a tool call with JSON arguments, and a delay). Without a
  queued answer it says "Okay.". No key and no paid request is involved.
- `llm-watch` names words; each `BENCH llm_request` line lists the ones it contained.
- A recording is decoded with the app's own decoder and logged with its length and peak level, but
  not made audible.

Not possible in this lab: both apps share one emulator, so the car clock can't differ from the
phone clock, and there is no second phone.

## Expected failures

None: the two scenarios that were annotated until their fixes landed now pass -
`pair-phone-first` (W-06/LNK-2) and `switch-off` (W-04/SET-01/SET-03).

## Release APK check

Bench code lives only in `app/src/debug` and must never reach a release APK. Build the
release APK (needs `keystore.properties`: `bash ./gradlew :app:assembleRelease`) and run:

```powershell
pwsh scripts/lab/verify-release.ps1
pwsh scripts/lab/verify-release.ps1 -ApkPath app/build/outputs/apk/release/BYDMate-v5.0.0-fork.1.apk
```

With no `-ApkPath`, the script checks the newest APK in `app/build/outputs/apk/release/`.
It reads every `classes*.dex` entry for the DEX descriptor prefix `Lcom/bydmate/app/bench/`,
checks zip entry names under `com/bydmate/app/bench/`, and checks `AndroidManifest.xml` for
`com.bydmate.app.bench.CONTROL`, `BenchControlReceiver` and `BenchEntryPoint`. It exits 0
when no bench classes are found and exits 1 listing the findings otherwise. A plain
`jar tf` / `unzip -l` listing is not enough because compiled classes are inside
`classes*.dex`, not separate zip entries.

See `docs/TESTING.md`, section "Bench lab (W-01)", for the setup learned in the review.
