# BUG-008 — Full Hilt tool-schema set exceeds the 15,000-character static-prefix budget

Status: OPEN (pre-existing overage; Brave adds ~3k chars; accepted for the Brave Search integration)
Reported: 2026-12-15 | Re-measured: 2026-12-16 (fixture now also includes the place pack and the U2 English rewording — the pack-size breakdown below still holds the 12-15 numbers)
Scope: full default Hilt `AgentTools.schemas()` contributor set (legacy + all packs)

## Summary

The existing 15,000-character tool-schema budget is enforced by
`AgentSchemaPrefixTest` (and similar tests) only on the legacy `agentTools()` fixture, which
does not inject `AgentFeatureTools`. Measured serialized `AgentTools.schemas().toString()`
with the full default Hilt contributor set (legacy + Call, Choice, Contacts, Context,
Navigation, POI, Place, Brave when keyed):

| Configuration | UTF-16 chars | UTF-8 bytes | Byte-stable (2 calls) |
|---|---:|---:|---|
| Full set, `brave_api_key` set | 20,016 | 20,018 | yes |
| Full set, `brave_api_key` unset | 16,783 | 16,785 | yes |
| Legacy prefix only (existing gate) | 12,558 | 12,560 | n/a (pinned by `AgentSchemaPrefixTest`) |

Pack sizes (serialized chars, Brave on, measured 2026-12-15): Brave 3,250, Navigation 1,167, Choice 614,
Contacts 561, POI 508, Context 461, Call 348. Tool count with Brave on: 51 (then); 52 keyed / 47 keyless live and 35 detached as of 2026-12-16 (`BraveSchemaBudgetTest`: assembled exposure stays 52/47 live, 35 detached; schemas carry no Cyrillic).

The full set was already over 15,000 chars before Brave (16,783 keyless as of 2026-12-16), so this is not solely a
Brave regression. The real prompt-cache invariant (byte-stability across turns and rule
edits) holds; only absolute prompt size is over the legacy budget.

## Decision recorded for the Brave Search integration

Per architecture follow-up (`08-architect`, 2026-12-15):

- The 15,000-character gate is narrowed to the existing legacy fixture (`agentTools()` without
  feature packs) and remains enforced by `AgentSchemaPrefixTest`.
- The full Hilt contributor set is measured (chars and UTF-8 bytes, key on/off) and checked
  for byte-stability without failing on absolute size.
- No cross-cutting schema-description rewrite was done: it would alter the model-visible
  prompt for many unrelated tools and conflict with the contribution scope rule.

## Revisit trigger

Revisit as a dedicated schema-diet change if the full Hilt set exceeds 25,000 UTF-8 bytes, or
if a provider reports cache/cost problems attributable to the tool-schema prefix.
