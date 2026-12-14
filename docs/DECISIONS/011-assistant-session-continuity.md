---
description: Why the assistant keeps one append-only session per conversation and renews it with a handover note.
keywords: [agent, session, prefix-cache]
status: Accepted
related: [../features/ASSISTANT.md, ../ARCHITECTURE.md]
---
# ADR-011 Append-only assistant session for prefix-cache validity

Status: Accepted

## Context

The owner asked for one conversation per session whose history never changes, so the LLM provider prefix cache stays valid. The previous design worked against that: retroactive tool-result compaction rewrote history mid-session and front-trim dropped old messages, so the cached prefix invalidated on exactly the long conversations where caching matters most.

## Decision

`agent/AgentOrchestrator.kt` keeps one session per conversation with append-only history:

- A per-message tool result is capped once on append (`TOOL_RESULT_APPEND_CAP_BYTES = 1_200`, valid JSON, `"truncated":true`, `charge_note`/`ok` kept first) and never rewritten.
- Past `SESSION_MAX_BODY_BYTES = 60_000` or `SESSION_MAX_MESSAGES = 60` the session is renewed with a ≤400-char handover note instead of truncating.
- The whole dynamic system block is frozen at session start (`frozenSystem`), so both system messages are byte-stable for the session's life.
- The inactivity window (`session_resume_window_sec`, default 45 s, clamp 10–300) is judged at trigger time against the previous answer's completion.

## Consequences

The cacheable prefix only grows inside a session; renewal starts a new prefix explicitly with the handover note as its seed. Cost: renewal discards detail beyond the handover note, and per-message cache breakpoints are deliberately deferred — measurement later, not in this change, decides whether they pay off (`cached_tokens` telemetry is not implemented).

## Compliance

No new car writes (DPP-002 untouched); read-only context tools only; no model/firmware branches (DPP-005).
