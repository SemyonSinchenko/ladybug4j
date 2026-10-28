# Proposal

Depends on: archived stages 01–21.

## Why

JMH benchmarks exist in several modules (`main/src/jmh`, `codegen/src/jmh`), but
there is no single bounded entry point, no results format, and no end-to-end
attribution of time. Stage 21 optimized expression stages without a profile showing
they were hot. Every later SIMD and codegen decision (changes 49, 54–56, 77–78) needs
both views.

## What Changes

- One Gradle entry point, `./gradlew jmh -Ppreset=smoke|full [-Pinclude=regex]`:
  - **smoke**: 1 fork, short warmup and measurement; safe for agents and local runs.
  - **full**: maintainer-run.
  - Both use the GC profiler, with optional JFR profiler output.
  - Results are JSON under `build/perf/<timestamp>/`, recording the JDK, CPU, flags
    and preset.
- Existing JMH classes move onto this entry point unchanged.
- JFR custom events (`jdk.jfr.Event`), emitted per query, pipeline, task and morsel,
  never per row or batch:
  - prepare phases (parse, bind, plan, optimize, map);
  - codegen compile and cache hit/miss;
  - morsel execution with operator-kind counters (rows in/out, bytes decoded, pages
    pinned, copies by reason), aggregated in worker-local primitives.
- `./gradlew :benchmark:profileQuery -Pdb=… -Pquery=… [-Pcodegen=…]` runs one query
  with JFR and writes a summary: time per phase and per operator kind, allocation,
  and GC.
- An allocation-budget test proves that disabled JFR events cost nothing on hot paths.

## Non-goals

New kernel benchmarks (change 49); full benchmark matrices; an async-profiler
dependency.

## Capabilities

### New Capabilities
- `benchmark/perf-harness`: bounded JMH presets, JFR events, and the query profile
  task.

### Modified Capabilities
- `project/baseline`: standard commands.

## Impact

Build logic, a `benchmark` Gradle task with its Java entry point, and JFR event
classes in `processor`, `codegen`, and `main`. `optimizer` gains an entry point that
takes an already planned logical plan, so planning and optimization are timed
separately.
