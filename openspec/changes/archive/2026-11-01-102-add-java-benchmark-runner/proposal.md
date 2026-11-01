# Proposal

Depends on: 101-add-in-memory-test-sources, 47-add-ldbc-sf01-dataset-and-profiles, 27-add-jmh-jfr-harness.

## Why

The maintainer compares Ladybug4j with other engines in external benchmark suites, for
example a fork of `prrao87/graph-benchmark`. Those suites drive engines through Python.
For a JVM engine, that measures JPype, pyarrow and too short a warm-up rather than the
engine. Results there are 1–5 rows, so the boundary itself is small. What distorts the
numbers is an unwarmed JIT, first-run Janino compilation and repeated preparation.

An external suite needs one command that measures the engine at its own boundary, warm
and cold, and writes a result file the suite can compare. The code-generation thesis
(changes 104, 116, 130 and 148) needs the same command to compare execution modes with
each other and with native Ladybug, so every gate reads one result format.

## What Changes

- A runner in the `benchmark` subproject, with a `make` target. It ships in a separate
  benchmark jar, `fatJarWithBenchmark`: the contents of the existing fat jar plus the
  `benchmark` classes, with the runner as its main class. The existing `:main:fatJar`,
  which the Python wheel vendors, stays unchanged and carries no benchmark classes.
  Inputs:
  - a database path;
  - a query file listing named queries with Cypher text and optional parameters;
  - warm-up and measurement settings;
  - engine options: threads, memory limit and execution mode.
- **Protocol:**
  1. Open the database once and prepare each query once. Each measured execution runs
     the same prepared statement again and exports its result through the Arrow C Data
     stream, the boundary Python sees. This needs one small public Java entry point in
     `main` that exports a `QueryResult` into a consumer-allocated Arrow stream; the
     client session's own export uses the same path.
  2. Warm up by time until the run-to-run spread is stable, within a configured bound.
     Then run N measured executions.
  3. Drain every result completely, counting rows and computing an order-sensitive
     checksum over the exported Arrow buffers. No per-row Java objects and no Python.
  4. Separately, measure a cold run: the first execution in a fresh JVM, including
     open and prepare.
  5. Optionally, run the same query file once per execution mode (`INTERPRETED`,
     `EAGER`, `TIERED`) in separate forks, interleaving the modes per query, so the modes
     are compared under the same machine state.
- **Pinning:** an optional CPU list (`--cpus`) is recorded and applied to the forked JVM,
  so hybrid laptops can run on performance cores only. The runner records the CPU model,
  online CPU frequencies and governor when the OS exposes them.
- **Output:** one JSON document. It records per-query median, p95, mean, min, run count,
  rows and checksum. It also records the cold timings, the JVM version and flags,
  engine options, and the database header storage version and file hash.
  - Per query and mode it also records the code-generation facts: regions generated or
    fallen back and compile nanoseconds from the execution profile, and cache hits,
    misses and timeouts from the JFR `ladybug4j.RegionCompile` events (the profile does
    not carry the cache outcome). The runner
    also records the C2 compilations of generated classes seen during the measured
    window, from JFR `jdk.Compilation` events, so a cold run shows when generated code
    reached C2.
  - The JSON schema has an `engine` field. Change 103 writes native Ladybug timings in
    the same schema, so one comparison tool reads both.
- A query that fails with an unsupported-feature diagnostic is reported as
  `unsupported` with its diagnostic ID. It never aborts the run, and it is never
  reported as a time.
- Parameters are passed through once change 109 lands. Until then, parameterized
  queries report `unsupported`.
- The query-file schema and the JSON schema are documented in the runner's `--help`
  and pinned by tests.

## Non-goals

Shipping any external suite's queries or data in this repository; comparison plots;
the full LDBC matrix (maintainer-run).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `benchmark/perf-harness`: the standalone engine-boundary runner and its benchmark jar.
- `main/arrow-export`: a Java caller exports a `QueryResult` of a re-executable prepared
  statement into a consumer-allocated Arrow stream.
- `project/baseline`: the process-start gate also sanctions the benchmark runner's worker
  launcher (the running JDK's `java`, optionally under `taskset`) and its pinning probe.

## Impact

`benchmark`, `main` (one public export entry point, shared with `ClientSession`),
`Makefile`, a new benchmark jar next to the unchanged fat jar. No support-matrix entry
changes status.
