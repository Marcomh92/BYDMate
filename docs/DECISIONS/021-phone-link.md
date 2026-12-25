---
description: Why the head unit implements only the car role of the BYDMate Link Protocol v1.0 over RFCOMM, with the contract as the only coupling to the separately built phone app.
keywords: [phone-link, rfcomm, pairing, contract, pbap]
status: Accepted
related: [022-assistant-v3-harness.md, 023-proposals-and-reminders.md, ../LINK_PROTOCOL.md, ../features/PHONE_LINK.md, ../features/ASSISTANT.md, ../ARCHITECTURE.md]
---
# ADR-021 Phone link

Status: Accepted

Register divergence D9 in ADR-009.

## Context

Calendar, messages, call history and call control on the phone are unreachable from the head unit by any standard Bluetooth profile or Android API: no profile carries WhatsApp/Signal/Telegram messages, phone calendars, or writable calendar data, and the head unit cannot read the phone's providers directly. The phone app (BYDMate Link) is a separate project and repository, built first; the two apps must nevertheless interoperate on first contact, agree on security, and evolve without either side depending on the other's internals. The shared contract exists precisely so that neither plan depends on the other project (plan revision 3).

## Decision

1. **The contract is the only coupling.** The head unit implements only the **car role** of the BYDMate Link Protocol v1.0 (`docs/LINK_PROTOCOL.md`, Appendix C verbatim; block SHA-256 `d397cf5cb6d7a157c979b6dc9f0efb796066ac11f8c729b981f88426f30089f3`). The head unit assumes nothing about the phone app beyond the contract: capability versions and states arrive in `session.hello`, operations and errors are LP.6/LP.9, pushes are LP.9. Contract changes follow LP.13: both projects change the contract together, the version bumps, and the block hash changes.
2. **Transport and security summary (LP.2–LP.5).** Normative transport is Bluetooth RFCOMM (T1) to the bonded phone, secure sockets only; a debug-only TCP option (T2, LP.2) exists for emulator development and never ships to release. Pairing is a one-time, commitment-based code compare: both sides derive a 6-digit SAS from a commitment/reveal exchange (an attacker cannot show a matching code without holding the pairing key), and the pairing key `K` is then used to authenticate every session handshake and to derive AEAD session keys. Every secure frame is AES-256-GCM encrypted and counter-bound; pre-auth frames are length-capped so an unauthenticated peer cannot force large allocations. Crypto is platform primitives only (P-256/ECDH/HMAC/HKDF/AES-GCM, `phonelink/protocol/`), no new dependencies; LP.14 test vectors are reproduced by the car-role tests. Strict JSON parsing (no comments, trailing commas, duplicate keys, or non-canonical base64url) closes the connection on violation.
3. **One Bluetooth arbiter.** The app already opens PBAP RFCOMM channels to the same phone (contacts prewarm 30 s after ACL connect). `BtChannelArbiter` (`phonelink/BtChannelArbiter.kt`) serializes PBAP pulls and link setup so the two channels never collide at connect time; the arbiter is the single owner of that serialization — new Bluetooth channel users join the arbiter rather than opening sockets directly.
4. **Key storage.** The pairing key is wrapped by a Keystore AES-GCM key and stored in the private `phonelink_secure` preferences (`phonelink/LinkKeyStore.kt`, `LinkPairingStore.kt`), which are never part of a backup. If the Keystore is unusable the car refuses to pair; there is no plaintext fallback. Persisted link state that is not secret (`LinkState`/`LinkCapabilities` in the `voice` prefs) is device-bound and excluded from backup, so a restore onto another unit asks for pairing again.
5. **Idempotent writes.** Every write carries a per-proposal `op_key`; a replayed key returns the recorded outcome without acting again, and an uncertain outcome answers `outcome_unknown` instead of guessing (LP.6, LP.9, AV-17 in ADR-023).

**Readiness amendments (2026-12-24, production-readiness plan W-06/W-07; contract unchanged).** The contract block hash `d397cf5c…` is pinned by `LinkProtocolHashTest` and `.gitattributes` (`docs/LINK_PROTOCOL.md text eol=lf`). Connection behavior around the contract is corrected: unknown Bluetooth presence stays unknown and retries at 2/5/15/30 s then every 60 s; one reader owns the connection from pairing through the handshake (a phone confirming first no longer loses its first handshake message); a write watchdog closes stalled connections; unknown car power (D-10) blocks neither pairing nor connecting; a failed pairing resumes the previous pairing's connect schedule. Storing or deleting a pairing clears the settings snapshot, capabilities, held content and calendar choices; losing the session resets call state; diagnostics are a bounded content-free `LinkLog` (`diagnostics/LinkLog.kt`) in release builds. Within `assistant/`, only `ports/` and `services/` import `phonelink/**` (BUG-047, architecture guard). The fake phone used in tests is strict (rejects what LP.9 rejects), and a separate replay test reads a transcript generated by the phone project's real protocol engine (`app/src/test/resources/phonelink/phone-transcript.json`), so the head unit is not verified only against a fake built from its own codecs.

## Consequences

- The phone project can be built, tested and released alone; the head unit is verified against the contract's vectors, a phone-engine transcript and a strict scripted fake phone (`FakePhoneServer`). Both real apps ran together once on an emulator over the debug TCP transport during the readiness review (pairing, capabilities, calendar delivery seen live) — that is not on-car proof. On-car/on-phone acceptance of the real pairing (G6/G8) remains a user-run gate and is not claimed by this ADR.
- A second RFCOMM channel next to PBAP/HFP is a head-unit stack question that only the spike (G5) and G6 can settle; the transport is isolated behind `phonelink/` ports so a contract transport change (LP.13) does not ripple into capabilities.
- Link content is memory-only on the head unit (AV-16, ADR-022); the contract's operation set is the boundary of what the phone may send, and anything outside it is ignored or fails closed.

## Compliance

- `phonelink/protocol/` has no Android imports and implements only LP.3–LP.6 car-role mechanics; `assistant/**` talks to capabilities through ports and never imports protocol internals (guarded by `AssistantArchitectureTest`).
- No internet and no accounts on the car for the link; `BLUETOOTH_ADMIN` is declared only so discovery can be cancelled before connecting (LP.2).
- No new vehicle write commands (DPP-002 untouched; call control goes through the phone, not the car).
