# Proposal

Depends on: 124-add-timestamp-types; 104-7-map-scale-and-concurrency (the session kit, the load
mode, and the datasets it pinned).

## Why

The last performance numbers come from change 104.7 (session 1047a, 2026-11-03, tree `2544e2e`).
Since then, changes 105–107 replaced the interpreter with build-time generated kernels and added
tiered compilation. Changes 108–124 added nested vectors, paths, recursive extend, WITH, OPTIONAL
MATCH, subqueries, and five numeric and temporal type families. None of them was measured end to end;
their designs list unmeasured regression risks, for example zone-map skips lost behind implicit
casts (121) and nullable internal-ID layouts (116).

The measured state at 104.7 contradicts the maintainer's goal on both halves:
- **Small graphs.** Ladybug4j is 8.7× slower than native at LDBC SF0.1 (1 worker) and 3.3× at
  7 workers. The gap was traced to fixed per-query cost, not to expression evaluation.
- **Medium graphs.** Eager compilation gave 0.86–1.04 of interpreted at every scale. LSQB q4 is
  48× and q1 1,361× slower, which points at plans and operators.

The remaining order table (125–152) spends about twenty changes on breadth and code generation
before the parity gate (149). Before more code lands on the data, memory, and runtime model, the
maintainer wants one large, unattended data collection. It should be analyzed offline and used to
reorder the plan.

The maintainer provides two `c7i.4xlarge` instances for one night (8–10 hours each). Nothing may
run on the laptop beyond correctness smoke runs of the kit.

## What Changes

- **A night checkpoint session on two instances.** Each instance has its own profile, with
  phases bounded and ordered by priority. The session runs unattended, can be resumed, and fits
  in 9.5 hours, with a drop order when the budget runs short.
  - **Instance A, small graphs** (LDBC SF0.1, temporal `small`):
    - the gap to native at 1, 2, 4, and 7 workers;
    - a regression check across three trees: the 104.7 baseline `2544e2e`, the code-generation
      foundation `b41a13d`, and HEAD;
    - cold start, with and without a JDK AOT cache;
    - code-generation modes, garbage-collector variants, and a load simulation of an interactive
      server;
    - the typed experiment at `types-small`, and the module microbenchmarks;
    - JMH with the GC profiler over all 30 LDBC queries;
    - per-query JFR recordings, the 104.6 wall-time attribution, and hardware counters and native
      stack profiles where the instance allows them.
  - **Instance B, medium graphs** (LDBC SF1, LSQB SF1, temporal `medium` and `large`):
    - a coverage pass over every workload query;
    - native and Ladybug4j interpreted, eager, and adaptive grids at 1, 4, and 7 workers;
    - the long LSQB queries with a raised memory budget;
    - the load simulation (both mixes, 1–16 clients, two worker policies);
    - the typed experiment's core shapes at `types-medium`;
    - JMH and per-query JFR on SF1;
    - one SF1 regression cell against the 104.7 tree.
  - **Both instances:** calibrations, a shared cross-instance cell, and a repeat of the first
    measured cell at the end, which separates drift from change.
- **Typed experiment.** A deterministic generated dataset (`types-small`: 1 M nodes and 4 M
  edges; `types-medium`: 10 M nodes and 20 M edges) holds one column per supported type family,
  with null variants and typed edge properties.
  - Generated query files cover scan, filters at 1/10/50 % selectivity, a deep arithmetic or
    temporal predicate, aggregates, group by, top-k, distinct, extend with an edge-property
    filter, and nested access.
  - Both engines run them, with Ladybug4j interpreted and eager, so every type × shape × size
    cell has a gap to native, a code-generation ratio, and allocation facts.
- **Module microbenchmarks.** Every existing JMH benchmark runs once with `-prof gc`.
- **Runner additions the session needs.**
  - The Java runner records memory facts per query and mode: peak resident set, heap allocated
    per measured execution (all threads), and GC count and time.
  - The Java runner can write one JFR recording per fork, named by query, mode, and fork.
  - The native runner records its peak resident set.
- **JMH additions.** `LdbcExecutionBenchmark` takes a code-generation mode parameter and runs on
  any LDBC database (SF1 included). The query parameter list may name all 30 queries.
- **An unattended calibration policy.** In an unattended profile, a failed first calibration no
  longer stops the session. The session continues and every number it produces is labelled noisy,
  so a whole night is never lost to one noisy minute.
- **Offline report scripts.** They read the fetched results and write the tables of design D9.
  JFR summaries (`jfr view`) are produced on the instance, so offline analysis needs no instance.

## Non-goals

- Any engine optimization, any change to the default execution mode, and any gate decision. This
  change collects data. The maintainer decides afterwards which changes to reorder, open, or drop.
- LDBC SF10 or larger. The maintainer may add it to a later session.
- New datasets or workloads beyond the typed experiment. The other datasets are the ones pinned
  by changes 47, 103, and 104.7.
- Committing raw results. They go to `.agents-memory/124-1/` (git-ignored); the numbers that
  bind later work go into this change's design.md "Session report" with their exact scope.
- New project dependencies. The optional profilers (Linux `perf`, async-profiler) are installed
  only on the instance by `provision.sh`, pinned by version and SHA-256. They are never a build
  or test dependency.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `benchmark/perf-harness`:
  - "Session noise calibration" gains the unattended policy.
  - New requirements:
    - memory facts per query and mode;
    - per-fork flight recordings;
    - baseline trees in a session;
    - a same-session native cross-check;
  - the typed experiment dataset and its query files;
    - session profiles with a drop order;
    - LDBC execution benchmark parameters.
- `benchmark/temporal-workload`: a new "Native runner memory facts" requirement.

## Impact

- `benchmark` (Java runner: `RunnerOptions`, `BenchmarkWorker`, `WorkerSpec`, the result
  document and its help text) and `benchmark/harness/datasets/native_runner.py`: memory facts and
  per-fork recordings.
- `benchmark/harness/datasets/` (`datasets.py`, manifest), `benchmark/harness/workload/types/`
  (query templates and generated query files), and the `Makefile` (`types-dataset`,
  `types-queries`).
- `main/src/jmh/.../LdbcExecutionBenchmark.java`: mode parameter and database selection.
- `benchmark/harness/remote/`:
  - `session.py` gains the profiles, the phases, and the unattended policy;
  - a new `checkpoint.py` holds the phase bodies and the report;
  - `provision.sh` installs the optional profilers;
  - `remote.sh` gains the baseline-tree upload and a profile argument for `start`.
- Tests: runner argument, document, and help tests for the new fields and options, the native
  runner self-test, and a JMH parameter smoke run. An offline test covers the typed generator and its thresholds. A laptop dry run of
  both profiles over SF0.1, temporal `tiny`, and a 10 k-node typed scale checks correctness only and records no timing.
- `openspec/README.md`: row 124.1 in the order table, before 125.
- No engine code changes. No `support-matrix.json` entry changes status.
