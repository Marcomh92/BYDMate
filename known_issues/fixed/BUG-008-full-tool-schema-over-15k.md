# BUG-008 — Full Hilt tool-schema set exceeds the 15,000-character static-prefix budget

Status: FIXED 2026-12-17 (schema diet performed in the assistant-clarity task; the 30,000-byte ratchet is superseded — current budget is the v3 33-tool set at ≤26,000 UTF-8 bytes in `AssistantSchemaBudgetTest`, measured 23,536; see Update 2026-12-24)
Reported: 2026-12-15 | Re-measured: 2026-12-17 (assistant-clarity final validation, `BraveSchemaBudgetTest` `SCHEMA_BUDGET` lines — see table; the pack-size breakdown below is historical from 2026-12-15)
Scope: full default Hilt `AgentTools.schemas()` contributor set (legacy + all packs)

## Summary

The existing 15,000-character tool-schema budget is enforced by
`AgentSchemaPrefixTest` (and similar tests) only on the legacy `agentTools()` fixture, which
does not inject `AgentFeatureTools`. Measured serialized `AgentTools.schemas().toString()`
with the full default Hilt contributor set (legacy + Call, Choice, Contacts, Context,
Navigation, POI, Place, Brave when keyed):

| Configuration | UTF-16 chars | UTF-8 bytes | Byte-stable (2 calls) |
|---|---:|---:|---|
| Full set, `brave_api_key` set, `place_details` offered (53 tools) | 29,825 | 29,832 | yes |
| Full set, `brave_api_key` set, `place_details` off (52 tools) | 28,596 | 28,603 | yes |
| Full set, `brave_api_key` unset (48 tools) | 24,188 | 24,195 | yes |
| Legacy prefix only (existing gate) | 14,466 | 14,471 | n/a (pinned by `AgentSchemaPrefixTest`) |

Automation-origin detached exposure is 35 tools (pinned by `BraveSchemaBudgetTest`; no char line measured). UTF-8 bytes exceed chars by +3 on the full sets (+1 on the legacy fixture) from non-ASCII punctuation in descriptions.

Historical pack sizes (serialized chars, Brave on, measured 2026-12-15 — superseded, retained for trend only): Brave 3,250, Navigation 1,167, Choice 614,
Contacts 561, POI 508, Context 461, Call 348; tool count then was 51 with Brave on. Current counts (53 keyed place-on / 52 keyed place-off / 48 keyless live / 35 automation-origin) are pinned by `BraveSchemaBudgetTest`. Superseded measurements: 2026-12-16 keyed 22,477 chars / 22,479 bytes; 2026-12-17 pre-diet keyed 32,715 chars / 32,718 bytes (the measurement that exceeded the 25,000-byte revisit trigger).

The full set still exceeds the legacy 15,000-char gate in every configuration (keyless: 24,188 chars), so this is not solely a
Brave regression. The real prompt-cache invariant (byte-stability across turns and rule
edits) holds; absolute prompt size is over the legacy budget but now under the enforced ratchet below.

## Decision recorded for the Brave Search integration

Per architecture follow-up (`08-architect`, 2026-12-15):

- The 15,000-character gate is narrowed to the existing legacy fixture (`agentTools()` without
  feature packs) and remains enforced by `AgentSchemaPrefixTest`.
- The full Hilt contributor set is measured (chars and UTF-8 bytes, key on/off) and checked
  for byte-stability.
- No cross-cutting schema-description rewrite was done in the assistant-context audit: it would alter the model-visible
  prompt for many unrelated tools and conflict with the contribution scope rule.

## Diet decision (assistant-clarity task, 2026-12-17)

- The 25,000-byte revisit trigger was exceeded (pre-diet keyed 32,718 bytes), so a dedicated schema diet was performed: duplicated generic boilerplate was removed from tool/property descriptions and the static system prompt was compacted to capability level, with routing boundaries moved into the descriptions that own them.
- Result: full keyed set 29,832 UTF-8 bytes (place-off 28,603; keyless 24,195), legacy fixture 14,471 bytes — counts unchanged at 53/52/48/35, byte-stable.
- The ratchet is now enforced in tests: `BraveSchemaBudgetTest` fails if the full keyed schema exceeds 30,000 UTF-8 bytes. The legacy 15,000-character gate (`AgentSchemaPrefixTest`, 14,466 chars) is unchanged.

## Revisit trigger

**Fired and acted on (2026-12-17):** the pre-diet full Hilt set exceeded 25,000 UTF-8 bytes in every measured configuration (32,718 keyed place-on / 31,166 keyed place-off / 25,899 keyless); the diet above brought the keyed set to 29,832 bytes. The trigger fires again if the 30,000-byte ratchet is breached or if a provider reports cache/cost problems attributable to the tool-schema prefix.

## Update 2026-12-18 (single place tool task)

The table and counts above are historical. `brave_place_search` was removed (ADR-015) and the `place_details_enabled` toggle was retired, so the place-on/place-off distinction no longer exists: current exposure is 52 keyed / 48 keyless / 35 automation-origin, pinned by `BraveSchemaBudgetTest`, with no build advertising `brave_place_search`. The full keyed set remains under the enforced ≤30,000 UTF-8-byte ratchet in `BraveSchemaBudgetTest` (byte-stable over two calls) and the legacy fixture remains under the ≤15,000-char gate in `AgentSchemaPrefixTest`; status stays FIXED.

## Update 2026-12-19 (assistant v2, ADR-016)

Superseded by the v2 budget: the old agent, its contributor packs and both ratchet tests (`BraveSchemaBudgetTest`, `AgentSchemaPrefixTest`) are deleted with the cutover. The direct replacement is the 26-tool `assistant/**` harness, and `AssistantSchemaBudgetTest` now pins the full schema set at ≤20,000 UTF-8 bytes (with per-description length limits). The 15,000-char legacy-fixture gate and the 30,000-byte ratchet no longer exist; the revisit trigger above is closed for the v1 set and re-arms only if the 20,000-byte v2 budget is breached or a provider reports cache/cost problems attributable to the schema prefix. Status stays FIXED.

## Update 2026-12-24 (assistant v3, ADR-021/022/023)

Current budget: `AssistantSchemaBudgetTest` pins the full 33-tool v3 schema set at ≤26,000 UTF-8 bytes (measured 23,536 bytes; per-capability and automation subsets pinned, `docs/TESTING.md` §Assistant v2 tests) — the v3 budget supersedes v2's 20,000 bytes and the BUG-008 30,000-byte ratchet. The 15,000-char legacy-fixture gate and the 30,000-byte ratchet remain deleted; the revisit trigger re-arms only if the 26,000-byte budget is breached or a provider reports cache/cost problems attributable to the schema prefix. Status stays FIXED.
