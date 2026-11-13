# Design

## Context

- **The first checkpoint** (change 124.1, two `c7i.4xlarge`, 9.5 hours each) produced the gap to
  native per workload, per-row costs from the typed experiment, JFR and CPU profiles, and the
  change 104.6 wall-time attribution. Two findings became changes:
  - the shared-arena close per memory owner, 32-71 % of short LDBC queries (change 124.8);
  - the per-row loop shape, 4-12x of native on filters (change 124.9).
- **Since then:**
  - 124.2-124.7 fixed allocator rounding, carried aggregates, harness limits and typed data, join
    order, count chains, and distinct state;
  - 124.8 cut SF0.1 to 0.23-0.52 of the base tree with shallow idle states (gate pass B) and found
    that deep C-states (C6, 190 µs exit) inflate short-query times of both engines;
  - 124.9 reshaped interpreter and fused loops (laptop: filters 3-9x faster); its AWS gate ran
    only the typed `small` cells.
- **Untested candidates** listed by the first checkpoint and still open: the per-call extend cost
  (640-840 ns per bound node), batched primary-key lookups, morsel parallelism for small sources,
  page reloads at 7 workers, and the `SelectionEdits.tupleCount` cost.
- **The kit** (`benchmark/harness/remote/checkpoint.py`) already provides resumable profiles with
  bounds and drop orders, calibrations, the shared cell and drift repeat, baseline trees,
  per-fork JFR, native cross-checks, memory facts, async-profiler and `perf`, and an offline report.

## Goals

1. Measure the remaining gap to native per workload, worker count, shape, type, and scale after
   changes 124.8 and 124.9, with every number labelled fact or noisy by the noise rule.
2. Decompose the remaining cost (fixed per execution, per row, waiting, JVM) well enough to rank
   candidate problems for the next changes.
3. Collect the evidence each hypothesis family below needs, so the maintainer can accept, reject,
   or reopen an architectural decision (memory model, execution model, code generation) offline.
4. Leave every result reproducible: kit profile, tree, dataset pins, settings, and idle states are
   recorded with each number.

## Non-goals

- Engine changes, new defaults, or decisions inside this change (see the proposal).
- Statistical claims beyond the noise rule: a number from a noisy session supports no decision.

## Hypothesis families

Each measured phase names the families it feeds. "Accept" and "reject" are the maintainer's offline
decisions; the session only collects the evidence listed.

| ID | Question | Evidence |
|---|---|---|
| FC1 | What is the remaining fixed cost per execution made of (prepare, setup, scheduling, drain)? | phase split, attribution, JFR `QueryEvent`/`PreparePhaseEvent`/`PipelineTaskEvent` |
| FC2 | Which allocation sites remain per execution, and do they track fixed cost? | heap per execution, JFR allocation samples by stack, async-profiler `alloc` |
| MM1 | What does the execution region cost in retained memory and resident set under load, against owner arenas? | EXECUTION pool high-water, RSS, NMT, load cells in both modes |
| MM2 | Are the 7-worker page reloads a page-cache size effect? | `BufferManager.load` share and page faults over a memory-budget ladder |
| MM3 | Is the region chunk size neutral within the spread? | region chunk-size sweep |
| MM4 | Does the collector or heap size move the median, or only the tail? | GC variants and heap sizes; GC count and time per 1,000 executions |
| EM1 | How busy are workers at 2, 4 and 7 workers, and where does the scaling efficiency go? | `TaskWorkerEvent` busy time, context switches, per-worker setup share |
| EM2 | What do scheduler handoffs and single-morsel sources cost? | root-task queue time, morsels per source, one-worker-per-pipeline cells |
| EM3 | Which worker policy maximizes throughput and tail latency per client count? | load matrix: workers per query x clients, p50-p99.9 |
| PR1 | Which shapes and types keep the largest per-row gap after 124.9? | typed experiment gap by shape, type, mode |
| PR2 | Is per-row cost stable from cache-resident to DRAM-resident data? | typed `tiny`-`large` ns/row per shape; LLC and dTLB misses |
| PR3 | Where is the crossover between dense and per-row loops by selection density (K7)? | full `KernelLoopBenchmark` density grid, typed filters at 1/10/50 % |
| PR4 | How does scan decode scale with bit width, codec, and frame of reference? | `BitUnpackBenchmark` width ladder 1-64, typed scan per type |
| PR5 | How much of extend is per call (bound node) against per edge? | fan-out ladder, out-degree 1-1,024 |
| CG1 | What does a fused stage still buy over the 124.9 interpreter (K1)? | eager/interpreted per typed shape and LDBC query |
| CG2 | When does compilation repay itself (K4) and is the tiered threshold right? | `RegionCompileEvent` cost, tiered threshold sweep |
| JV1 | How many executions until steady state, and what does an AOT cache change? | execution series, cold start with and without AOT cache |
| JV2 | How much of the per-row speed depends on C2 and auto-vectorization? | `-XX:TieredStopAtLevel=1`, `-XX:-UseSuperWord` cells |
| EN1 | How sensitive is each query to idle-state wake latency, per engine and worker count? | idle-state matrix |
| TR1 | What did each of 124.8 and 124.9 contribute, and did anything regress since 104.7? | tree ladder |

