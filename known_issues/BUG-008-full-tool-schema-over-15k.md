# BUG-008 — Full Hilt tool-schema set exceeds the 15,000-character static-prefix budget

Status: OPEN (pre-existing overage; accepted for the Brave Search integration; still below the 25,000-byte revisit trigger)
Reported: 2026-12-15 | Re-measured: 2026-12-16 (latest: keyed `web_search` six-parameter schema + Brave-pack rewording included — see table; the pack-size breakdown below is historical from 2026-12-15)
Scope: full default Hilt `AgentTools.schemas()` contributor set (legacy + all packs)

## Summary

The existing 15,000-character tool-schema budget is enforced by
`AgentSchemaPrefixTest` (and similar tests) only on the legacy `agentTools()` fixture, which
does not inject `AgentFeatureTools`. Measured serialized `AgentTools.schemas().toString()`
with the full default Hilt contributor set (legacy + Call, Choice, Contacts, Context,
Navigation, POI, Place, Brave when keyed):

| Configuration | UTF-16 chars | UTF-8 bytes | Byte-stable (2 calls) |
|---|---:|---:|---|
| Full set, `brave_api_key` set | 22,477 | 22,479 | yes |
| Full set, `brave_api_key` unset | 16,783 | 16,785 | yes |
| Legacy prefix only (existing gate) | 12,558 | 12,560 | n/a (pinned by `AgentSchemaPrefixTest`) |

Pack sizes (serialized chars, Brave on, measured 2026-12-15, historical): Brave 3,250, Navigation 1,167, Choice 614,
Contacts 561, POI 508, Context 461, Call 348. Tool counts are historical: 51 with Brave on (2026-12-15); 53 keyed / 48 keyless live and 35 detached as pinned by `BraveSchemaBudgetTest` (`assembled exposure counts stay 53 keyed 48 keyless live and 35 detached`; char/byte figures last measured 2026-12-16 post-W1 at keyed 22,477 chars / 22,479 bytes — schemas carry no Cyrillic). The keyed figure grew with the six-parameter `web_search` schema, the `call_place`/`call_contact` two-step schemas, and the Brave-pack rewording, but remains below the 25,000-byte revisit trigger, so the status stays OPEN without a schema-diet change.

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
