---
description: Why lint and detekt baselines are frozen and only new findings fail.
keywords: [lint-baseline, static-analysis]
status: Accepted
related: [../TESTING.md, ../PATTERNS.md]
---
# ADR-003 Frozen lint and detekt baselines

Status: Accepted

## Context

The codebase predates CI static analysis and carries pre-existing lint/detekt findings that are not worth fixing in bulk.

## Decision

Everything currently flagged is frozen in `app/lint-baseline.xml` and `config/detekt/baseline.xml` (`buildUponDefaultConfig = true`); only new findings fail the build (`app/build.gradle.kts`).

## Consequences

Old code is untouched by analysis churn; new code is held to the full rule set. Baseline files must never be regenerated to silence a new finding — fix the code instead.

## Compliance

CI runs `:app:lintDebug` and `:app:detekt` on every PR and on pushes to `main`.
