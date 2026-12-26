---
description: BYDMate Link Protocol v1.0 normative contract (Appendix C verbatim) - the car role implemented in phonelink/**.
keywords: [phone-link, protocol, rfcomm, pairing, contract]
status: Current
related: [features/PHONE_LINK.md, features/ASSISTANT.md, ARCHITECTURE.md]
---

# BYDMate Link Protocol v1.0

The block between the BEGIN and END markers below is Appendix C of plans/assistant-v3-personal-assistant-execution-plan.md, copied verbatim. The head unit implements only the car role; the phone app (BYDMate Link) is a separate project. Change control is LP.13 inside the block: both projects change the contract together and bump the version.

<!-- BYDMATE-LINK-CONTRACT v1.1 BEGIN: identical in both plans; change it only as LP.13 says -->

**Status.** Normative. BYDMate Link Protocol, version 1.1, 2026-12-25.

**Scope.**
- This contract is the only interface between two separately built applications:
  - the **phone app**, BYDMate Link;
  - the **car app**, BYDMate on the head unit.
- It appears word for word in both projects' plans. Each project implements one role from it and relies on nothing else about the other project.
- Sections are numbered LP.1–LP.14 so that references stay the same in both plans.

**Conventions.**

| Notation | Meaning |
|---|---|
| MUST, MUST NOT, SHOULD, SHOULD NOT, MAY | As in RFC 2119 |
| `‖` | Byte concatenation |
| Text inside a crypto input | Its UTF-8 bytes, with no length prefix and no terminator |
| `u8`, `u32be`, `u64be` | Unsigned integers of 1, 4 and 8 bytes, big-endian |
| `b64u(x)` | Base64url without padding (RFC 4648 §5). Binary values inside JSON are always b64u strings. Receivers reject padding, white space, characters outside the alphabet, and a last character whose unused bits aren't zero. Each field has a fixed decoded length: ids 16 bytes, nonces 32, public keys 65, commitments and MACs 32. LP.4 and LP.5 say which error a wrong length gives |
| Characters | Unicode code points. Length limits count code points, and truncation never splits one |
| `SHA256(m)` | SHA-256 (32 bytes) |
| `HMAC(k, m)` | HMAC-SHA256 with key `k` over message `m` (32 bytes) |
| KiB | 1024 bytes |

### LP.1 Roles and terms

| Role | Application | Socket | Responsibilities |
|---|---|---|---|
| **Phone** | BYDMate Link, on the driver's Android phone | RFCOMM server | Holds the data: messages, calendars, contacts, calls. Executes actions. Enforces the write rules of LP.9 and the idempotency rules of LP.6 |
| **Car** | BYDMate, on the head unit | RFCOMM client | Decides what to ask for and when. Owns all assistant behavior and the user's assistant settings |

- A **pairing** binds one car to one phone with a 32-byte **pairing key** `K` (LP.4). In version 1 each side keeps one pairing; a new pairing replaces the old one.
- A **session** is one authenticated connection (LP.5). At most one session exists at a time.
- A **capability** is a named group of operations with its own integer version (LP.7).
- An **operation** is a request the car sends and the phone answers (LP.6, LP.9).
- A **push** is a message the phone sends on its own (LP.6, LP.9).

### LP.2 Transport

**T1: Bluetooth RFCOMM.** This is the normative transport.
- Service UUID `e994f3a6-cef3-4bbd-aff6-c0da9a08b8b8`, service name `BYDMate Link`.
- Only secure (authenticated and encrypted) sockets are used:
  - the phone listens with `listenUsingRfcommWithServiceRecord(name, uuid)`;
  - the car connects with `createRfcommSocketToServiceRecord(uuid)` on the bonded phone, after cancelling any discovery.
- The Bluetooth bond between car and phone is a precondition. This protocol neither creates nor changes it.

**T2: TCP, for development only.**
- Debug builds MAY offer it. Release builds MUST NOT.
- The phone listens on `127.0.0.1:47820`. A computer reaches it with `adb forward tcp:47820 tcp:47820`; an emulator on that computer reaches it at `10.0.2.2:47820`.
- Framing, pairing and security are exactly as on T1.
- Any app on the same phone can reach this port. Pairing still needs both users to compare the code.

**Connections.**
- The phone handles at most one connection that hasn't finished its handshake. When another one arrives:
  - from the paired car's Bluetooth address: the phone closes the older one and keeps the new one, unless the older one has sent `pair_start`;
  - otherwise: the phone closes the new one at once.
- While a pairing attempt runs, the car MUST NOT open another connection to the phone.
- Outside pairing mode, the phone MAY close at once any connection from a Bluetooth device other than the paired car.
- When a new connection finishes its handshake while a session exists, the phone sends `session.closing` (reason `replaced`) on the old session and closes it.
- A connection carries one byte stream in each direction. This contract defines everything on it.

### LP.3 Framing

**Frame.** `u32be length ‖ body`, where `body` is exactly `length` bytes.

**Plain frames** are used for pairing and the handshake (LP.4–LP.5).
- `body` is one UTF-8 JSON object.
- `length` MUST be 2–4096.

**Secure frames** are used after the handshake.
- `body = ciphertext ‖ tag`, from AES-256-GCM with a 16-byte tag.
- `length` counts the ciphertext and the tag: the plaintext length (with its type byte) plus 16. It MUST be 17–262,160, so the plaintext is at most 262,144 bytes (256 KiB).
- **Plaintext:** `u8 type ‖ payload`.
  - Type `0x01` is a message: the payload is one UTF-8 JSON object (LP.6).
  - Every other type is reserved. A side MUST NOT send a reserved type and MUST close the connection when it receives one. A later version may define new types; a side will send them only to a peer that declared support for them.
- **Keys:** car → phone frames use `k_cp`; phone → car frames use `k_pc` (LP.5).
- **Nonce:** 12 bytes, `u32be dir ‖ u64be seq`.
  - `dir` is 1 for car → phone and 2 for phone → car.
  - `seq` is 0 for the first secure frame in that direction and increases by exactly 1 per frame. It isn't transmitted: each side counts.
- **Additional authenticated data:** none.

**JSON.**
- Strict RFC 8259 JSON: UTF-8 without a byte-order mark, exactly one object, at most 16 levels of nesting.
- Invalid: duplicate keys (compared after unescaping), comments, trailing commas, single quotes, unquoted names, and unpaired surrogates (also as `\u` escapes). Lenient parsers accept some of these, so an implementation uses a parser that rejects them.
- Integers are written without a fraction or an exponent, within ±(2^53 − 1). A value such as `1.0` or `1e3` in an integer field is invalid for that field.
- Senders may order fields and use white space freely; receivers MUST NOT depend on either. The test vectors use compact JSON in the field order of this contract's tables.

**Violations.** A side closes the connection, without replying, when it receives:
- a length outside the allowed range;
- a tag that doesn't verify;
- invalid JSON;
- a plain frame after the switch to secure frames, or a secure frame before it;
- a message that breaks the envelope rules of LP.6.

There is no resynchronization; the car reconnects.

**Writing.** A side writes each frame whole, in one write, and never interleaves frames.

### LP.4 Pairing

Pairing creates `K`. It uses plain frames.

**Preconditions.**
- The phone's user started pairing mode in the phone app.
  - Pairing mode lasts 120 s. A connection accepted before then may finish its attempt.
  - It also ends after one attempt, successful or not. An attempt is a connection that sent `pair_start`; connections that close before that don't use it up.
  - Any bonded device that sends `pair_start` uses up the attempt; the user then starts pairing mode again. Version 1 accepts this.
- The car's user started pairing on the car and chose the phone.

**Identities and keys.**
- Each installation has a random 16-byte id: `car_id` or `phone_id`. It is created on first use and kept until the app's data is cleared.
- Each side has a display name of at most 40 characters: `car_name` or `phone_name`.
  - A sender truncates a longer name. A receiver truncates a longer name it receives, and doesn't reject it.
  - Names are labels. They aren't part of `T`; the code comparison is what authenticates the peer.
  - Before showing a peer's name, a side removes control characters (Unicode category Cc) and the bidirectional-formatting characters U+061C, U+200E, U+200F, U+202A–U+202E and U+2066–U+2069.
- Each side generates a fresh NIST P-256 key pair for every attempt.
  - Public keys are SEC1 uncompressed points: 65 bytes, `0x04 ‖ X ‖ Y`.
  - X and Y are each exactly 32 bytes, big-endian, padded with leading zero bytes.
  - On Android and Java, `getEncoded()` returns the X.509 form, not this one; implementations build the 65 bytes themselves.
  - A side MUST reject a public key that isn't a valid point on P-256: a length other than 65 bytes, a first byte other than `0x04`, a coordinate that isn't below the field prime, or a point that isn't on the curve. Some crypto libraries accept some of these keys, so a side checks every rule itself before it uses a key.
- Nonces `n_car` and `n_phone` are 32 bytes from a cryptographically secure random generator.

**Messages.** `t` is the message type.

| # | Direction | Message |
|---|---|---|
| 1 | car → phone | `{"t":"pair_start","proto":1,"car_id":b64u,"car_name":"…"}` |
| 2 | phone → car | `{"t":"pair_commit","phone_id":b64u,"phone_name":"…","commit":b64u(C)}`, or `{"t":"pair_refused","reason":"…"}` followed by closing |
| 3 | car → phone | `{"t":"pair_key","pk":b64u(pk_car),"nonce":b64u(n_car)}` |
| 4 | phone → car | `{"t":"pair_reveal","pk":b64u(pk_phone),"nonce":b64u(n_phone)}` |
| 5 | each side, after its user decides | `{"t":"pair_confirm","mac":b64u(M)}`, or `{"t":"pair_abort","reason":"…"}` followed by closing |

**Computation.**
- `C = SHA256("BYDMateLink v1 commit" ‖ pk_phone ‖ n_phone)`.
  - The phone sends `C` before it has seen `pk_car` or `n_car`.
  - After message 4, the car recomputes `C`. If it differs, the car sends `pair_abort` (`commit_mismatch`) and closes.
- `Z` = ECDH of the own private key with the peer's public key: the X coordinate of the shared point, always exactly 32 bytes, big-endian, padded with leading zero bytes.
- `T = SHA256("BYDMateLink v1 transcript" ‖ car_id ‖ phone_id ‖ pk_car ‖ pk_phone ‖ n_car ‖ n_phone)`.
  - Every input here is raw bytes: the ids are their 16 bytes, and keys and nonces as defined above.
  - b64u exists only inside JSON.
- `SAS = (u32be of the first 4 bytes of SHA256("BYDMateLink v1 sas" ‖ T)) mod 1000000`.
  - The four bytes are read as an unsigned number, 0–4,294,967,295. In Kotlin or Java, widen to `Long` and mask with `0xFFFFFFFF` before the modulo.
  - It is shown as six digits, with leading zeros, in two groups: `012 345`.
- `PRK = HMAC(n_car ‖ n_phone, Z)`.
- `K = HMAC(PRK, "BYDMateLink v1 pairing key" ‖ T ‖ 0x01)`.
  - This is HKDF-SHA256 (RFC 5869) with salt `n_car ‖ n_phone`, input `Z`, info `"BYDMateLink v1 pairing key" ‖ T`, and length 32.
- `M_car = HMAC(K, "BYDMateLink v1 confirm" ‖ 0x01 ‖ T)`.
- `M_phone = HMAC(K, "BYDMateLink v1 confirm" ‖ 0x02 ‖ T)`.
- **Two different single bytes.**
  - The `0x01` at the end of `K` (and of `k_cp` and `k_pc` in LP.5) is HKDF's block counter.
  - The `0x01` or `0x02` in `M_car` and `M_phone` is a role byte placed before `T`.
- Implementations compare `C` and every MAC in constant time.

**User confirmation.**
- After message 4, both sides show the SAS and the peer's display name, and ask their user to check that both screens show the same code.
- Each side MUST wait for an explicit confirmation by its own user. Nothing may confirm automatically.
- When its user confirms, a side sends `pair_confirm` with its own `M`. The two `pair_confirm` messages may cross in either order.
- When its user rejects, or 60 s pass after the code appeared without a decision, a side sends `pair_abort` (`user_rejected` or `timeout`) and closes.
- A side finishes when both of these hold:
  - its own user confirmed;
  - it received the peer's `pair_confirm`, and the `M` in it is correct.
- A `pair_confirm` that arrives before the side's own user has decided is checked at once and kept until the user decides.
- A wrong `M` → `pair_abort` (`bad_confirm`) and close.

**Finishing.**
- A side stores the following, replacing any earlier pairing, and stores nothing before:
  - `K`;
  - the peer's id and display name;
  - on T1, the peer's Bluetooth device address.
- The car then starts the handshake (LP.5) on the same connection.
- If the connection fails after one side has finished but before the other has, only one side holds the pairing. Its next handshake fails (LP.5), and the users pair again.

**Timing and errors.**
- Message 1 follows the first-message rule of LP.5. Messages 2–4 MUST each arrive within 10 s of the message before it.
- After message 4, each side waits at most 70 s, counted from message 4, for the peer's `pair_confirm` or `pair_abort`, however soon its own user decided.
- When a wait runs out, the waiting side sends `pair_abort` (`timeout`) and closes.
- These lead to `pair_abort` and closing:
  - an invalid public key, including a `pk` of the wrong length: `invalid_key`;
  - a `mac` of the wrong length: `bad_confirm`;
  - a message out of order, an unknown `t`, or any other missing or malformed field: `protocol_error`.
- `pair_refused` reasons: `not_in_pairing_mode`, `version`.
- `pair_abort` reasons: `commit_mismatch`, `invalid_key`, `user_rejected`, `timeout`, `bad_confirm`, `protocol_error`.

**Why this is safe (informative).**
- The phone commits to its key and nonce before it sees the car's.
- The car sends its own key and nonce before it sees the phone's.
- So a device in the middle can't steer both screens to the same code. It succeeds with probability 1 in 1,000,000 per attempt, and every attempt needs the user to start pairing on the phone.

### LP.5 Session handshake

Every connection to a paired phone starts with this handshake, over plain frames. So does the pairing connection after LP.4.

| # | Direction | Message |
|---|---|---|
| 1 | car → phone | `{"t":"auth_hello","proto":1,"car_id":b64u,"nonce":b64u(a)}`. `a` is 32 random bytes |
| 2 | phone → car | `{"t":"auth_challenge","phone_id":b64u,"nonce":b64u(b),"mac":b64u(P)}`. `b` is 32 random bytes; `P = HMAC(K, "BYDMateLink v1 auth phone" ‖ car_id ‖ phone_id ‖ a ‖ b)` |
| 3 | car → phone | `{"t":"auth_proof","mac":b64u(Q)}`, with `Q = HMAC(K, "BYDMateLink v1 auth car" ‖ car_id ‖ phone_id ‖ a ‖ b)` |
| 4 | phone → car | `{"t":"auth_ok"}` |

- **Step 2: the phone looks up the pairing for `car_id`.**
  - If there is none, it sends `{"t":"auth_fail","reason":"unknown_peer"}` and closes.
  - If it doesn't support `proto`, it sends `{"t":"auth_fail","reason":"version","supported":[1]}` and closes.
- **Step 3: the car checks the phone first.** It verifies that `phone_id` is its paired phone and that `P` is correct, before it sends anything else.
  - On failure it sends `{"t":"auth_fail","reason":"bad_proof"}` and closes.
  - The car never sends `Q` to a phone whose proof failed.
- **Step 4: the phone verifies `Q`.** On failure it sends `auth_fail` (`bad_proof`) and closes.
- **Switching to secure frames.** After `auth_ok`, both sides use secure frames with:
  - `k_cp = HMAC(K, "BYDMateLink v1 key c2p" ‖ a ‖ b ‖ 0x01)`;
  - `k_pc = HMAC(K, "BYDMateLink v1 key p2c" ‖ a ‖ b ‖ 0x01)`.

  This is HKDF-Expand with `K` as the pseudorandom key.
- **Deadlines.**
  - The first message on a connection, `pair_start` or `auth_hello`, MUST arrive within 5 s of the connection being established.
  - A connection that sent `pair_start` then follows the timers of LP.4 until its side finishes pairing.
  - The handshake MUST finish within 5 s: on a new connection, counted from when the connection is established; on the pairing connection, from when the side finished pairing.
  - When a deadline passes, the waiting side closes.
- **`auth_fail` reasons:** `unknown_peer`, `version`, `bad_proof`, `protocol_error`.
  - A `mac` of the wrong length is `bad_proof`.
  - A message out of order, an unknown `t`, or any other missing or malformed field is a `protocol_error`.
- **What the car does after a failed handshake:**
  - `unknown_peer` or `bad_proof`, sent or received: it stops connecting by itself and asks its user to pair again. The two pairings no longer match (LP.4, Finishing).
  - `version`: it stops connecting by itself until one of the apps is updated.
  - `protocol_error`, a closed connection or a missed deadline: it retries as LP.11 describes.
- **Key storage (informative).** Each side protects `K` with its platform key store, for example by encrypting it with a non-exportable key, and never stores `K` in plain form.
- **Known limit (informative).** Session keys come only from `K` and the two nonces, so there is no forward secrecy: whoever learns `K` later can decrypt recorded sessions. Version 1 accepts this.

### LP.6 Messages

Every secure frame of type `0x01` carries one JSON object:

| Field | Type | Present in | Meaning |
|---|---|---|---|
| `kind` | string | all | `request`, `response`, `error` or `push` |
| `id` | integer 1–2,147,483,647 | request, response, error | A side numbers its own requests from 1, increasing by 1. A response or error repeats the id of its request |
| `op` | string | request, push | Operation name `<capability>.<name>`, from `[a-z0-9_.]` |
| `body` | object | request, response, push | Parameters or result; `{}` when empty |
| `error` | object | error | `{"code":…,"message":…,"detail":{…},"retry_after_ms":…}`. Only `code` is required |

**Order.**
- The car's first secure message MUST be a `session.hello` request. The car sends nothing else until the response arrives.
- The phone sends no push before it has sent that response.

**Envelope violations.** The receiver closes the connection, without replying, when a message:
- has no valid `kind`, lacks a field that its `kind` requires, or has an `id` that isn't an integer from 1 to 2,147,483,647;
- is a request from the car other than `session.hello` before the hello response, or a second `session.hello`;
- reuses the `id` of a request that is still outstanding;
- is a response or error whose `id` matches no outstanding request.

**Replies.**
- Each request gets exactly one response or one error.
- Responses may come in any order.
- Pushes arrive in the order the phone generated them.
- A request that is slow to process MUST NOT hold up the reply to another request, or a push. A frame that is already being written is finished first; that doesn't count as holding up.

**Load.** The car keeps at most 8 requests outstanding. Beyond that, the phone MAY answer `busy`.

**Direction.** In version 1 only the car sends requests and only the phone sends pushes.
- A side answers a request it doesn't know with `unknown_op`.
- A side ignores a push it doesn't know.

**Unknown content.**
- Receivers MUST ignore unknown fields at every level.
- In a response or a push, an unknown value of an enumerated field MUST be treated as "other" and MUST NOT break processing.
- In a request, an enumeration value the phone doesn't know is `bad_request` with `detail.field`. The car sends only values defined for the capability version the phone reported. `session.settings` has its own rule.

**Fields.**
- Optional fields are omitted when they have no value. A receiver treats `null` as omitted.
- Fields marked **req** in LP.9 are always present.

**Size.**
- A list response that would exceed the frame limit is shortened to fit, by dropping whole entries from the end of the list. Its body then carries `"truncated": true`.
- A side that can't write for 10 s, because the peer isn't reading, MAY close the connection.

**Error codes** (`error.code`):

| Code | Meaning | What the car does |
|---|---|---|
| `bad_request` | Malformed or invalid body. `detail.field` names the field | Fix the request; don't retry |
| `unknown_op` | The phone doesn't know the operation | Don't retry |
| `unavailable` | The capability exists but can't be used now (turned off, no SIM, radio off, listener not connected). `detail.reason` says why | Retry later |
| `permission_missing` | A phone permission is missing. `detail.missing` lists names from LP.7 | Tell the user what to allow on the phone |
| `not_found` | The thread, event, calendar, contact or call doesn't exist (any more) | Don't retry |
| `not_allowed` | A rule of this contract refuses it. `detail.reason` names the rule | Don't retry. After reason `rate_limited`, the action may be offered again once `retry_after_ms` has passed |
| `busy` | Too many outstanding requests. `retry_after_ms` says when to retry | Retry after the delay |
| `failed` | Tried and failed. `detail.reason` says why | Depends on the reason |
| `outcome_unknown` | The phone can't tell whether a write happened: it's still running, it failed partway, or an earlier attempt with the same `op_key` was interrupted | Don't send it again as a new action; tell the user to check the phone. A later request with the same `op_key` returns the result once it is known |
| `internal` | Unexpected phone error. Never the answer to a write that has started: that is `outcome_unknown` | May retry once |

Unknown error codes are treated as `failed`.

**Idempotent writes.** Every operation marked **write** carries `op_key`.
- `op_key` is 1–64 characters from `[A-Za-z0-9._:-]`, one key for each action the user approved.
- The car MUST create a new key for each approved action, and MUST reuse that same key when it retries the action.
- Keys MUST never repeat. For example, use 128 random bits as b64u. A counter that restarts with the app is not enough.
- The car MUST NOT reuse a key for a request with different parameters, and MUST NOT retry a write more than 24 hours after its first attempt. The phone doesn't compare parameters.
- For a write, every error code other than `outcome_unknown` means that the phone is certain nothing changed.

The phone MUST handle a write in this order:
1. **Look up the key.** A write without a valid `op_key` is `bad_request`.
   - **Succeeded within 24 hours, for the same operation:** return the recorded body with `"replayed": true` added. No other check is made, nothing is done again, and the write limits don't count it.
   - **Started, with no recorded result:** answer `outcome_unknown` and do nothing. This covers an attempt still running, one that failed partway, and one cut off because the app was stopped.
   - **Recorded for a different operation:** answer `bad_request`.
   - **Not recorded:** continue.
2. **Check the request:** every refusal the phone can determine without acting, such as `bad_request`, `permission_missing`, `unavailable`, `not_found`, `not_allowed` and `busy`. A refused request gets its error, and the key isn't recorded.
3. **Record the key durably as started, then act.**
4. **On success,** record the response body and return it.
5. **On a failure the phone is certain changed nothing,** forget the key and answer the matching error. The car may retry with the same key, and the phone then acts again.
6. **In every other case,** keep the key as started and answer `outcome_unknown`. If the attempt later finishes, later requests with that key get its recorded result.

### LP.7 Versions and capabilities

**Versions.**
- The protocol's major version is `1`. It is carried as `proto` in `pair_start` and `auth_hello`.
- A breaking change creates version 2. During a transition, an app supports both versions.
- The minor version is `proto_minor` in `session.hello`; it is `1` for this document. Minor versions only add things.

**Capabilities.**
- This version defines seven capabilities: `messages`, `sms`, `contacts`, `calendar`, `calls`, `call_log` and `call_control`. `messages` is at version 2; the others are at version 1.
- The `session` operations always exist and aren't listed as a capability.
- The phone reports each capability as `{"version":…,"state":…,"missing":[…]}`. The `state` is one of:
  - `ready`: usable;
  - `needs_permission`: `missing` lists what the user must allow;
  - `disabled`: turned off by the user on the phone;
  - `unsupported`: not possible on this phone, for example without telephony.
- A capability that isn't listed counts as `unsupported`.
- The car MUST use only operations of capabilities in state `ready`. Other calls are answered with `permission_missing` or `unavailable`.

**Permission names** used in `missing`: `notification_access`, `calendar`, `contacts`, `sms`, `call_log`, `phone_state`, `answer_calls`.
- The phone lists what its chosen method for the capability needs.
- When Android won't let the phone app hold a permission at all, the capability still reports `needs_permission` with that name. The car tells its user to open the phone app, which explains it.
- One more name, `voice_notes`, is used only in `detail.missing` of a `messages.media` error: the user hasn't given the phone app access to the messaging app's voice notes. It never makes a capability `needs_permission`.

**Compatible changes.** A minor version or a capability version may add:
- optional request fields whose default keeps the old behavior;
- response or push fields;
- operations, pushes, capabilities, error codes, enumeration values and setting keys.

**Never within version 1:**
- removing or renaming a field;
- changing a field's type or meaning;
- making an optional request field required.

**Capability versions.** A capability's version increases with each compatible change to it. A car that knows version N works with a phone that reports a higher one.

### LP.8 Data conventions

**Time.**
- Times (`…_ms`) are Unix epoch milliseconds (UTC), as JSON integers.
- Durations are integers: `…_s` in seconds, `…_min` in minutes.
- Time zones are IANA ids, for example `Europe/Amsterdam`.
- **All-day events.** `all_day` is `true`, and `begin_ms` and `end_ms` are UTC midnights; the end is exclusive. They name dates, not instants, and the car shows them as dates.
- **Matching a time window** `[from_ms, to_ms)` in a time zone (`calendar.events`):
  - A timed item matches when `begin_ms < to_ms`, and either `end_ms > from_ms`, or `end_ms == begin_ms` and `begin_ms >= from_ms`.
  - An all-day item matches when any of its dates lies from the local date of `from_ms` to the local date of `to_ms − 1`, inclusive, in that time zone.

**Ids.**
- These ids are opaque strings of at most 128 characters: `thread_id`, `event_id`, `calendar_id`, `call_id`, `contact_id`, `media_id`.
- The car MUST NOT interpret them.
- They can change over time, for example after a calendar sync. An operation with an outdated id answers `not_found`.
- `thread_id` is derived from the conversation, so it stays the same across sessions and app restarts.

**Phone numbers.**
- `number` is the number as the phone stores it, at most 40 characters.
- `e164` is the E.164 form, present when the phone can normalize the number (it uses the SIM or network country).
- A number in a request may contain spaces and the characters `-`, `.`, `(`, `)` and `/`. The phone removes them. What remains MUST be an optional leading `+` and 3–20 digits; otherwise the answer is `bad_request`.

**Text limits.**
- In what the phone sends, it truncates longer values and adds `"truncated": true` to the object that holds them. Any object may carry this field.
- In a request, a longer value of the same kind is `bad_request` with `detail.field`.
- Other request limits: `query` 80 characters, `rrule` 200 characters, `numbers` at most 5 entries, `calendar_ids` at most 50 entries.

| Field | Limit (characters) |
|---|---|
| Person and contact names | 80 |
| Calendar names | 80 |
| App labels | 40 |
| Group titles | 120 |
| Event titles | 200 |
| Locations | 300 |
| Event notes (the description) | 2,000 |
| Message text, per message | 2,000 |

Text is otherwise sent as it is. The car sanitizes it before showing or using it.

**Enumerations** are lowercase strings.

**Number matching** (used by `messages.routes` and `contacts.lookup`). Two numbers match when any of these holds:
- their E.164 forms are equal;
- one of them has no E.164 form, both have at least 9 digits, and their last 9 digits are equal;
- their digits, ignoring every other character, are equal.

**Name normalization** (used by `messages.routes`), in this order:
1. Unicode NFKC.
2. Lowercase, root locale.
3. Trim.
4. Collapse each run of white space to one space.

### LP.9 Operations

**Notation.**
- `→` is the request body and `←` the response body.
- **req** marks a required field; `[x]` is the default when a field is omitted.
- **write** marks an operation that carries `op_key` (LP.6).
- (*n* s) is the phone's deadline.

**Deadlines.**
- The phone MUST answer within the deadline.
- If the phone can't finish in time:
  - a write answers `outcome_unknown`;
  - any other operation answers `failed` with `detail.reason` `timeout`;
  - an operation that defines a partial result returns it instead.
- The car SHOULD wait the deadline plus 2 s before it gives up.
- When the car gives up on a write, the outcome is unknown. The car MUST NOT replace the write with a different action, and any retry uses the same `op_key`.
- Giving up doesn't end a request. It stays outstanding, and counts toward the limit of 8, until its response arrives or the connection closes. A response that arrives after the car gave up is discarded without error.

**Write limits.** These protect the driver's contacts if the car is ever misled into sending.
- The phone acts on at most 20 `messages.reply` and 10 `sms.send` requests in any 10 minutes. Each operation has its own count, over a sliding window.
- What counts: every request that passed the checks (LP.6, step 2) and was recorded as started, whatever its result. Replays don't count.
- Beyond the limit, the phone answers `not_allowed` with reason `rate_limited`, and `retry_after_ms`: the time until the oldest counted request leaves the window.
- The counts may be kept in memory only.

#### session: always available

**`session.hello`** (5 s)
- → `{"car_app" req, "car_version" req, "proto_minor" req, "car_name"}`
- ← fields:
  - **req:** `phone_app`, `phone_version`, `proto_minor`, `android_sdk`, `now_ms`, `tz`;
  - `device` (optional);
  - **req** `capabilities`: `{name: {"version","state","missing"}}`;
  - **req** `setup`: `{"auto_start":bool,"notification_access":bool}`.
    - `auto_start`: the phone can start listening by itself when the car connects (LP.11). When it is `false`, the car tells its user to open the phone app and finish its setup.
    - `notification_access`: the phone app may read notifications.
- `car_app`, `car_version`, `car_name`, `phone_app`, `phone_version` and `device` are strings of at most 40 characters: app names, display versions and a device model. `android_sdk` is an integer. Neither side interprets the other's version string.
- When a call is ringing or active, the phone sends `calls.state` right after this response.
- If the car gets an error instead of this response, it closes the connection and retries as LP.11 describes.

**`session.status`** (5 s) → `{}` ← the same fields as the `session.hello` response.

**`session.ping`** (2 s) → `{}` ← `{"now_ms" req, "tz" req}`.

**`session.settings`** (5 s) → `{"values" req: {key: value}}` ← `{"applied" req: [keys], "ignored" req: [keys]}`
- Keys are listed in LP.10.
- The phone stores applied values durably. They also apply while no session exists.
- Unknown keys and invalid values are ignored and listed in `ignored`.

**`session.unpair`** (5 s) → `{}` ← `{}`
- The phone deletes its pairing, answers, then closes the connection without `session.closing`.

**push `session.changed`** `{}`
- A capability state or setup flag changed. The car SHOULD call `session.status`.

**push `session.closing`** `{"reason" req: "replaced"|"unpaired"|"shutdown"}`
- Sent before the phone closes a session deliberately. `unpaired` means the phone's user removed the pairing on the phone.
- Not sent before the `session.hello` response, or after `session.unpair`: then the phone just closes.
- What the car does:
  - after `replaced`, it carries on with its newer connection;
  - after `shutdown`, it reconnects as LP.11 describes;
  - after `unpaired`, it deletes its pairing and asks its user to pair again.

#### messages: capability `messages`, version 2

**What the phone captures.**
- Only notifications from apps in the `messages.apps` allowlist (LP.10).
- Only conversation notifications: messaging-style notifications, or notifications in the message category.
- Never group-summary notifications, and never messages the user wrote.
- The phone sends nothing from notifications of other apps.

**Thread object.**

```
{"thread_id" req, "app" req (package name), "app_label" req, "group" req (bool),
 "title" req (the group title, or the other person's name),
 "sender": {"name", "number", "e164"}  (one-to-one threads, when known),
 "messages" req: [{"ts_ms" req, "from" req (sender name), "text" req, "truncated", "media"}],
 "can_reply" req (bool), "can_mark_read" req (bool)}
```

**Media object** (`media` in a message, since capability version 2):

```
{"media_id" req, "kind" req: "image"|"audio"|"other", "mime", "duration_ms"}
```

- Present when the message is, or carries, a picture or a sound recording such as a voice message. `text` stays as the notification shows it and may be empty or a placeholder like "Photo".
- `mime` and `duration_ms` are present when the phone knows them at that moment.
- `media` says that the message has media, not that the bytes are available; `messages.media` answers that.
- `media` isn't part of a message's identity. The phone doesn't push a message again because its media became available later.
- A `media_id` always names the same bytes. It is valid until the session ends; the phone may forget it earlier, but not within 15 minutes of sending it.

**push `messages.posted`** `{"thread" req: thread}`
- Sent when a captured notification shows messages that haven't been sent to the car in this session. `messages` holds only those new messages, oldest first.
- A message is identified by its thread, `ts_ms` and text. Two messages with the same `ts_ms` and different text are different messages.
- Within a session the phone doesn't push the same message twice.
- The car de-duplicates with the same identity, across sessions and against `messages.active`.

**push `messages.removed`** `{"thread_id" req, "reason" req: "read"|"dismissed"|"replied"|"other"}`
- The thread's notification left the phone's notification list.
- Reasons; when several apply, the first in this list wins:
  1. `replied`: it went away within 10 s after a successful `messages.reply` from the car for this thread;
  2. `read`: the user tapped the notification, the app removed it (usually because the chat was read), or the car called `messages.mark_read`;
  3. `dismissed`: the user swiped it away;
  4. `other`: anything else.

**`messages.active`** (3 s) → `{"max_age_min" [15], 1–1440}` ← `{"threads" req: [thread]}`
- Returns the threads whose notification still shows and whose newest message is at most `max_age_min` old, with all their visible messages.
- The car calls it after `session.hello` to catch up.
- It may return messages that were already pushed. The messages it returns count as sent, so they aren't pushed afterwards.

**`messages.reply`** (8 s, **write**) → `{"op_key" req, "thread_id" req, "text" req (1–2000)}` ← `{"status" req: "sent"}`
- The phone sends `text` through the thread's reply action: the one in an active notification, or a saved reply link (LP.10).
- "Sent" means the phone handed the text to the messaging app. It can't confirm delivery.
- Errors:
  - `not_found`: the phone doesn't know the thread: it has neither a notification nor a saved link for it, or the link expired;
  - `not_allowed` with reason `no_reply_action`: the thread is known, but it has no usable reply action;
  - `failed` with reason `link_rejected`: the app refused a saved link, and the phone dropped that link;
  - `not_allowed` with reason `rate_limited` (write limits, above).

**`messages.mark_read`** (3 s) → `{"thread_id" req}` ← `{}`
- Errors: `not_found`; `not_allowed` with reason `no_mark_read_action`.

**`messages.routes`** (3 s) → `{"name", "numbers": […]}` (at least one of the two) ← `{"routes" req: [{"thread_id" req, "app" req, "app_label" req, "kind" req: "active"|"saved", "match" req: "number"|"name", "age_min" req}]}`
- Lists the one-to-one threads through which a new message can reach this person: an active notification with a reply action, or a saved reply link.
- **Matching:**
  - a thread that has a number matches by number (LP.8);
  - a thread without a number matches when its name equals `name` exactly after normalization (LP.8).
- Group threads are never returned.
- Sorted by `age_min`, newest first.

**`messages.media`** (8 s, since capability version 2) → `{"media_id" req, "offset" [0], "max_bytes" [131072], 1–131072}` ← `{"media_id" req, "kind" req, "mime" req, "total_bytes" req, "offset" req, "data" req, "duration_ms"}`
- Returns one part of the media: `data` is the b64u of the bytes from `offset`, at most `max_bytes` of them. The phone may return fewer, but at least one.
- The car asks for the next part at `offset` plus the number of bytes received, until it has `total_bytes`. It has at most one `messages.media` request outstanding.
- Images are JPEG, PNG or WebP, at most 1,048,576 bytes and at most 1,600 pixels on the longest side. The phone scales a larger one down.
- Audio is sent in the format in which the messaging app stored it (for example `audio/ogg` with Opus), at most 4,194,304 bytes.
- Errors:
  - `bad_request` (field `media_id`, `offset` or `max_bytes`); an `offset` at or beyond `total_bytes` is one;
  - `not_found`: the phone doesn't know this `media_id` (any more), or can't tell which recording belongs to the message;
  - `unavailable` with reason `media_pending`, and `retry_after_ms`: the messaging app hasn't stored the media yet. The car may retry for at most 20 s;
  - `permission_missing` with `voice_notes`;
  - `not_allowed` with reason `media_too_large`;
  - `failed` with reason `media_unreadable`.

**`messages.apps`** (3 s) → `{}` ← `{"apps" req: [{"app" req, "app_label" req, "installed" req, "allowed" req}]}`
- The messaging apps the phone knows, for the car's settings.

#### sms: capability `sms`, version 1

**`sms.send`** (20 s, **write**) → `{"op_key" req, "number" req, "text" req (1–2000)}` ← `{"status" req: "sent"|"submitted", "parts" req}`
- `number` follows LP.8.
- Sent from the phone's default SMS subscription. Long text is sent as a multipart message. Android records it in the phone's SMS history.
- `sent`: the radio confirmed every part.
- `submitted`: the text was handed to the radio, but no confirmation arrived within 15 s. This is the partial result.
- Errors:
  - `bad_request` (field `number` or `text`);
  - `unavailable` with reason `no_sim` or `radio_off`;
  - `failed` with reason `radio_error`, only when the radio refused every part;
  - `outcome_unknown` when some parts were sent and others failed;
  - `not_allowed` with reason `rate_limited` (write limits, above).

#### contacts: capability `contacts`, version 1

**`contacts.lookup`** (3 s) → `{"name" or "number" (exactly one), "limit" [5], 1–10}` ← `{"contacts" req: [{"contact_id" req, "name" req, "numbers" req: [{"number" req, "e164", "type" req: "mobile"|"home"|"work"|"other", "primary" req}]}]}`
- Returns only contacts with at least one phone number.
- **By name:** a contact matches when every word of the query begins a word of its display name, ignoring case and accents. Results are ordered:
  1. display name equal to the query;
  2. first word equal to the query's first word;
  3. the rest.

  Alphabetical within each group.
- **By number:** number matching, LP.8.
- Never returns email addresses, postal addresses, photos, notes or any other field.

#### calendar: capability `calendar`, version 1

**Calendar object.** `{"calendar_id" req, "name" req, "account_name" req, "account_type" req, "color", "writable" req, "visible" req, "primary" req}`
- `account_type` is the Android account type, for example `com.google`.
- `account_name` is for display on the car's settings screens only.
- `color` is `"#RRGGBB"`.

**Event object** (one occurrence):

```
{"event_id" req, "calendar_id" req, "title" req, "begin_ms" req, "end_ms" req, "all_day" req, "tz",
 "location", "online" req (bool),
 "status" req: "confirmed"|"tentative"|"cancelled",
 "self_status" req: "organizer"|"accepted"|"tentative"|"declined"|"invited"|"none",
 "organizer": {"name", "self" req},
 "attendees" req: [{"name", "self" req, "status" req: "accepted"|"tentative"|"declined"|"invited"|"none",
                   "contact": {"contact_id" req, "name" req, "numbers" req: [number objects as in contacts.lookup]}}],
 "attendee_count" req, "recurring" req, "rrule", "availability" req: "busy"|"free"|"tentative",
 "alert_min", "kind" req: "event"|"reminder", "has_notes" req, "notes"}
```

- An occurrence is identified by `event_id` plus `begin_ms`. Other operations refer to it with `event_id` and `instance_begin_ms` = `begin_ms`.
- `attendees` lists at most 10 people other than the user. `attendee_count` counts everyone except the user.
- `contact` is present when an attendee is a phone contact with a number.
- `online` is true when the location or the description contains a meeting link or a meeting-service name. The phone's list covers at least Microsoft Teams, Google Meet, Zoom and Webex.
- `rrule` is the series' rule as the calendar stores it, present for repeating items. The car edits only rules that fit the subset of `calendar.create`.
- `kind` is `reminder` for items created with `kind: "reminder"`. If a sync service removes the phone's mark, the item is reported as `event`.
- `notes` is the description, sent only when requested.
- Never sent: attendee or organizer email addresses.

**`calendar.calendars`** (3 s) → `{}` ← `{"calendars" req: [calendar]}`

**`calendar.events`** (6 s) → `{"from_ms" req, "to_ms" req, "tz", "calendar_ids", "query", "kind", "limit" [50], 1–200}` ← `{"events" req: [event], "truncated" req}`
- Returns the occurrences that match the window `[from_ms, to_ms)` as LP.8 defines it. All-day events match by the local dates of the window in `tz`; the default is the phone's time zone.
- The window is at most 31 days; a longer one is `bad_request`.
- `calendar_ids` limits the calendars. Default: the calendars visible on the phone.
- `query` matches the title, the location or an attendee name, as a case-insensitive substring.
- `kind` (`event` or `reminder`) limits the result to that kind.
- `limit` applies after every filter.
- Sorted by `begin_ms`, then title.
- Cancelled and declined occurrences are included, with their status; the car filters them.
- `notes` are never included.

**`calendar.event`** (4 s) → `{"event_id" req, "instance_begin_ms", "notes" [false]}` ← `{"event" req: event}`
- With `instance_begin_ms`: that occurrence.
- Without it: the next occurrence at or after now, or the last occurrence when none is ahead.

**`calendar.create`** (8 s, **write**) → `{"op_key" req, "calendar_id" req, "title" req (1–200), "begin_ms" req, "end_ms" req, "all_day" [false], "tz" req, "location", "rrule", "alert_min", "availability" ["busy"], "kind" ["event"], "description"}` ← `{"event_id" req}`
- **Times.**
  - `end_ms` must be at least `begin_ms`.
  - Equal values make a point-in-time item. The phone stores it with zero length, or, where the calendar doesn't allow that, with the shortest length it allows, at most 1 minute.
  - For all-day items, `begin_ms` and `end_ms` MUST be UTC midnights with `end_ms` after `begin_ms`, and `tz` is ignored (LP.8).
- **`alert_min`:** 0–40320. Omitted means no alert.
- **`rrule`** (RFC 5545, without the `RRULE:` prefix; parts separated by `;`, in any order) is limited to:
  - `FREQ` = `DAILY`, `WEEKLY`, `MONTHLY` or `YEARLY`;
  - optional `INTERVAL`, 1–99;
  - optional `BYDAY`, with `WEEKLY` only: a comma-separated list of `MO`, `TU`, `WE`, `TH`, `FR`, `SA` and `SU`, each at most once, without numbers;
  - optional `BYMONTHDAY`, with `MONTHLY` only: one day, 1–31;
  - at most one of `COUNT` (1–999) or `UNTIL`: `YYYYMMDD` for all-day items, otherwise `YYYYMMDDTHHMMSSZ` in UTC.

  Names and values are uppercase. `BYDAY` MUST include the weekday of the start, and `BYMONTHDAY` MUST equal the day of the start: in `tz`, or the date itself for all-day items. Anything else is `bad_request`. The series starts at `begin_ms` in `tz`.
- **One step.** The phone writes the item and its alert together where the calendar allows it. A failure that may have left part of the item is answered `outcome_unknown` (LP.6).
- **Errors:** `not_found` (calendar); `not_allowed` with reason `read_only_calendar`; `bad_request`.

**`calendar.update`** (8 s, **write**) → `{"op_key" req, "event_id" req, "scope" req: "this"|"all", "instance_begin_ms" req, "set": {"title", "begin_ms", "end_ms", "all_day", "tz", "location", "alert_min", "availability", "description", "rrule"}, "clear": ["location"|"alert_min"|"description"]}` ← `{"event_id" req}`
- `instance_begin_ms` names the occurrence the user is looking at. If it isn't an occurrence of the event, the answer is `not_found`.
- At least one of `set` and `clear` is present. `clear` removes the listed fields. A field may not be both set and cleared.
- `begin_ms` and `end_ms` are set together or not at all.
- The rules of `calendar.create` apply to the item as it will be after the change.
- `all_day` and `tz` can be set only on an event that doesn't repeat.
- On a repeating event:
  - `this` changes one occurrence. The returned `event_id` identifies that changed occurrence from now on. `rrule` can't be set.
  - `all` changes the series. Its rule stays unless `set` has `rrule`.
  - With `all`, new `begin_ms` and `end_ms` are the new times of the named occurrence. The series moves by the difference between that occurrence's new and old local start, as clock time in the event's time zone, and every occurrence gets the new length.
  - With `all`, the new start must fall on the same local date as the named occurrence's old start; the end may fall on a later date. For an all-day series, only the length can change, so `begin_ms` stays as it was.
  - Anything else is `bad_request`. To move a series to another day, the car deletes it and creates a new one.
- On a single event, `this` and `all` are the same, and setting `rrule` makes the event repeat.
- A repeat is ended by setting a rule with `UNTIL`, or removed by deleting the series and creating a single item.

**`calendar.delete`** (8 s, **write**) → `{"op_key" req, "event_id" req, "scope" req: "this"|"all", "instance_begin_ms" (req when scope is "this")}` ← `{}`
- An `instance_begin_ms` that isn't an occurrence of the event answers `not_found`.

**Write rules the phone enforces on update and delete.** It answers `not_allowed` with the first reason that applies, in this order:
1. `read_only_calendar`, when the calendar isn't writable;
2. `not_organizer`, when the user isn't the organizer;
3. `has_attendees`, when the event has attendees other than the user.

**push `calendar.changed`** `{}`
- Calendar data on the phone changed.
- Sent only during a session, at most once per 10 s. After the last change, one push always follows within 10 s.

#### calls: capability `calls`, version 1

The phone's call state. This capability has pushes only.

**push `calls.state`** `{"state" req: "idle"|"ringing"|"offhook", "number", "e164", "name", "contact_id", "ts_ms" req}`
- Sent on every change of the phone's call state:
  - `ringing`: an incoming call rings, with the caller when known;
  - `offhook`: a call is active or being dialed;
  - `idle`: no call.

**push `calls.missed`** `{"number", "e164", "name", "contact_id", "ts_ms" req}`
- An incoming call stopped ringing without being answered.
- Not sent for calls declined through `call_control.decline`.
- The caller fields in `calls.state` and `calls.missed` are present only when the phone can see them. Android limits caller details for apps that aren't the phone's dialer.
- `calls.missed` may arrive before the call appears in `call_log.query`.
- Calls inside messaging apps, such as WhatsApp calls, aren't covered.

#### call_log: capability `call_log`, version 1

**`call_log.query`** (3 s) → `{"types" [["missed"]] (any of "missed", "incoming", "outgoing", "rejected"), "limit" [20], 1–50, "since_ms"}` ← `{"calls" req: [{"call_id" req, "type" req, "number", "e164", "name", "contact_id", "ts_ms" req, "duration_s" req, "new" req}]}`
- Newest first.
- `number` is omitted for hidden numbers.
- `name` is the contact name on the phone, when there is one.
- `new` is the phone's "not yet seen" flag.
- This capability is separate because Android may not let an app installed outside an app store read the call log. The car then uses another source.

#### call_control: capability `call_control`, version 1

| Operation | Deadline | Body | Effect | Errors |
|---|---|---|---|---|
| `call_control.answer` | 3 s | `{}` ← `{}` | Answers the ringing call | `not_found` (nothing ringing), `failed` |
| `call_control.decline` | 3 s | `{}` ← `{}` | Declines the ringing call | `not_found` (nothing ringing), `failed` |
| `call_control.hangup` | 3 s | `{}` ← `{}` | Ends the active call | `not_found` (no active call), `failed` |

### LP.10 Settings keys (`session.settings`)

| Key | Type and range | Phone default | Effect on the phone |
|---|---|---|---|
| `messages.apps` | Array of at most 20 package names | The six apps below | Capture allowlist |
| `messages.saved_links` | Boolean | `true` | Keep the reply action of one-to-one threads after their notification is gone (a saved reply link) |
| `messages.saved_link_days` | Integer 1–30 | `7` | How long a saved reply link is kept |

The default allowlist:
- `com.whatsapp` (WhatsApp);
- `com.whatsapp.w4b` (WhatsApp Business);
- `com.google.android.apps.messaging` (Google Messages);
- `com.samsung.android.messaging` (Samsung Messages);
- `org.thoughtcrime.securesms` (Signal);
- `org.telegram.messenger` (Telegram).

### LP.11 Timing and reachability

- **Phone reachability.**
  - While the phone has a Bluetooth connection with the paired car (for example for calls or media audio), the phone MUST accept connections within 3 s of that connection starting. This holds when `setup.auto_start` is `true`.
  - In pairing mode, it accepts connections from any bonded device.
  - It also listens while its user has the phone app open and the car is connected.
  - At other times it doesn't listen.
  - The 3 s rule is verified by the phone project's device checks; LP.14 can't test it.
- **Car connection (informative).** The car connects when the paired phone's Bluetooth connection is up. It retries after 2, 5, 15 and 30 s, then every 60 s while the phone stays connected.
- **Liveness.**
  - The car sends `session.ping` whenever it has received nothing for 30 s. It closes the connection if nothing arrives within 10 s after a ping.
  - The phone sends no pings and runs no timers for liveness.
- **Clock.** `now_ms` and `tz` in `session.hello` and `session.ping` are the phone's clock and time zone. The car uses them for calendar and reminder times.
- **Push latency.** The phone SHOULD send `messages.posted` within 1 s, and `calls.state` within 0.5 s, of the event on the phone.

### LP.12 Data handling

**Phone.**
- Sends only what this contract defines, and only after `session.hello`.
- Stores on disk only:
  - the pairing, and its own id and name;
  - the settings;
  - the `op_key` journal: keys, operation names, states, times, and the small response bodies, which never contain message text;
  - content-free diagnostics (see Both).
- Never stores on disk: message text, message media, calendar data, call history or contact data.
- Keeps saved reply links in memory only.
- Never sends data defined here over a network. T2 is a local development connection.

**Car.**
- Keeps phone content (message text, message media, events, call history, contact details) in memory only. It never writes that content to storage, backups or logs.
- Shows `account_name` only on its settings screens.
- Never sends phone numbers, `account_name`, message media or ids from this contract to remote services.
- Sends names, titles and message text to remote services only as its user has chosen in its settings.

**Both.**
- Never log keys, nonces, MACs, message text or other content.
- Diagnostics record only operation names, event codes, counts, sizes, timings and error codes. Such content-free diagnostics MAY be stored on disk.

### LP.13 Change control

- This contract is identical in both plans. A change updates both plans together, including the version:
  - a minor version (1.1, 1.2…) for compatible changes (LP.7);
  - a major version for breaking changes.
- Each change is recorded in the table below.
- An implementation names the contract version it implements in its README, and sends its minor version as `proto_minor` in `session.hello`.
- Each plan states the SHA-256 of this block right after it. The hash covers the bytes from the first byte of the `BEGIN` line to the last byte of the `END` line, without a final line break, as UTF-8 with LF line endings. Equal hashes show that the copies are identical. Files that hold the block use LF line endings.

| Version | Date | Change |
|---|---|---|
| 1.0 | 2026-12-19 | First version |
| 1.1 | 2026-12-25 | `messages` version 2: the `media` object in a message, the operation `messages.media`, the permission name `voice_notes` |

### LP.14 Conformance

**Test vectors (normative).** Both implementations MUST reproduce every value below in their unit tests, and MUST reject every negative case as stated. Binary values are hex.

```text
Inputs
car_id = 000102030405060708090a0b0c0d0e0f
phone_id = 101112131415161718191a1b1c1d1e1f
car_key_seed = SHA-256 of UTF-8 text "BYDMateLink test vector car key"
phone_key_seed = SHA-256 of UTF-8 text "BYDMateLink test vector phone key"
d_car = 47f98adb05b3dead4bf17c513bd944bf69b6fea8fa368b77407b7a87a492609b
d_phone = 984507707ab87144070875c2f55eb8b9052a9ea79d6b2f6af3972788904e7ff6
n_car = 202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f
n_phone = 404142434445464748494a4b4c4d4e4f505152535455565758595a5b5c5d5e5f
a = 606162636465666768696a6b6c6d6e6f707172737475767778797a7b7c7d7e7f
b = 808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f
car_name = Test Car
phone_name = Test Phone
plaintext_1 = 01 || UTF-8 of (car -> phone, seq 0, key k_cp)
  {"kind":"request","id":1,"op":"session.hello","body":{"car_app":"BYDMate","car_version":"3.0.0","proto_minor":0,"car_name":"Test Car"}}
plaintext_2 = 01 || UTF-8 of (phone -> car, seq 0, key k_pc)
  {"kind":"response","id":1,"body":{"phone_app":"BYDMate Link","phone_version":"1.0.0","proto_minor":0,"android_sdk":36,"now_ms":1797638400000,"tz":"Europe/Amsterdam","capabilities":{"messages":{"version":1,"state":"ready"},"sms":{"version":1,"state":"ready"},"contacts":{"version":1,"state":"ready"},"calendar":{"version":1,"state":"ready"},"calls":{"version":1,"state":"ready"},"call_log":{"version":1,"state":"needs_permission","missing":["call_log"]},"call_control":{"version":1,"state":"needs_permission","missing":["answer_calls"]}},"setup":{"auto_start":true,"notification_access":true}}}
plaintext_3 = 01 || UTF-8 of (car -> phone, seq 1, key k_cp)
  {"kind":"request","id":2,"op":"session.ping","body":{}}
plaintext_4 = 01 || UTF-8 of (phone -> car, seq 1, key k_pc)
  {"kind":"response","id":2,"body":{"now_ms":1797638430000,"tz":"Europe/Amsterdam"}}
plaintext_5 = 01 || UTF-8 of (phone -> car, seq 2, key k_pc)
  {"kind":"push","op":"messages.posted","body":{"thread":{"thread_id":"t-7f3a","app":"com.whatsapp","app_label":"WhatsApp","group":false,"title":"Zoë","messages":[{"ts_ms":1797638460000,"from":"Zoë","text":"Bin gleich da 👋 – 10 min"}],"can_reply":true,"can_mark_read":true}}}
  Non-ASCII characters in plaintext_5: U+00EB (2 bytes c3 ab, twice), U+2013 EN DASH (3 bytes e2 80 93),
  U+1F44B (4 bytes f0 9f 91 8b); a plain space (0x20) sits on each side of the emoji and of the dash.
plaintext_5_hex = 017b226b696e64223a2270757368222c226f70223a226d657373616765732e70
                  6f73746564222c22626f6479223a7b22746872656164223a7b22746872656164
                  5f6964223a22742d37663361222c22617070223a22636f6d2e77686174736170
                  70222c226170705f6c6162656c223a225768617473417070222c2267726f7570
                  223a66616c73652c227469746c65223a225a6fc3ab222c226d65737361676573
                  223a5b7b2274735f6d73223a313739373633383436303030302c2266726f6d22
                  3a225a6fc3ab222c2274657874223a2242696e20676c6569636820646120f09f
                  918b20e28093203130206d696e227d5d2c2263616e5f7265706c79223a747275
                  652c2263616e5f6d61726b5f72656164223a747275657d7d7d

Outputs
pk_car = 047b22c8c5e71760c390ef510505bf8fd4862de1412c020110b3fdec28793bf5
         3d7db5f4c3928109fd7c730da664a3511caa3b73b908fe26975d4f6a572156d5
         bd
pk_phone = 047902e9029dfdf1000b550f790caa0d8814787e00c6383300f36fddda73a82d
           9db2518f92eced027f5a3da4ca9360c98c09ef650d5342db85468f370a4f0ceb
           28
C = 5c7e58924bd34e7b3530fb256bc6622de86c475fe740a80f729d8a2ed88c789c
Z = e62651cded87a17bd065424a1ca973e6dc0101a97bbc1df6773ad141d137538e
T = aa21e8002c5b23b3048f7d08540880e289e78034a52a74d62e4826e7d90a1f42
SAS = 793548
SAS_displayed = 793 548
SAS_u32 = f5cc188c (4123793548 decimal; >= 2^31: yes)
PRK = cb371033e860c19ec7b5f5ae714d9b3f148d3e4305f694d6e1c76f488a269e12
K = 906bc1880688b60189d85248d399d2cfc911ae154d60877e63e89a039f36e022
M_car = f6f26f207f91dc732c2532860f84f343d04162255748a4b5d5b61303c5d1fa29
M_phone = 4dd251a143da61fd9f3dd7f044b287420847b93e74e082f9f23dd6b66d8a63ab
P = 51b1df4639479fd56ac4085f62503dc954d5d7a005a66b7e887a5e99db5f4c17
Q = 10c5fee1674ab207c675de0c9fb0402da56f8978cccd0c14ca1f9e254a3eacd3
k_cp = e4f710f35dde183bebdcfcc77a29641b1ad3ea8a10d668e30f5b200053ca9d73
k_pc = 062c20628cd03b6906b398ea354e58ce3717d1f5298757e890071a73701484de
nonce_1 = 000000010000000000000000
frame_1 = 00000098dfc1fdff67aa7fee018371703dc8a44a7c643326646f5b75ebb251af
          b62631fa6fc84996de251c5c39420ac2a955e83e02bea437a657020ddfdc3034
          85100afa847a3405f921db61b3ba39548937de5590365b0d441d930c398d614f
          5fa1db5675e288fba274bdb31eda5f0f3672e7c648400c6235b322d02a283607
          28b0194709bdf8b7398d896f4b9c90b66455d1e22f13e8fe33d3d6a9
nonce_2 = 000000020000000000000000
frame_2 = 00000262d6f8b3bf8fa7268411dde5a91d781548d64a060457ecd72a05768637
          80a8c583aa9115a152ee124ffcb38a49918daad16a7b12564075af2d7979c4d9
          9adfab279a86590329036e44bd85ec9e21b42888a511bf5c9f993801d851ddbf
          aa09a2df284e00c0e9f9013676750fa67cdcc47ed5c745e93ab18a5895b6bb65
          0ce5bab8c096a50a4b7e3bd5adce2923ba85eb39ee32de63e63701fc37246c65
          dd4fcd2dc94340cc62a1a3b98317ccb5c5de93e8c26db2c4086a1bf4b0b1ffd2
          198705977b283d6219b70d9b7eae5c2493ddbbe94181f48e95b77c2939c81d66
          63d7fd86ce2eb08974449f4281afef902208f974b2592ee66cc7aa2a3071c8db
          c4e8f0f9b844e4f2651c37efa860f9c741067f878c524594bb2c909cfe14f313
          2706dbdaad788d33209eeab9fff5dc6cfcf76855cb926901b0271ee91c631352
          058b7a751abdbe45e6f199eb3be91650327ac7ba80eb8c8d307f57720f956a9c
          3075065a1efba395e4f93a09fecaf480be6f6e48e705058806fc312534fc2627
          5ab9946f953a559f50e1ee1a507b71f27b65976bca6ce31a6f231513249e6502
          3763dc19d9e92245e264a63272ca93fd78d57b84a3ea673845bd7f0d5fb0eb27
          17bf39cc81e7ed937ecaf46ad029eace85f11ada27ced085eb52dd71310028fd
          212ea2b1749d4a55de29c876609ae4eeece30f9bdf80dd17b917b4e9f8eb02f9
          18c301730132569530236723a7004ea6df10743f863338f82ad6635fc610c106
          04bc52914e11cb26b63337347d9cef91e2c50314e87e9fddb0fa38dfc238bb19
          beb09ad8b1a363af30fa6c32943f7f4385e327aad2d59f3b5dff5fac3393ea47
          de2872985cc4
nonce_3 = 000000010000000000000001
frame_3 = 000000487ad762e4ffb29b229f63b879885fea8f9b8d0ef4a5af5fb8280edbce
          c620247e0bd9cb8bd06403a7a76eb76e28fa9a6dc309914939ba4309d3476830
          4b2296fbbd2dc8ddb6b35092
nonce_4 = 000000020000000000000001
frame_4 = 000000630b86d74c026f8b2f59d2579ec208d63e66b0ed37a84abe9eb33e4f49
          fca36240a41e4154c38d5cfaa7663251aad2f069a6a540dd656118299fe66318
          71ac18abaf9093760cb5e71b4ca6f1dcfb4e38b42bb34bb895d4ee91982aa0a6
          bf45e00dddbd7b
nonce_5 = 000000020000000000000002
frame_5 = 00000129138a287e2cc3c832121cd9164a918509fc584f5b3979d354281bd47e
          55eb05433c1885f41806754ebf2f137afb6087ac0b3e356c9b56beba05c0a007
          31fc6929d412a782f154b767176a5901d13fe77881a91c6f603fb39777f4e837
          0cdc2c029d0a75c0b3dfe363a355c4a34803e50483629e922b68bd518749a554
          6c687356d7207b3f36c93d27cb78c0d1fa82477f93c79d1915a50be56d0ecad1
          0987c0f232ea80b3a750b6549bde9f0385b3a99d57c83f0ca535277f8d5d925d
          7b529b8435f7042ab7904a6eebe8e79ccf3e68d813bf38b435a89c3e67e6c80a
          63acc0619705f60da579dfe17b0899ad7143ef9b10bc2a0ba1608d74845c8076
          ce88c842a39e9b3f70b7bdce5b99bd991d98b6af6120611f70e005e9411464e2
          06cca6fb77fb50974f36d09adc
auth_hello_plain_frame = 000000747b2274223a22617574685f68656c6c6f222c2270726f746f223a312c
                         226361725f6964223a2241414543417751464267634943516f4c4441304f4477
                         222c226e6f6e6365223a22594746695932526c5a6d646f615770726247317562
                         334278636e4e3064585a3365486c3665337839666e38227d

SAS edge cases (SAS_u32 = first 4 bytes of SHA-256("BYDMateLink v1 sas" || T), unsigned big-endian;
SAS = SAS_u32 mod 1000000). Derived vectors: n_phone_k = SHA-256 of UTF-8 text
"BYDMateLink test vector sas nonce <k>" (k decimal); every other input as in the main vector.
C_k and T_k are the commitment and transcript hash computed with n_phone_k.
The main vector's SAS_u32 is >= 2^31, so it already covers the case SAS_u32 >= 2^31; no separate vector is needed.
(b) smallest k with SAS < 100000 (displayed form starts with 0)
k = 7
n_phone_k = 0c637c283a83f3c3eaaf322e76b3f6b11f21c77b5f3604e4db543c72e2b96a74
C_k = 5f3916ff6cd9bbf1db0a0b610b101de9ba2614f7fd4bd15be4b40f119063fadb
T_k = 72888b497ecee79bcba6f5b326c5b3c973d8f9b990c29e0d042fe405a3938732
SAS_u32_k = d9156428 (3642057768 decimal)
SAS_k = 057768
SAS_displayed_k = 057 768

Padding vectors (d_car as above; d_i = SHA-256 of UTF-8 text "BYDMateLink test vector padding key <i>", i decimal from 0)
(a) smallest i where Z = ECDH(d_car, pk(d_i)) starts with 0x00:
i = 85
d_i = 62574559ea160f63fbe34939f584f8b25c711a2b789460e4b6eb93cbc29c6236
pk_i = 046547079346f7b0fe5deae05e39cdb2e0247512caf8da67cb8affa0ba9ed87b
       6a12fc272472e16ae0c39dbe2a60d5544a29dc66d9e28823adce02789244252e
       06
Z_i = 00af0a91a60d8b04afe1561f6c42e81fb47b116a79b20c3b36a39639df7567e5
(b) smallest j where the X or Y coordinate of pk(d_j) starts with 0x00 (here: Y):
j = 6
d_j = 6520fbb6e3595f7f7900be01202c25a269883d23b0622cfeb9b12ac76e7421ca
pk_j = 04074c618139016b887510e1b95e3ca8b3d024abfb6ec03b84eb20b38d4eb9c9
       2900b83d365c14d5336ea54898d1d2139f7137b7fd9c8d60ea5bb4bf881bd655
       00
(c) smallest j where the X coordinate of pk(d_j) starts with 0x00:
j = 287
d_j = 506b17c565d0eafdb76a7436a4d903bbaf7412e2111c25cd1d982c0580d027b3
pk_j = 0400903ca9eda05037af7f306d966b2d049a5a320ee650e3663670ac8bbea3f9
       3dd2c90e4bcb049e3b91f90fa32a667978cebcd7b7c686570439f1501a3a069c
       47

Negative public keys (each MUST be rejected with invalid_key, LP.4)
(a) compressed form of pk_car (33 bytes, prefix 03 because Y of pk_car is odd):
key = 037b22c8c5e71760c390ef510505bf8fd4862de1412c020110b3fdec28793bf5
      3d
(b) pk_car without its 0x04 prefix (64 bytes):
key = 7b22c8c5e71760c390ef510505bf8fd4862de1412c020110b3fdec28793bf53d
      7db5f4c3928109fd7c730da664a3511caa3b73b908fe26975d4f6a572156d5bd
(c) 0x04 || p || Y of pk_car (X equals the field prime p, not a canonical coordinate):
key = 04ffffffff00000001000000000000000000000000ffffffffffffffffffffff
      ff7db5f4c3928109fd7c730da664a3511caa3b73b908fe26975d4f6a572156d5
      bd
(d) pk_car with its last byte XOR 0x01 (not on the curve):
key = 047b22c8c5e71760c390ef510505bf8fd4862de1412c020110b3fdec28793bf5
      3d7db5f4c3928109fd7c730da664a3511caa3b73b908fe26975d4f6a572156d5
      bc
(e) 0x04 followed by 64 zero bytes (not on the curve):
key = 0400000000000000000000000000000000000000000000000000000000000000
      0000000000000000000000000000000000000000000000000000000000000000
      00

Negative MACs
(a) P with its first byte XOR 0x01 -> the car answers auth_fail, reason bad_proof:
P_bad = 50b1df4639479fd56ac4085f62503dc954d5d7a005a66b7e887a5e99db5f4c17
(b) M_car with its first byte XOR 0x01 -> the phone answers pair_abort, reason bad_confirm:
M_car_bad = f7f26f207f91dc732c2532860f84f343d04162255748a4b5d5b61303c5d1fa29
```

**Phone-role tests.** The phone implementation's tests MUST show each of the following, with a scripted car:
1. Pairing with the vector inputs yields the vector values of `C`, `SAS`, `K` and `M_phone`. It accepts `M_car` and refuses a wrong one with `bad_confirm`, storing nothing.
2. Pairing mode:
   - pairing is refused with `not_in_pairing_mode` outside pairing mode;
   - pairing mode ends after one attempt;
   - a connection that closes before `pair_start` doesn't use up the attempt.
3. Each negative public-key vector leads to `invalid_key`.
4. After message 4, the phone waits up to 70 s for the car's `pair_confirm`, even when its own user confirmed at once.
5. Each of these closes the connection: a plain frame longer than 4096 bytes; JSON with a comment, a trailing comma or a duplicate key.
6. Handshake:
   - an unknown `car_id` leads to `unknown_peer`;
   - a wrong `Q` leads to `bad_proof`;
   - no secure frame is accepted before `auth_ok`;
   - the 5 s deadline closes the connection; on a pairing connection it counts from the end of pairing.
7. Each of these closes the connection: a secure frame with one flipped bit, a skipped or repeated frame, a reserved frame type, and each envelope violation of LP.6.
8. Unknown operations are answered with `unknown_op`. Unknown fields are ignored. Each request gets exactly one reply.
9. Idempotency:
   - a repeated `op_key` returns the first body with `"replayed": true` and doesn't act again;
   - a key that was started but not recorded returns `outcome_unknown`;
   - a write that fails partway, or whose outcome the phone can't determine, answers `outcome_unknown` and keeps the key;
   - a write the phone is certain changed nothing answers its error, and a retry with the same key acts;
   - a retry of a succeeded write is replayed even when its checks would now fail, for example because the event is gone or the write limit is reached;
   - reusing a key for another operation returns `bad_request`.
10. No push is sent before the `session.hello` response. After it, every end of a session by the phone for reason `replaced`, `unpaired` or `shutdown` is preceded by `session.closing`. Closes for violations, failed handshakes, stalled writes and `session.unpair` are not.
11. A new connection from the paired car replaces an older one that hasn't finished its handshake.
12. Every operation answers within its deadline, with a valid body or an error code from LP.6. A slow operation doesn't delay `call_control.answer` or `session.ping`.
13. The write limits answer `rate_limited` beyond the allowed count, per operation and over a sliding window; replays don't count.

**Car-role tests.** The car implementation's tests MUST show each of the following, with a scripted phone:
1. Pairing with the vector inputs yields the vector values of `SAS`, `K` and `M_car`. A reveal that doesn't match `C` leads to `commit_mismatch`.
2. A wrong phone proof `P` leads to `bad_proof`, `Q` is never sent, and the car stops connecting by itself.
3. `unknown_peer` stops automatic connecting and asks the user to pair again.
4. The secure-frame cases and the strict-JSON cases of phone-role tests 5 and 7.
5. Unknown pushes, fields and enumeration values are ignored. Unknown error codes are treated as `failed`.
6. A write that times out is retried only with the same `op_key`, or reported as unknown. It never gets a new key, and a key is never reused with other parameters.
7. Liveness: a ping after 30 s without traffic, and the connection closes 10 s after an unanswered ping.
8. `session.closing` with reason `unpaired` deletes the car's pairing.
9. A message delivered both by `messages.posted` and by `messages.active` is used once.
10. A response that arrives after the car gave up on its request is discarded, and the session stays open.

**Example session (normative).**
- Given the vector inputs, each implementation MUST accept every message its peer sends in this session, and MUST produce its own messages with the same fields and values.
- The JSON bytes of its messages may differ (LP.3). The frame bytes shown belong to the JSON shown.
- Plain frames are shown as their JSON, without the length prefix. One plain frame with its prefix is in the vectors.
- Secure frames are shown complete, in hex.

```text
car → phone: {"t":"pair_start","proto":1,"car_id":"AAECAwQFBgcICQoLDA0ODw","car_name":"Test Car"}
phone → car: {"t":"pair_commit","phone_id":"EBESExQVFhcYGRobHB0eHw","phone_name":"Test Phone","commit":"XH5YkkvTTns1MPsla8ZiLehsR1_nQKgPcp2KLtiMeJw"}
car → phone: {"t":"pair_key","pk":"BHsiyMXnF2DDkO9RBQW_j9SGLeFBLAIBELP97Ch5O_U9fbX0w5KBCf18cw2mZKNRHKo7c7kI_iaXXU9qVyFW1b0","nonce":"ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8"}
phone → car: {"t":"pair_reveal","pk":"BHkC6QKd_fEAC1UPeQyqDYgUeH4AxjgzAPNv3dpzqC2dslGPkuztAn9aPaTKk2DJjAnvZQ1TQtuFRo83Ck8M6yg","nonce":"QEFCQ0RFRkdISUpLTE1OT1BRUlNUVVZXWFlaW1xdXl8"}
(both screens show SAS 793 548; both users confirm)
car → phone: {"t":"pair_confirm","mac":"9vJvIH-R3HMsJTKGD4TzQ9BBYiVXSKS11bYTA8XR-ik"}
phone → car: {"t":"pair_confirm","mac":"TdJRoUPaYf2fPdfwRLKHQghHuT504IL58j3Wtm2KY6s"}
car → phone: {"t":"auth_hello","proto":1,"car_id":"AAECAwQFBgcICQoLDA0ODw","nonce":"YGFiY2RlZmdoaWprbG1ub3BxcnN0dXZ3eHl6e3x9fn8"}
phone → car: {"t":"auth_challenge","phone_id":"EBESExQVFhcYGRobHB0eHw","nonce":"gIGCg4SFhoeIiYqLjI2Oj5CRkpOUlZaXmJmam5ydnp8","mac":"UbHfRjlHn9VqxAhfYlA9yVTV16AFpmt-iHpemdtfTBc"}
car → phone: {"t":"auth_proof","mac":"EMX-4WdKsgfGdd4Mn7BALaVviXjMzQwUyh-eJUo-rNM"}
phone → car: {"t":"auth_ok"}
car → phone: secure frame 1, plaintext JSON:
  {"kind":"request","id":1,"op":"session.hello","body":{"car_app":"BYDMate","car_version":"3.0.0","proto_minor":0,"car_name":"Test Car"}}
  frame = 00000098dfc1fdff67aa7fee018371703dc8a44a7c643326646f5b75ebb251af
          b62631fa6fc84996de251c5c39420ac2a955e83e02bea437a657020ddfdc3034
          85100afa847a3405f921db61b3ba39548937de5590365b0d441d930c398d614f
          5fa1db5675e288fba274bdb31eda5f0f3672e7c648400c6235b322d02a283607
          28b0194709bdf8b7398d896f4b9c90b66455d1e22f13e8fe33d3d6a9
phone → car: secure frame 2, plaintext JSON:
  {"kind":"response","id":1,"body":{"phone_app":"BYDMate Link","phone_version":"1.0.0","proto_minor":0,"android_sdk":36,"now_ms":1797638400000,"tz":"Europe/Amsterdam","capabilities":{"messages":{"version":1,"state":"ready"},"sms":{"version":1,"state":"ready"},"contacts":{"version":1,"state":"ready"},"calendar":{"version":1,"state":"ready"},"calls":{"version":1,"state":"ready"},"call_log":{"version":1,"state":"needs_permission","missing":["call_log"]},"call_control":{"version":1,"state":"needs_permission","missing":["answer_calls"]}},"setup":{"auto_start":true,"notification_access":true}}}
  frame = 00000262d6f8b3bf8fa7268411dde5a91d781548d64a060457ecd72a05768637
          80a8c583aa9115a152ee124ffcb38a49918daad16a7b12564075af2d7979c4d9
          9adfab279a86590329036e44bd85ec9e21b42888a511bf5c9f993801d851ddbf
          aa09a2df284e00c0e9f9013676750fa67cdcc47ed5c745e93ab18a5895b6bb65
          0ce5bab8c096a50a4b7e3bd5adce2923ba85eb39ee32de63e63701fc37246c65
          dd4fcd2dc94340cc62a1a3b98317ccb5c5de93e8c26db2c4086a1bf4b0b1ffd2
          198705977b283d6219b70d9b7eae5c2493ddbbe94181f48e95b77c2939c81d66
          63d7fd86ce2eb08974449f4281afef902208f974b2592ee66cc7aa2a3071c8db
          c4e8f0f9b844e4f2651c37efa860f9c741067f878c524594bb2c909cfe14f313
          2706dbdaad788d33209eeab9fff5dc6cfcf76855cb926901b0271ee91c631352
          058b7a751abdbe45e6f199eb3be91650327ac7ba80eb8c8d307f57720f956a9c
          3075065a1efba395e4f93a09fecaf480be6f6e48e705058806fc312534fc2627
          5ab9946f953a559f50e1ee1a507b71f27b65976bca6ce31a6f231513249e6502
          3763dc19d9e92245e264a63272ca93fd78d57b84a3ea673845bd7f0d5fb0eb27
          17bf39cc81e7ed937ecaf46ad029eace85f11ada27ced085eb52dd71310028fd
          212ea2b1749d4a55de29c876609ae4eeece30f9bdf80dd17b917b4e9f8eb02f9
          18c301730132569530236723a7004ea6df10743f863338f82ad6635fc610c106
          04bc52914e11cb26b63337347d9cef91e2c50314e87e9fddb0fa38dfc238bb19
          beb09ad8b1a363af30fa6c32943f7f4385e327aad2d59f3b5dff5fac3393ea47
          de2872985cc4
car → phone: secure frame 3, plaintext JSON:
  {"kind":"request","id":2,"op":"session.ping","body":{}}
  frame = 000000487ad762e4ffb29b229f63b879885fea8f9b8d0ef4a5af5fb8280edbce
          c620247e0bd9cb8bd06403a7a76eb76e28fa9a6dc309914939ba4309d3476830
          4b2296fbbd2dc8ddb6b35092
phone → car: secure frame 4, plaintext JSON:
  {"kind":"response","id":2,"body":{"now_ms":1797638430000,"tz":"Europe/Amsterdam"}}
  frame = 000000630b86d74c026f8b2f59d2579ec208d63e66b0ed37a84abe9eb33e4f49
          fca36240a41e4154c38d5cfaa7663251aad2f069a6a540dd656118299fe66318
          71ac18abaf9093760cb5e71b4ca6f1dcfb4e38b42bb34bb895d4ee91982aa0a6
          bf45e00dddbd7b
phone → car: secure frame 5, plaintext JSON:
  {"kind":"push","op":"messages.posted","body":{"thread":{"thread_id":"t-7f3a","app":"com.whatsapp","app_label":"WhatsApp","group":false,"title":"Zoë","messages":[{"ts_ms":1797638460000,"from":"Zoë","text":"Bin gleich da 👋 – 10 min"}],"can_reply":true,"can_mark_read":true}}}
  frame = 00000129138a287e2cc3c832121cd9164a918509fc584f5b3979d354281bd47e
          55eb05433c1885f41806754ebf2f137afb6087ac0b3e356c9b56beba05c0a007
          31fc6929d412a782f154b767176a5901d13fe77881a91c6f603fb39777f4e837
          0cdc2c029d0a75c0b3dfe363a355c4a34803e50483629e922b68bd518749a554
          6c687356d7207b3f36c93d27cb78c0d1fa82477f93c79d1915a50be56d0ecad1
          0987c0f232ea80b3a750b6549bde9f0385b3a99d57c83f0ca535277f8d5d925d
          7b529b8435f7042ab7904a6eebe8e79ccf3e68d813bf38b435a89c3e67e6c80a
          63acc0619705f60da579dfe17b0899ad7143ef9b10bc2a0ba1608d74845c8076
          ce88c842a39e9b3f70b7bdce5b99bd991d98b6af6120611f70e005e9411464e2
          06cca6fb77fb50974f36d09adc
```

<!-- BYDMATE-LINK-CONTRACT v1.1 END -->

Contract block SHA-256 (LP.13): `fb83acd64a7a3ae89c38844653da55a7684760e1fc7818423f45095ee61dc4f5` (LF line endings; the block runs from the first byte of the BEGIN line to the last byte of the END line, with no final line break inside the hashed bytes).
