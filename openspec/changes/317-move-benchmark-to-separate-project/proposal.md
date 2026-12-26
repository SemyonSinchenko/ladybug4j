# Proposal

Depends on: 306-publish-module-jars-and-bom.

Status: draft stub placed by the maintainer on 2026-12-26 (benchmarks as a separate project; it
replaces draft 032, whose test-harness consolidation the maintainer dropped).

## Why

The `benchmark` subproject, its Python harness (`benchmark/harness`), matrix plans and perf kit
live inside the engine build: the engine's gates compile and test them, `main` exports its engine
package to `benchmark`, and benchmark dependencies sit next to the engine's. A benchmark that uses
only the published jars measures what users get, keeps the engine's dependency footprint and gates
small, and can compare other engines (324) without engine code.

## What Changes

- A separate benchmark project (its own repository or a standalone Gradle build in this one, decided
  here) that depends on the published module jars of 306 and on the Python package, with the matrix
  kit, plans, runners, report, datasets and generators moved out of the engine build.
- Engine-internal profiling the benchmark needs today (the `main` qualified export to `benchmark`,
  JFR events, profile counters) reached through public API or a documented diagnostics surface; no
  qualified export to the benchmark remains.
- The engine's own fast regression checks that use benchmark fixtures stay in the engine build.

## Impact

`benchmark` (moved), `main` module descriptor, `Makefile`, the gates.