## Decisions

### D1. Two profiles by question, not by data size alone

- **Instance A** answers fixed cost, concurrency, memory, the JVM, and the environment (FC, MM, EM,
  JV, EN, TR) on LDBC SF0.1 and SF1, where queries are short and fixed cost dominates.
- **Instance B** answers per-row work, storage, and code generation (PR, CG) on the typed
  experiment, the fan-out ladder, LDBC SF1, LSQB SF1, and temporal `medium` and `large`.
- Both run calibrations, the shared cell, and the drift repeat (124.1 D2), so the two sessions can be
  compared through the shared cell.

### D2. Shallow idle states by default, idle states as a factor

- The 124.8 gate showed that C6 wake latency changes conclusions for short queries, for both engines.
  Every measured cell runs with C1E and C6 disabled; the kit records `cpuidle` states at the start and
  end of each phase and restores the instance's defaults when the session ends or stops.
- Phase A13 (idle-state matrix) runs a fixed query subset with default and shallow states, both
  engines, interleaved, so EN1 is measured rather than avoided.

### D3. Interleaving and trees

- A comparison of two settings or trees runs inside one cell, interleaved, alternating which runs
  first (as the 124.8 and 124.9 gates did); comparisons across phases are only made through the
  calibrations and are labelled noisy if the session drifts.
- The tree ladder: `2544e2e` (104.7 baseline), `30d5479` (before 124.8), `5692753` (before 124.9),
  and HEAD. Tarballs are made on the laptop with `git archive` (124.1 D3).

### D4. Runner additions are measurement-only

- **Execution series.** Every warm-up and measured execution's wall time per fork, in order, in the
  result document. Bounded: at most 20,000 entries per fork; longer runs keep the first 10,000 and a
  uniform sample of the rest, and say so.
- **Phase split.** The runner already drives prepare, execute, and drain; it records per measured
  execution the time to a prepared statement, to the first batch, and to the end of the drain.
- **Process facts.** Per fork, from `/proc/self/status`, `/proc/self/stat` and the JVM: voluntary and
  involuntary context switches, minor and major page faults, peak thread count, and safepoint count
  and time (`HotspotRuntimeMBean` or JFR). Missing sources are recorded as absent, never as zero.
- **Engine options.** `--engine-option <name>=<value>` sets an allowlisted existing setting:
  `region.chunkBytes`, `join.chunkShift`, `join.hashPartitionBits`, `join.directDensity`,
  `join.directEnabled`, `aggregate.directorySlots`, `codegen.tieredThreshold`. The allowlist is the
  only path; an unknown name or an invalid value fails before any query runs. The result document
  records every option set. The help text says "for measurements only".
- **Load latencies.** Load mode adds p50, p95, p99 and p99.9 per query, and executions per second per
  10-second window, so throughput collapse over time is visible.

### D5. Datasets

- **Typed `large`.** 50 M nodes and 100 M edges, the same generator and seed as `small`/`medium`.
  The manifest pins the generator parameters and native counts; CSV checksums are pinned for `tiny`
  and `small` only, as today. Expected build: about 2 hours and 40-60 GB of disk on the instance.
- **Fan-out ladder.** A seeded generator writes one node table `F(id, bucket, payload)` and one
  relationship table `E(weight)` with six buckets of fixed out-degree 1, 4, 16, 64, 256 and 1,024,
  2^20 edges per bucket (so bucket 1 has 2^20 source nodes and bucket 1,024 has 1,024), plus a
  target node table. Query files per bucket: count of neighbours, sum of an edge property, an edge
  filter at 10 %, and a two-hop count. Native counts, generator parameters, and CSV checksums are
  pinned in the manifest; `check` does not build it.
- **Unchanged:** LDBC SF0.1 and SF1, LSQB SF1, temporal `tiny` to `large`, typed `tiny` to `medium`.
- Datasets that already exist on an instance are reused (the kit checks the build records).

