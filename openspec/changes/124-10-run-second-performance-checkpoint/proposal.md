# Proposal

Depends on: 124-9-reshape-kernel-loops (the kernel loop contract, the `gate-124-9` kit profile);
124-8-scope-execution-memory-to-one-arena (the execution region); 124-1-run-night-performance-checkpoint
(the checkpoint kit, the typed experiment, the runner memory facts and recordings).

## Why

The first checkpoint (change 124.1) was a broad, unattended data collection, and it found the two
largest costs of the engine: the shared-arena close per memory owner (fixed per-query cost, fixed by
change 124.8) and the per-row loop shape (fixed by change 124.9). Neither was on anyone's list
before the data showed it. After both changes the engine's cost profile has moved, and nothing has
measured where the remaining gap to native now sits:

- At LDBC SF0.1, with shallow idle states, the gap fell from 8.4x / 7.7x / 9.9x (1 / 4 / 7 workers)
  to 4.4x / 2.5x / 2.3x with the execution region (124.8 gate). What the rest is made of is unknown.
- Per-row filter, expression, and scan loops are 3-9x faster on the laptop (124.9 Phase 1), but the
  typed experiment's gap to native by shape, type, and scale has not been measured since.
- Several open questions decide the next changes and cannot be answered from the existing data:
  - **Memory model:** what the region costs in retention and resident memory under load, whether
    page reloads at 7 workers come from the page cache size, and how much allocation per execution
    is left and where.
  - **Execution model:** how busy workers are, what scheduler handoffs and single-morsel sources
    cost, and which worker policy maximizes throughput under concurrent load.
  - **Per-row and storage:** which shapes, types, codecs, and fan-outs dominate after 124.9, and how
    per-row cost changes from cache-resident to DRAM-resident data.
  - **Code generation:** what fused stages still buy after 124.9 (K1), when they repay their compile
    cost (K4), and whether a dense loop over a sparse bitmask needs a density choice (K7).
  - **Environment:** how much of every number is idle-state wake latency (found in the 124.8 gate)
    and JIT warm-up.

The maintainer provides two instances for up to 15 hours each. The goal is data, metrics, and
recordings broad enough to find the next problems and to test the hypotheses above, analyzed
offline, before the plan from change 125 on is reordered.

## What Changes

- **A second checkpoint on two instances**, each with its own kit profile (`checkpoint2-a`,
  `checkpoint2-b`), bounded to 15 hours, unattended and resumable, with a drop order. Every phase
  is labelled with the hypothesis family it feeds.
  - **Instance A: fixed cost, concurrency, memory, and the JVM** (LDBC SF0.1 and SF1):
    - the gap to native at 1, 2, 4 and 7 workers, with the per-execution phase split;
    - a regression ladder over four trees: 104.7 (`2544e2e`), before 124.8 (`30d5479`), before
      124.9 (`5692753`), and HEAD;
    - memory-model sweeps: region against owner arenas, region chunk sizes, page-cache sizes
      (through the memory budget), allocation and resident memory per execution;
    - execution-model sweeps: worker counts, one worker per pipeline, and a load matrix of workers
      per query against clients, with tail latencies;
    - JVM sweeps: garbage collectors and heap sizes, C1-only and no-SuperWord JIT settings, cold
      start and warm-up curves with and without a JDK AOT cache;
    - an idle-state matrix (default against shallow C-states) over a fixed query subset;
    - per-query JFR, the change 104.6 wall-time attribution, CPU and allocation profiles, and LDBC
      JMH in interpreted and eager mode.
  - **Instance B: per-row work, storage, and code generation** (typed experiment `tiny` to
    `large`, a new fan-out ladder, LDBC SF1, LSQB SF1, temporal `medium` and `large`):
    - a coverage pass over every workload query;
    - the typed experiment at four scales, interpreted, eager and tiered, at 1, 4 and 7 workers,
      beside native;
    - the fan-out ladder: extend cost per bound node and per edge, from out-degree 1 to 1,024;
    - the change 124.9 micro-benchmarks at the full design grid (shape, selection form, density,
      nulls; bit width and frame of reference) and every module JMH benchmark with the GC profiler;
    - hardware counters (IPC, cache, branch, dTLB misses) and CPU and allocation profiles per typed
      shape;
    - code generation: eager against interpreted per shape and expression depth, compile cost per
      region, and a tiered-threshold sweep;
    - LSQB and temporal gaps to native.
  - **Both instances:** calibrations at start, middle and end; one shared cross-instance cell; a
    drift repeat of the first measured cell; idle states recorded at start and end, with shallow
    states as the default for measured cells.
- **Runner additions, for measurements only:**
  - **execution series:** every warm-up and measured execution's time per fork, so warm-up curves
    and JIT effects can be read offline;
  - **phase split:** per measured execution, the time to prepare, to the first batch, and to drain;
  - **process facts:** per fork, voluntary and involuntary context switches, minor and major page
    faults, thread count, and safepoint time;
  - **engine options:** an allowlisted pass-through of existing internal execution, region and
    code-generation settings (for example the region chunk size or the tiered threshold), recorded
    in the result document;
  - **load latencies:** p50, p95, p99 and p99.9 per query and throughput per measurement window in
    load mode.
- **Datasets:** the typed experiment gains a `large` scale (50 M nodes, 100 M edges); a new seeded
  fan-out ladder dataset has node groups of fixed out-degree 1, 4, 16, 64, 256 and 1,024, with
  query files for extend, count, and edge-property filters per bucket.
- **Offline report:** `checkpoint.py report` gains one table per hypothesis family and a ranked
  "candidate problems" table (largest remaining gap, fixed-cost share, allocation, unexplained wall
  time). The binding numbers go into this change's design.md "Session report".

## Non-goals

- Any engine optimization, change of a default, or gate decision. This change collects data. The
  maintainer decides afterwards which changes to open, reorder, or drop.
- New workloads beyond the typed `large` scale and the fan-out ladder. LDBC SF3 and SF10 stay out
  of scope; the maintainer may add them to a later session.
- Committing raw results. They go to `.agents-memory/124-10/` (git-ignored).
- New project dependencies. Profilers stay instance-only, installed and pinned by `provision.sh`.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `benchmark/perf-harness`:
  - "Typed experiment dataset" gains the `large` scale;
  - new requirements: execution series per fork, per-execution phase split, process scheduling
    facts, measurement-only engine options, load latency percentiles, the fan-out ladder dataset
    and its queries, the idle-state record of a session.

## Impact

- `benchmark` (Java runner: options, the worker, the result document, the help text) and
  `benchmark/harness/datasets/` (the typed generator's `large` scale, a fan-out generator, the
  manifest, query templates).
- `benchmark/harness/remote/`: `checkpoint.py` (profiles `checkpoint2-a` and `checkpoint2-b`, their
  phases, the report tables), `remote.sh` (a results directory per profile), `provision.sh` (no new
  tool; versions re-pinned if needed).
- `main`: no behaviour change. The runner reads existing `ExecutionOptions`, region and
  `CodegenOptions` settings through the allowlist; an option the allowlist does not name fails before
  any query runs.
- Tests: runner option, document and help tests; the fan-out generator's offline determinism and
  count test; the manifest check; laptop dry runs of both profiles (correctness only).
- `openspec/README.md`: row 124.10 in the order table, before 125.
- No `support-matrix.json` entry changes status.
