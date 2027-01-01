# Proposal: Ship an AOT cache and a prepare phase table

Status: draft stub from change 402 (2026-12-28), which narrowed to warm planner time and hands on
the cold-start part of its scope (the rest of draft 323's original scope, itself the successor of
draft 143). Not rejected: the maintainer decided on 2026-12-29 to ship the cache (below); the
cold first-execution cost of Vector API classes (411-14's `design.md`) is one more input.

## Why

Change 150.0 measured cold start on LDBC SF1 (medians over 20 cold processes per query, one AWS
session): spawn to exit 1,107 ms at 4 workers against native 164 ms (JVM to open 277 ms, open 162,
prepare 327, first execution 271); 2,694 ms at 1 worker; 762 ms with a trained JDK AOT cache (open
114, prepare 222, first execution 115). The cache was never adopted. Change 402 cut warm prepare
time but did not touch class loading, interpretation and JIT warm-up, which dominate a cold
prepare.

Prepare phases are already JFR events (`PreparePhaseEvent`: parse, bind, plan, optimize, ...), but
neither the session profile nor the client session shows them, so a user cannot see where a slow
first query spends its time without a recording.

## What Changes

- Ship a trained JDK AOT cache with the distribution and the CLI (maintainer decision of
  2026-12-29): the training workload is committed (queries plus a small committed fixture, shared
  with draft 411-11's seed profile) and the build runs it to produce the cache; the cache file
  itself is not committed, because the JDK accepts a cache only from the same JDK build and the
  same class files, so a committed cache goes stale with any engine change and is silently ignored.
  A test checks that the shipped cache is accepted at startup by the JDK the distribution names.
  Measure cold spawn-to-exit per query with and without it (a few local cold processes as smoke,
  the AWS cold cells for the gate).
- A phase table (parse, bind, plan, optimize, map, codegen) in the profile and the client session,
  from the existing phase recorder.
- Measure single-worker cold compile contention (C1/C2 sharing the CPU) and ANTLR parser warm-up
  (SLL-first parsing, DFA warm-up, change 11 leads); fix what the profile shows.
- Re-check the cold first-execution regression dropped in change 132 (q01 83 to 117 ms).

## Capabilities

### Modified Capabilities
- `main/client-session`, `main/observability`: phase table.
- `parser/cypher`: parser warm-up, if adopted.
- `project/build`, `python/cli`: AOT cache in the distribution and CLI.

## Impact

`main`, `parser`, `build-logic`, `python` (CLI launcher), `benchmark` (cold cells).
