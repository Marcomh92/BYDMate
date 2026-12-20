---
description: Why the assistant keeps one append-only session per conversation and renews it with a handover note.
keywords: [agent, session, prefix-cache]
status: Accepted
related: [../features/ASSISTANT.md, ../ARCHITECTURE.md, 014-pending-surface-two-step-calling.md, 016-assistant-v2-harness.md, 017-opencode-go-and-chirp-tts.md]
---
# ADR-011 Append-only assistant session for prefix-cache validity

Status: Accepted

## Context

The owner asked for one conversation per session whose history never changes, so the LLM provider prefix cache stays valid. The previous design worked against that: retroactive tool-result compaction rewrote history mid-session and front-trim dropped old messages, so the cached prefix invalidated on exactly the long conversations where caching matters most.

## Decision

`assistant/core/ConversationStore.kt` keeps one session per conversation with append-only history (path amended: the v1 `agent/AgentOrchestrator.kt` was deleted by ADR-016; the v2 session lives in `assistant/core/ConversationStore.kt`):

- A per-message tool result is appended complete and never rewritten. (Amended by ADR-014: the former once-on-append 1,200-byte cap with `"truncated":true` is removed; the cap removal does not weaken append-only history.)
- Past `SESSION_MAX_BODY_BYTES = 60_000` or `SESSION_MAX_MESSAGES = 60` the session is renewed with a ≤400-char handover note instead of truncating. Renewal is deferred while a pending-surface lease is active (ADR-014).
- The whole dynamic system block is frozen at session start (`frozenSystem`), so both system messages are byte-stable for the session's life.
- The inactivity window (`session_resume_window_sec`, default 45 s, clamp 10–300) is judged at trigger time against the previous answer's completion.
- Amended by ADR-016 (AV-08/AV-15): the 60 KB / 60-message renewal becomes compaction at 40,000 bytes / 50 messages seeded with a digest, the frozen dynamic block becomes per-session System[0]+System[1] variants, and the 45 s resume window becomes the idle-minutes setting (default 10 min). Append-only history within a session is unchanged.

## Consequences

The cacheable prefix only grows inside a session; renewal starts a new prefix explicitly with the handover note as its seed. Cost: renewal discards detail beyond the handover note, and per-message cache breakpoints are deliberately deferred — measurement later, not in this change, decides whether they pay off (`cached_tokens` telemetry is not implemented).

## Compliance

No new car writes (DPP-002 untouched); read-only context tools only; no model/firmware branches (DPP-005).
