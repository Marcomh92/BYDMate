---
description: Why offline TTS ships as a version-pinned local AAR with static onnxruntime.
keywords: [sherpa, tts, native-lib]
status: Accepted
related: [../PERFORMANCE.md, ../ARCHITECTURE.md]
---
# ADR-005 Pinned sherpa-onnx static AAR for offline TTS

Status: Accepted

## Context

Offline TTS needs sherpa-onnx with Piper VITS, but no Maven artifact exists — only GitHub release AARs. 1.13.2 crashed on int8 regeneration (k2-fsa/sherpa-onnx#3675).

## Decision

Ship `app/libs/sherpa-onnx-static-link-onnxruntime-1.13.3.aar` (onnxruntime statically linked, single arm64 `libsherpa-onnx-jni.so`) via a `files(...)` dependency, strictly ≥ 1.13.3 (`app/build.gradle.kts`, rationale in code comments).

## Consequences

No network or Maven resolution for the TTS runtime; APK carries exactly one JNI lib for the single supported ABI. Upgrades require re-verifying on-device TTS before bumping the pinned file.

## Compliance

Do not replace the pinned AAR with a version range or a dynamic download without re-running the voice test path on a head unit.
