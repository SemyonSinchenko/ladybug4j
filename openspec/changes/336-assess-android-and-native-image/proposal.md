# Proposal

Status: draft stub split from change 015 on 2026-12-25. A written assessment only; no
implementation unless the maintainer decides one.

## Why

FFM is used in about 140 main files; runtime fusion defines hidden classes from JVM bytecode; JFR
and `java.lang.management` are used. None of these exists on ART as far as the 2026-12-10 audit
knows (to be verified). GraalVM native image was tried once (change 150.0: one Community build, no
PGO, an `Arena.ofShared` to `ofAuto` hack that violates the memory contract): open 17 against
308 ms, warm 7.4x slower on LDBC SF1 and about 41x on temporal, with an emulated Vector API. Its
follow-up ("drop it or design an image-safe memory model") was never numbered.

## What Changes

- An assessment of what a non-FFM buffer layer and an image-safe memory model would need and cost,
  with the native-image measurement re-run fairly (PGO, no contract-violating arena hack) before
  any conclusion.
- Moved here from the codegen block on 2026-12-29 (native image is out of focus for now): whether
  the default `adaptive` code-generation mode falls back to `interpreted` automatically where run-time
  class definition is unavailable.

## Non-goals

- An Android build or a native-image distribution.