### D6. JMH on AWS

- `LdbcExecutionBenchmark` at the `full` preset over a 12-query set chosen from the 124.1 report
  (the 10 worst gaps and two representative short queries), interpreted and eager, 1 and 4 workers.
- The 124.9 micro-benchmarks use a `grid` setting (2 forks, 3 x 1 s warm-up, 5 x 1 s measurement,
  GC profiler) over the full design grid; the bit-unpack width ladder covers every width 1-64.
- Every other module JMH benchmark runs once at `smoke` with the GC profiler (124.1 D14).

### D7. Profilers

- async-profiler (`cpu`, `alloc`, `wall`) and `perf stat` (cycles, instructions, cache references and
  misses, branch misses, dTLB load misses, context switches, migrations, page faults) per profiled
  cell, as in 124.1 D6. Profiled cells are never timing cells.
- JFR per fork with the project's events and `jfr view` summaries made on the instance, compressed
  with zstd (124.1 D11).

### D8. Phase plans and budgets

Minutes are expected and bound; the expected times come from the 124.1 and 124.8/124.9 sessions and
are recalibrated by the dry run (task 4.3). A protected phase is never dropped. The session bound is
15 hours.

**Profile `checkpoint2-a`:**

| Phase | Families | Content | Expected / bound | Protected |
|---|---|---|---|---|
| `build` | - | HEAD and three tree jars, JMH classes | 25 / 50 | yes |
| `datasets` | - | LDBC SF0.1 and SF1 present | 10 / 30 | yes |
| `calibration-1` | - | calibration | 3 / 25 | yes |
| `shared-cell-1` | - | SF0.1 q03/q08/q20/q26, both engines | 6 / 15 | yes |
| `gaps-a` | FC1, EM1 | native and Ladybug4j (interpreted, eager) at SF0.1 1/2/4/7 and SF1 1/4/7 workers, series and phase split | 140 / 180 | yes |
| `trees` | TR1 | four trees, SF0.1 1 and 4 workers and SF1 1 worker, two interleaved rounds | 100 / 130 | no |
| `memory` | MM1-MM4 | region against owner at SF0.1 1/4/7 and SF1 4; region chunk sizes 256 KiB/1/4/16 MiB; memory budgets 512 MiB/1/2/4 GiB/default at SF1 1 and 7 workers; NMT | 120 / 150 | no |
| `calibration-2` | - | calibration | 3 / 25 | yes |
| `execution` | EM1-EM3 | one worker per pipeline against shared at 2/4/7; load matrix SF0.1 workers per query 1/2/4 x clients 1/4/8/16/32, SF1 1/4 x 1/8/16, both region modes at 16 clients | 120 / 160 | no |
| `jvm` | MM4, JV2 | G1, Parallel, ZGC and Shenandoah x default/1/4 GiB heap at SF0.1 4 workers; C1-only and no-SuperWord at SF0.1 1 worker | 70 / 90 | no |
| `cold-warm` | JV1 | cold start, 10 forks, with and without an AOT cache; 2,000-execution series for 8 queries | 45 / 60 | no |
| `idle` | EN1 | default against shallow states, 7 queries, 1 and 4 workers, both engines | 40 / 60 | no |
| `recordings-a` | FC1, FC2, EM2 | per-query JFR at SF0.1 1/4 and SF1 1; attribution at SF0.1 1/4/7; async-profiler on the 10 worst queries | 75 / 100 | no |
| `jmh-a` | FC1, CG1 | `LdbcExecutionBenchmark`, 12 queries, interpreted and eager, 1 and 4 workers | 75 / 100 | no |
| `repeat-a` | - | drift repeat of `shared-cell-1` | 10 / 20 | yes |
| `calibration-closing` | - | calibration | 3 / 15 | yes |

Expected total: about 14.1 hours. Drop order: `idle`, `jvm:shenandoah`, `trees:round-2`, `jmh-a:t4`,
`memory:chunks`, `execution:sf1`.

**Profile `checkpoint2-b`:**

