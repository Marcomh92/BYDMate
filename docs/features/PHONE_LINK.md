---
description: Phone-link subsystem contract - car role of BYDMate Link Protocol v1.0, phonelink/** connection/pairing, capability state, and the memory-only boundary for link content.
keywords: [phone-link, phonelink, pairing, rfcomm, capabilities]
status: Current
related: [ASSISTANT.md, ../LINK_PROTOCOL.md, ../ARCHITECTURE.md, ../DECISIONS/021-phone-link.md, ../DECISIONS/022-assistant-v3-harness.md]
---
# Phone link

Car role of the BYDMate Link Protocol v1.0 (`docs/LINK_PROTOCOL.md`, ADR-021): the head unit talks to BYDMate Link, a separate phone app, over Bluetooth RFCOMM. The contract is the only coupling; the head unit assumes nothing about the phone app beyond it.

## Boundaries

In scope: `phonelink/protocol/**` (strict JSON, framing, P-256/HKDF/AES-GCM, CarPairing/CarHandshake/CarSession, codecs — no Android imports); `phonelink/**` (`LinkConnectionManager`, `LinkClient`/`LinkRpc`, `BtChannelArbiter`, `LinkKeyStore`/`LinkPairingStore`, `LinkState`/`LinkCapabilities`, pairing UI, clock offset, error mapping, `LinkTrace`, `LinkContentGate`, debug-only `FakePhoneSource`); callers behind ports in `assistant/**` (calendar, messages, calls, reminders). PBAP contact/call-history pulls share `BtChannelArbiter` with link setup.

Out of scope: the phone app and its data capture (separate project); calendar accounts or Google Calendar API on the head unit; iPhones; several phones or driver profiles; any internet path for link content. Link content is never a vehicle command (DPP-002) — call control acts on the phone.

## Invariants

- **AV-16 memory-only.** Message texts, calendar details and call logs live in memory only; cleared at ignition off, after 10 min link-down, at 2 h age, and on unpairing (`LinkContentGate`). Never persisted to the `voice` prefs, Room, digests, backups, traces, session transcripts/export, the voice journal or the phrase disk cache — content-free markers with lengths replace link content in those stores. Enforced by `AssistantV3PersistenceScanTest` sentinel scans.
- **Pairing is the trust root.** Commitment + 6-digit code compare (LP.4); every session proves possession of the pairing key K and encrypts/authenticates every frame (LP.5). K is Keystore-wrapped in `phonelink_secure`, never backed up; an unusable Keystore refuses pairing (no plaintext fallback). One pairing per side in v1; a new pairing replaces the old.
- **Availability from persisted state (AV-22).** `LinkCapabilities` persisted from the last `session.hello` plus settings and permissions decide which tools and System[0] lines a session offers — never the live link. Mid-session link loss returns `phone_unavailable`; v2 behavior, car/place reminders and PBAP call history keep working.
- **One channel at a time.** `BtChannelArbiter` serializes link setup against PBAP pulls (contacts prewarm, PBAP call history `ich/och/mch`); a pairing attempt blocks other connections (LP.2).
- **Idempotent writes.** Writes carry `op_key`; replays return the recorded outcome, uncertain outcomes answer `outcome_unknown` (LP.6/LP.9, ADR-023).

## Behavior

- **Connection lifecycle.** RFCOMM client to the bonded phone (LP.2 T1; debug builds may use TCP T2). Reconnect is automatic after car start; `unknown_peer` stops auto-connect and asks for re-pairing; liveness is a ping after 30 s idle, close 10 s after an unanswered ping (LP.14 car-role tests).
- **Clock and zone.** The phone's clock and time zone are the reference (`now_ms`/`tz` in `session.hello` and pings); `LinkClockSync` keeps a car-side offset so calendar times follow the phone even when the head-unit clock is skewed after quickboot.
- **Capabilities.** `messages`, `sms`, `contacts`, `calendar`, `calls`, `call_log`, `call_control` arrive with integer versions and states (`ready`/`needs_permission`/`off`); `session.status` exposes setup state to Settings. Outdated phone versions surface as "Update BYDMate Link", not silent failure.
- **Errors.** Contract error codes map to typed head-unit failures (`phone_unavailable`, `no_route`, `not_organizer`, …) in `LinkResult`/error mapping; unknown codes read as `failed` (LP.14). `LinkTrace` logs ops, sizes, timings and refs — never content.
- **Debug only.** `FakePhoneSource` injects synthetic link content for on-device debugging; spike UIs live under `ui/debug/**` and nothing debug-only ships in release behavior.

## Dependencies

Needs: a bonded Android phone running BYDMate Link; `BLUETOOTH_ADMIN` (install-time, for discovery cancel); Keystore AES-GCM availability on the head unit. Provides: `PhoneLinkStatePort` and per-capability ports (calendar/messages/calls/call-control) to `assistant/**`; persisted capability snapshot to session-start availability (AV-08/AV-22).

## Known gaps

- On-car/on-phone acceptance (G5/G6/G8, plan §11 spike table) is user-run and pending: RFCOMM next to PBAP/HFP, reconnect timing, Keystore level, and clock-after-quickboot are not yet measured on the car. Unit/integration proof is against LP.14 vectors and `FakePhoneServer` only.
- Visual evidence for pairing/strip surfaces is preview/emulator evidence (Phase 5.5), with the stated limitations; not on-car validation.
