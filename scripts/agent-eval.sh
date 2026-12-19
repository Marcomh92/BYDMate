#!/usr/bin/env bash
# Runs the v2 assistant eval set against a REAL model and prints a per-case verdict.
# Costs tokens; run it by hand before a release, never in CI.
#
# The old v1 eval (AgentEvalLiveTest) was removed with the v1 engine; this script runs the
# v2 harness only. Passing `v1` now fails with an explanation instead of targeting nothing.
#
# G1 spike set (per-case floor 60%, overall 90%, at AGENT_EVAL_RUNS=5):
#   OPENROUTER_API_KEY=sk-or-... ./scripts/agent-eval.sh
#   OPENROUTER_API_KEY=sk-or-... GOOGLE_API_KEY=... ./scripts/agent-eval.sh   (adds Google-direct route)
#
# G3 acceptance matrix (P6-U3: full S1-S30 set, 5 runs, the three OpenRouter models below,
# overall >= 90% and no case < 80% per route; an unfiltered tier=g3 run that is not this
# matrix FAILS in the harness instead of passing on a subset/smoke configuration):
#   OPENROUTER_API_KEY=sk-or-... AGENT_EVAL_TIER=g3 ./scripts/agent-eval.sh v2 g3
# The g3 argument (or AGENT_EVAL_TIER=g3) sets AGENT_EVAL_TIER=g3 and, when AGENT_EVAL_MODEL
# is unset, the three-model list. AGENT_EVAL_MODEL overrides the model list (comma-separated).
#
# Diagnostics on a subset (never an acceptance run; the harness logs mode=DIAGNOSTIC):
#   AGENT_EVAL_CASES=S17f,S28 ./scripts/agent-eval.sh v2
#
# Other knobs:
#   AGENT_EVAL_STRIP_ROUTES=openrouter,google ./scripts/agent-eval.sh v2   (strip-on-commit flag)
#
# Each case is sent the way the app sends it (streaming, the app's OpenRouter extras), and the
# printout gives the wait: for a tool call the whole round, for a spoken reply the first word.
#
# The tests run only when this script starts them (AGENT_EVAL=1 below): a normal ./gradlew test
# run skips them even with the key exported. AGENT_EVAL_MODEL defaults to the model new installs get.
# The offline half (set validity, schema and catalog coverage) runs in the normal suite as
# EvalOfflineTest and EvalReviewFixOfflineTest and needs no key.
set -euo pipefail

MODE="${1:-v2}"
TIER_ARG="${2:-}"
case "$MODE" in
  v2) ;;
  v1)
    echo "the v1 eval was removed with the v1 engine (AgentEvalLiveTest no longer exists);" >&2
    echo "run the v2 harness instead: $0 v2   (G1)   or   $0 v2 g3   (G3 acceptance matrix)" >&2
    exit 1
    ;;
  *)
    echo "usage: $0 [v2 [g1|g3]]" >&2
    exit 1
    ;;
esac
case "$TIER_ARG" in
  ""|g1|g3) ;;
  *)
    echo "usage: $0 [v2 [g1|g3]]" >&2
    exit 1
    ;;
esac

if [ -z "${OPENROUTER_API_KEY:-}" ] && [ -z "${GOOGLE_API_KEY:-}" ] && [ -z "${GEMINI_API_KEY:-}" ]; then
  echo "OPENROUTER_API_KEY (or GOOGLE_API_KEY) is not set: nothing to run (the eval talks to a real model)." >&2
  exit 1
fi

cd "$(dirname "$0")/.."
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"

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
# G3 acceptance: the three-model matrix unless the caller overrides AGENT_EVAL_MODEL.
if [ "${AGENT_EVAL_TIER:-}" = "g3" ] && [ -z "${AGENT_EVAL_MODEL:-}" ]; then
  export AGENT_EVAL_MODEL="google/gemini-3.5-flash-lite,google/gemini-3.6-flash,google/gemini-3.8-flash"
fi
status=0
./gradlew :app:testDebugUnitTest --tests '*AgentEvalV2LiveTest*' --rerun -i \
  >"$LOG_FILE" 2>&1 || status=$?
grep -E 'agent eval v2:' "$LOG_FILE" || true
exit "$status"
