#!/usr/bin/env bash
# Runs the assistant eval set against a REAL model and prints a per-case verdict.
# Costs tokens; run it by hand before a release, never in CI.
#
# The old v1 eval (AgentEvalLiveTest) was removed with the v1 engine; passing `v1` fails
# with an explanation instead of targeting nothing.
#
# G1 spike set (per-case floor 60%, overall 90%, at AGENT_EVAL_RUNS=5):
#   OPENROUTER_API_KEY=sk-or-... ./scripts/agent-eval.sh
#   OPENROUTER_API_KEY=sk-or-... GOOGLE_API_KEY=... ./scripts/agent-eval.sh   (adds Google-direct route)
#
# G3 acceptance runs (canonical route, D2: full S1-S30 set, 5 runs, the configured
# AGENT_EVAL_MODELS list — default meta/muse-ember-1.1 through OpenRouter — overall >= 90%
# and no case < 80% per route; an unfiltered tier=g3 run that is not this configured list
# FAILS in the harness instead of passing on a subset/smoke configuration):
#   OPENROUTER_API_KEY=sk-or-... AGENT_EVAL_TIER=g3 ./scripts/agent-eval.sh v2 g3
# The g3 argument (or AGENT_EVAL_TIER=g3) sets AGENT_EVAL_TIER=g3 and, when neither
# AGENT_EVAL_MODELS nor the legacy AGENT_EVAL_MODEL is set, the default Muse model.
# AGENT_EVAL_MODELS overrides the model list (comma-separated); AGENT_EVAL_MODEL still works.
# A stray GOOGLE_API_KEY adds a Google-direct route that runs and prints, but at unfiltered
# g3 it does NOT gate acceptance (only the AGENT_EVAL_MODELS OpenRouter routes do).
#
# v3 live runs (P14-U4, for the G7 report: the S31-S80 LIVE set — 44 English cases plus
# 14 Dutch twins; the no-model cases
# S57/S59/S64/S65/S66/S77/S79 and S75 are offline-only and never enter this pass rate —
# at 5 runs each, overall >= 90% in each language, no case < 80%, and no failed run at all in
# the safety and confirmation cases (V3_ALWAYS_PASS_CASES) per acceptance route; the same
# model defaults and overrides as G3 apply):
#   OPENROUTER_API_KEY=sk-or-... ./scripts/agent-eval.sh v3
# Comparison models: list them comma-separated (each runs the full set and prints its own
# per-case lines and route aggregates; acceptance gates on every configured model route):
#   OPENROUTER_API_KEY=sk-or-... AGENT_EVAL_MODELS=meta/muse-ember-1.1,google/gemini-3.5-flash-lite ./scripts/agent-eval.sh v3
# S1-S30 regression vs the G3 baseline (220/220 on meta/muse-ember-1.1, commit c20b2aae):
# run the unchanged G3 acceptance command above (`v2 g3`) and compare its summaries in
# the G7 report.
#
# Diagnostics on a subset (never an acceptance run; the harness logs mode=DIAGNOSTIC).
# AGENT_EVAL_CASES takes comma-separated ids and inclusive ranges (S35b-S40 includes
# S35 and S35b; an exact S35 does not):
#   AGENT_EVAL_CASES=S17f,S28 ./scripts/agent-eval.sh v2
#   AGENT_EVAL_CASES=S31-S40,S46 ./scripts/agent-eval.sh v3
#
# Other knobs:
#   AGENT_EVAL_STRIP_ROUTES=openrouter,google ./scripts/agent-eval.sh v2   (strip-on-commit flag;
#     unset defaults to strip-on for OpenRouter routes and off for Google direct, per A1)
#
# Each case is sent the way the app sends it (streaming, the app's OpenRouter extras), and the
# printout gives the wait: for a tool call the whole round, for a spoken reply the first word.
# Per route the summary prints passed/total, per-case pass counts and aggregates (mean/p50
# first-token latency — the first-audio proxy in this harness, which has no TTS — mean rounds,
# mean prompt/completion tokens and the per-route token TOTALS promptTokensTotal/
# completionTokensTotal/cachedTokensTotal); those `agent eval v2:` lines are the G7 report input.
#
# W-19 TST-11: OpenRouter models run ONE AT A TIME (one Gradle invocation per model, its
# `agent eval v2:` lines printed immediately), so a timeout loses only that model's route.
# A configured Google-direct key runs once after the OpenRouter loop, not once per model.
# JAVA_HOME is honored when set; otherwise it is derived from `java` on PATH (no hardcoded
# machine path); when neither exists the Gradle wrapper finds its own java.
#
# The tests run only when this script starts them (AGENT_EVAL=1 below): a normal ./gradlew test
# run skips them even with the key exported. AGENT_EVAL_MODELS defaults to meta/muse-ember-1.1.
# The offline half (set validity, schema and catalog coverage) runs in the normal suite as
# EvalOfflineTest and EvalReviewFixOfflineTest and needs no key.
set -euo pipefail