| Phase | Families | Content | Expected / bound | Protected |
|---|---|---|---|---|
| `build` | - | HEAD jars and JMH classes | 15 / 40 | yes |
| `datasets` | - | typed `large`, fan-out ladder; the rest present | 140 / 240 | yes |
| `calibration-1` | - | calibration | 3 / 25 | yes |
| `shared-cell-1` | - | as on A | 6 / 15 | yes |
| `coverage-b` | - | every workload query once, both engines | 50 / 80 | yes |
| `typed` | PR1, PR2, CG1 | `small` all queries: native, interpreted, eager at 1 worker, core at 4 and 7; `medium` core: native, interpreted, eager at 1, native and interpreted at 7; `large` core: native and interpreted at 1 and 7, eager at 1 | 240 / 300 | yes |
| `fanout` | PR5 | ladder queries, native, interpreted and eager, 1 and 4 workers | 30 / 45 | no |
| `calibration-2` | - | calibration | 3 / 25 | yes |
| `micro-jmh` | PR3, PR4 | 124.9 micro-benchmarks at the grid setting; every module JMH at smoke | 100 / 130 | no |
| `profiles-b` | PR1, PR2 | `perf stat` and async-profiler `cpu`/`alloc` per typed core shape at `small` and `medium`, interpreted and eager | 75 / 100 | no |
| `codegen` | CG1, CG2 | typed and SF1 eager against interpreted with `RegionCompileEvent`; tiered thresholds 1 k/10 k/100 k batches at SF1 and typed `medium` | 50 / 70 | no |
| `lsqb-temporal` | PR1, PR5 | LSQB SF1 and temporal `medium`/`large`, native and interpreted, 1 and 7 workers | 100 / 150 | no |
| `recordings-b` | PR1, FC2 | per-query JFR, typed `medium` core and SF1, 1 worker | 40 / 60 | no |
| `repeat-b` | - | drift repeat | 10 / 20 | yes |
| `calibration-closing` | - | calibration | 3 / 15 | yes |

Expected total: about 14.4 hours, of which 2.3 hours are dataset builds; if `types-large` already
exists the session has an extra 2 hours of slack. Drop order: `recordings-b`, `codegen:tiered`,
`lsqb-temporal:t7`, `profiles-b:medium`, `fanout:t4`, `typed:large-eager`.

### D9. Metrics recorded with every number

- **Timing:** warm median, p95, min, mean, run count, execution series, phase split, and the noise
  label.
- **Correctness:** rows, checksums, and the same-session native cross-check (124.1).
- **Memory:** peak RSS, heap per execution, GC count and time, EXECUTION pool high-water, NMT
  summary where enabled.
- **Process:** context switches, page faults, threads, safepoints.
- **Environment:** tree, profile, phase, CPU set, idle states, frequency governor, steal before
  and after each phase, JDK flags, engine options.

### D10. Report (offline, `checkpoint.py report`)

One table per family plus:
- **Gap tables:** by workload x worker count, by typed shape x type x scale x mode.
- **Cost decomposition:** per LDBC query, fixed against per-row share and the phase split.
- **Candidate problems:** ranked by (gap - 1) x share of total wall time, with the evidence that
  points at a cause (profile frames, allocation sites, waiting time); unexplained wall time is
  listed explicitly.
- **Environment sensitivity:** idle-state, collector and JIT ratios per query.

The binding conclusions go into "Session report" in this design with their exact scope; the full
write-up may become a `docs/not-for-humans` document only with the maintainer's approval.

### D11. Output and size

Results go under `~/session-124-10-<profile>/` on the instance and are fetched to
`.agents-memory/124-10/`. JFR is compressed; async-profiler outputs are collapsed stacks. The
expected total is under 30 GB per instance.

## Risks / Trade-offs

- **[Budget overrun]** -> bounds, the drop order, and protected phases; the dry run recalibrates the
  expected minutes.
- **[Host-side drift, as on 124.1 instance B]** -> calibrations at three points, interleaved
  comparisons, and the drift repeat; cross-phase numbers are labelled noisy when calibrations move.
- **[Typed `large` does not fit]** -> it needs about 40-60 GB of disk and is built before the
  measured phases; if the build fails the `typed` phase skips `large` and records why.
- **[Measurement options leak into production]** -> the runner's allowlist is the only path, the
  options are documented as measurements only, and no engine default changes.
- **[Too many numbers to analyze]** -> every phase names its families, and the report ranks
  candidate problems, so analysis starts from a short list.

## Open questions for the maintainer

- Confirm the instance type (`c7i.4xlarge` as before) and 15 hours per instance, including the
  dataset builds; alternatively, build typed `large` and the fan-out ladder in a short attended run
  before the night.
- Confirm the tree ladder (`2544e2e`, `30d5479`, `5692753`, HEAD) and the 12-query JMH set.
- Confirm that LDBC SF3 stays out of this session.
- Confirm whether the full write-up should again become a `docs/not-for-humans` document.