MODE="${1:-v2}"
TIER_ARG="${2:-}"
case "$MODE" in
  v2)
    case "$TIER_ARG" in
      ""|g1|g3) ;;
      *)
        echo "usage: $0 [v2 [g1|g3]|v3]" >&2
        exit 1
        ;;
    esac
    ;;
  v3)
    if [ -n "$TIER_ARG" ]; then
      echo "usage: $0 v3   (no tier argument; select a diagnostic subset with AGENT_EVAL_CASES)" >&2
      exit 1
    fi
    TIER_ARG="v3"
    ;;
  v1)
    echo "the v1 eval was removed with the v1 engine (AgentEvalLiveTest no longer exists);" >&2
    echo "run the v2 harness instead: $0 v2   (G1)   or   $0 v2 g3   (G3 acceptance on the configured model list)" >&2
    echo "or the v3 live set: $0 v3   (S31-S80 on the configured model list)" >&2
    exit 1
    ;;
  *)
    echo "usage: $0 [v2 [g1|g3]|v3]" >&2
    exit 1
    ;;
esac

if [ -z "${OPENROUTER_API_KEY:-}" ] && [ -z "${GOOGLE_API_KEY:-}" ] && [ -z "${GEMINI_API_KEY:-}" ]; then
  echo "OPENROUTER_API_KEY (or GOOGLE_API_KEY) is not set: nothing to run (the eval talks to a real model)." >&2
  exit 1
fi

cd "$(dirname "$0")/.."

# JAVA_HOME (W-19 TST-11): honor the caller's JDK; else derive it from `java` on PATH;
# else leave it unset and let the Gradle wrapper pick up `java` itself. No hardcoded path.
if [ -z "${JAVA_HOME:-}" ]; then
  JAVA_BIN="$(command -v java 2>/dev/null || true)"
  if [ -n "$JAVA_BIN" ]; then
    JAVA_HOME="$(dirname "$(dirname "$JAVA_BIN")")"
    export JAVA_HOME
  fi
fi

# --rerun: results are model-dependent, so a cached "up-to-date" run would be a lie.
# Gradle output goes to a temp log so its exit status survives the grep filter:
# a failing eval must fail the script, not exit 0 behind `|| true`.
LOG_FILE="$(mktemp)"
trap 'rm -f "$LOG_FILE"' EXIT
export AGENT_EVAL=1
export AGENT_EVAL_RUNS="${AGENT_EVAL_RUNS:-5}"
if [ -n "$TIER_ARG" ]; then
  export AGENT_EVAL_TIER="$TIER_ARG"
fi

# Model list (comma-separated): AGENT_EVAL_MODELS, else the legacy AGENT_EVAL_MODEL, else
# the full-set default (G3/v3 acceptance: meta/muse-ember-1.1). Empty only for a plain G1
# run, which keeps the harness's own single default route.
MODEL_LIST="${AGENT_EVAL_MODELS:-${AGENT_EVAL_MODEL:-}}"
if [ -z "$MODEL_LIST" ] \
  && { [ "${AGENT_EVAL_TIER:-}" = "g3" ] || [ "${AGENT_EVAL_TIER:-}" = "v3" ]; }; then
  MODEL_LIST="meta/muse-ember-1.1"
fi

# One Gradle run per route (W-19 TST-11): prints that run's `agent eval v2:` lines (incl.
# the per-route token totals) immediately, so a timeout loses only the current route.
run_eval() {
  local label="$1"
  local run_status=0
  echo "=== agent eval: $label ==="
  ./gradlew :app:testDebugUnitTest --tests '*AgentEvalV2LiveTest*' --rerun -i \
    >"$LOG_FILE" 2>&1 || run_status=$?
  grep -E 'agent eval v2:' "$LOG_FILE" || true
  echo "=== agent eval: $label done (gradle exit $run_status) ==="
  return "$run_status"
}

overall_status=0
if [ -n "$MODEL_LIST" ]; then
  # Hold the Google-direct keys back during the per-model loop (one Google run at the
  # end, not one per OpenRouter model).
  GOOGLE_API_KEY_SAVED="${GOOGLE_API_KEY:-}"
  GEMINI_API_KEY_SAVED="${GEMINI_API_KEY:-}"
  unset GOOGLE_API_KEY GEMINI_API_KEY
  IFS=',' read -r -a MODELS <<< "$MODEL_LIST"
  for model in "${MODELS[@]}"; do
    # Trim surrounding whitespace; skip empty entries (trailing comma).
    model="${model#"${model%%[![:space:]]*}"}"
    model="${model%"${model##*[![:space:]]}"}"
    [ -z "$model" ] && continue
    export AGENT_EVAL_MODELS="$model"
    unset AGENT_EVAL_MODEL
    run_eval "openrouter/$model" || overall_status=1
  done
  unset AGENT_EVAL_MODELS
  if [ -n "$GOOGLE_API_KEY_SAVED" ] || [ -n "$GEMINI_API_KEY_SAVED" ]; then
    [ -n "$GOOGLE_API_KEY_SAVED" ] && export GOOGLE_API_KEY="$GOOGLE_API_KEY_SAVED"
    [ -n "$GEMINI_API_KEY_SAVED" ] && export GEMINI_API_KEY="$GEMINI_API_KEY_SAVED"
    unset OPENROUTER_API_KEY
    run_eval "google-direct" || overall_status=1
  fi
else
  run_eval "default routes" || overall_status=1
fi
exit "$overall_status"
