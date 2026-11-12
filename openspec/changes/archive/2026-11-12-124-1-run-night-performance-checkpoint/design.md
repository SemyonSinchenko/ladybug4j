# Design

## Context

- **Kit.** `benchmark/harness/remote/` runs numbered phases under bounds:
  - each phase is resumable and skips its finished steps;
  - calibrations run at the start, middle, and end, with the noise rule of the perf-harness spec;
  - the CPU placement keeps the controller on core 0 and gives each measured CPU an idle SMT
    sibling;
  - load mode exists in both runners (104.7).
- **Instances.** `c7i.4xlarge`: Xeon Platinum 8488C, 8 cores × 2 threads, 32 GiB, nominal
  2.4 GHz. The widest setting is therefore 7 workers on cores 1–7 (the 104.7 "wide" placement).
- **Cell durations in session 1047a**, one fork, at least 10 s of warm-up, 30 runs or 60 s:

  | Cell | Duration |
  |---|---|
  | LDBC 30 queries, SF0.1 or SF1, Ladybug4j at any worker count | 6–8 min |
  | LDBC 30 queries, native at 4 or 7 threads | 10–12 min |
  | LSQB q2 and q4 | 1.5–3 min |
  | LSQB long policy, Ladybug4j | 19–21 min |
  | temporal `medium` supported queries | 1 min |
  | temporal `large` supported queries | 2–4 min |
  | 104.6 attribution, per query and setting | about 15–30 s |

- **Dataset builds** (session 104, 2026-11-01): temporal `medium` 2 min, `large` 24 min, LDBC
  SF0.1 under a minute. The LDBC SF1 build has no recorded duration on an instance; the manifest
  bound is 2 hours.
- **Noise.** At 104.7, LDBC cells had a median spread of 26 % (SF0.1) and 35 % (SF1), so most
  were noisy; LSQB and temporal cells were mostly facts. Session 1047b drifted +12.5 % after its
  first calibration.
- **Trees.**

  | Tree | Commit | Contents |
  |---|---|---|
  | B0 | `2544e2e` | 104.7 archived: the tree the last numbers came from (plus its then-uncommitted kit) |
  | B1 | `b41a13d` | 105–107 landed (kernel emitter, consolidated value operations, tiering), before 108 |
  | HEAD | `cd1d7f5` | 124 landed |

  The three trees share the runner command line (load mode and `--one-worker-per-pipeline`
  exist in all). B0 and B1 do not record the memory facts of this change.

## Goals

1. **The small-graph distance to native at HEAD**, per query, cold and warm, at 1, 2, 4, and
   7 workers, with memory and allocation facts.
2. **Regression attribution across B0 → B1 → HEAD** on the same instance and data.
3. **Code generation on medium graphs.** Interpreted against eager and adaptive, and the share of
   time spent in generated regions.
4. **The JVM cold-start tax**, and how much of it an AOT cache removes.
5. **Raw material for offline analysis:**
   - JFR recordings (CPU, allocation, locks, GC, the project events);
   - JMH with `-prof gc`;
   - load-simulation curves;
   - hardware counters and native profiles where available.
6. **Coverage.** Which LSQB and temporal queries run since changes 116–117 and 124.
7. **Experiments along every axis the maintainer named**, each with both engines:
   - data type and query shape (D13);
   - graph size (three ladders, D9 table 5);
   - load (1–16 clients);
   - workers (1–7);
   - execution mode;
   - cold or warm;
   - garbage collector;
   - component microbenchmarks (D14).

## Non-goals

No gate decision, no engine change, and no default-mode change. See the proposal.

## Decisions

### D1. Two profiles, not two halves of one grid

Every comparison a decision may rest on runs on one instance, in one session, with both engines
interleaved. Cross-instance numbers are compared only as ratios.

- **Profile `checkpoint-a` (instance A): small graphs.** A gets the three-tree regression, cold
  start, GC variants, low-level profiling, the SF0.1 load simulation, the typed experiment at
  `types-small`, and the module microbenchmarks. All of these need many short cells and no large
  dataset.
- **Profile `checkpoint-b` (instance B): medium graphs.** B gets the dataset builds (SF1, LSQB,
  temporal `large`, `types-medium`), long queries, SF1 JMH and JFR, the SF1/LSQB load
  simulation, and the typed experiment at `types-medium`.

Alternative: one profile split by phase list, as in 104.7. Rejected, because the two halves need
different datasets, builds, bounds, and drop orders, and a profile name makes `start` and the
report unambiguous.

### D2. Shared cell and drift repeat

Both profiles run the **shared cell**:
- LDBC SF0.1 q03, q08, q20, and q26;
- native at 1 thread and HEAD interpreted at 1 worker;
- 2 forks;
- run after calibration 1 and again just before the closing calibration.

Each profile also repeats its first measured HEAD cell at the end. The report states, per
instance:
- the calibration drift;
- the shared-cell ratio (Ladybug4j / native), compared between instances;
- the HEAD-against-HEAD difference between the first and last run.

That difference is the noise floor below which no regression claim is made.

### D3. Baseline trees are built from tarballs made on the laptop

`.git` is excluded from `remote.sh sync` and is read-only in the container. `git archive <commit>`
only reads, so the laptop writes `build/checkpoint/trees/<commit>.tar` for B0 and B1.

- A new `remote.sh … trees` command uploads them.
- Phase 0 unpacks each tree into `~/ladybug4j-<commit>`, symlinks the shared `.build-cache`, and
  builds only its benchmark jar (`:benchmark:fatJarWithBenchmark`).
- The kit, the query files, and the datasets always come from HEAD.
- A baseline tree runs only `interpreted` (B0 and B1 predate `adaptive` and have no memory
  facts). The report treats the missing fields as absent.

The session records each tree's commit and jar SHA-256 in `trees.json`.

### D4. Memory facts in the Java runner and the native runner

The 104.7 data has no memory facts at all, and the maintainer asked for allocation and memory
consumers. Per query and mode, the Java document gains `memory`:

- **`peakRssBytes`:** `VmHWM` from `/proc/self/status`, read at the end of the fork. It covers
  open, cold, warm-up, and measurement.
- **`heapAllocatedBytesPerExecution`:** the difference of
  `com.sun.management.ThreadMXBean.getTotalThreadAllocatedBytes()` across the measured window,
  divided by the measured executions. It covers all threads, including workers. The sampling sits
  outside each timed execution, so it costs nothing inside the timed window.
- **`gcCount`, `gcTimeMillis`:** the sum over `GarbageCollectorMXBean` across the measured window.
- **`nativeReservedBytes`:** the engine's `MemoryManager` high-water mark for the fork, when the
  public API exposes it. Task 1.1 checks this; otherwise the field is null, and the change adds no
  API for it.

The native runner records `peakRssBytes` from `resource.getrusage(RUSAGE_SELF).ru_maxrss` of its
worker process. Its other memory fields are null. Load documents get `peakRssBytes` per mode.

Alternative: Native Memory Tracking in every fork. Rejected for timed cells, because it costs
time. NMT runs only in the JFR cells (D6), as `-XX:NativeMemoryTracking=summary` with a
`jcmd VM.native_memory summary` snapshot written by the fork before it exits.

### D5. JDK features used through `--jvm-arg`, no engine change

- **AOT cache (JDK 25, JEPs 483/514/515).** A training fork runs the 30 LDBC SF0.1 queries once
  each, with `-XX:AOTCacheOutput=<file>`. Cold forks then run with `-XX:AOTCache=<file>`. The
  class path must be identical, so the cache belongs to the HEAD jar only. Task 1.4 verifies the
  flags on the laptop with the pinned JDK, without timing.
- **GC variants:**
  - G1 (default);
  - `-XX:+UseParallelGC`;
  - `-XX:+UseZGC` (generational in JDK 25);
  - G1 with `-Xmx2g -Xms2g` (a fixed heap separates sizing from collection).
- **Per-fork JFR.** A new runner option, `--jfr <dir>`, starts each fork with:
  - `-XX:StartFlightRecording:settings=profile,settings=<repo>/benchmark/perf/ladybug4j.jfc,filename=<dir>/<query>-<mode>-f<fork>.jfr,dumponexit=true`;
  - `-XX:FlightRecorderOptions:stackdepth=256`.

  Recorded cells are never used for timing tables. The report marks them "recorded".

### D6. Optional low-level profilers on the instance only

`provision.sh` installs them; the build never uses them. A missing tool or a refused permission
skips that step and records it as absent; it never fails the phase.
- **Linux `perf`** (`linux-tools` for the running kernel; `kernel.perf_event_paranoid=1` set by
  sysctl). It provides `perf stat -e cycles,instructions,cache-misses,LLC-load-misses,dTLB-load-misses,context-switches,cpu-migrations`
  for one fork per query and engine. Whether the `c7i.4xlarge` VM exposes the core PMU is recorded
  as found.
- **async-profiler, pinned release with SHA-256** (the maintainer approves the pin in task 1.5).
  - CPU and wall-clock flame graphs that include native frames, kernel frames, and
    FFM arena-close handshakes. JFR does not sample these (104.5, 104.6).
  - Allocation flame graphs for the same forks.

  The release is attached as a `-agentpath` JVM argument to the fork.
- **Native Ladybug:** `perf record -g` on the native worker for the same queries, so the offline
  analysis can compare where the same query spends time in both engines.

If the maintainer does not approve async-profiler, step A11b is dropped and A11a stays.

### D7. Unattended calibration policy

The current requirement stops a session when calibration 1 fails the noise rule. For an
unattended night that wastes the whole night.
- In profiles `checkpoint-a` and `checkpoint-b`, a failed calibration 1 is retried once after
  10 minutes.
- If it fails again, the session records the reason and continues with every number labelled
  noisy.
- Attended sessions (no profile) keep the stop.

The spec delta modifies "Session noise calibration" accordingly.

### D8. Phase plans and bounds

**Common options:**
- **`MEASURE`:** the 104.7 settings: at least 10 s of warm-up, 30 runs or 60 s, fork timeout
  900 s.
- **`TYPED`:** used for the typed experiment (D13), whose queries are many and short. At least
  2 s and at most 5 s of warm-up, 10 runs or 20 s, fork timeout 300 s.
- **Forks.** Timed HEAD LDBC cells at 1 worker run 3 forks, because the LDBC spread was 26–35 %
  at 104.7. Other cells run 2 forks, or 1 where the plan says so.
- **Correctness.** Every Ladybug4j cell is cross-checked against the same session's native cell
  (D10).
- **Session bound.** 9 h 30 min per profile. "Expected" comes from the 104.7 cell durations above
  and, for the typed experiment, from about 7 s per query and engine at `types-small` and about
  10 s at `types-medium`.

**Profile `checkpoint-a` (instance A, small graphs):**

| # | Phase | Content | Expected | Bound |
|---|---|---|---|---|
| A0 | build | HEAD jars, JMH classes of every module, B0 and B1 bench jars from their tarballs, `trees.json`, facts | 20 min | 40 |
| A1 | datasets | LDBC SF0.1; temporal `tiny` and `small`; `types-small` (D13) | 10 min | 35 |
| A2 | calibration-1 | as today, with the unattended policy D7 | 2 min | 25 |
| A3 | shared-cell-1 | D2 | 6 min | 15 |
| A4 | native-sf01 | native LDBC SF0.1 at 1, 4, 7 threads, 1 fork each | 30 min | 45 |
| A5 | head-sf01 | HEAD interpreted LDBC SF0.1: 1 worker × 3 forks, 4 workers × 2, 2 and 7 workers × 1 | 50 min | 65 |
| A6 | trees-sf01 | B0, B1, HEAD interpreted LDBC SF0.1, 1 fork per cell. Round 1 at 1 worker, order B0, B1, HEAD; round 2 at 4 workers, order HEAD, B0, B1 | 40 min | 55 |
| A7 | calibration-2 | | 2 min | 15 |
| A8 | types-small | D13 at `types-small`: all queries native and HEAD interpreted at 1 worker; core shapes HEAD eager at 1; core shapes native and HEAD interpreted at 4 | 70 min | 90 |
| A9 | codegen-sf01 | HEAD eager at 1 and 4 workers, tiered at 1, adaptive at 1; temporal `small` runnable queries interpreted and eager at 1 | 35 min | 50 |
| A10 | cold-start | cold only (`--runs 1`, no warm-up), LDBC SF0.1, 30 queries: native × 5 forks; HEAD × 10 forks; one AOT training fork; HEAD with the AOT cache × 10 forks | 30 min | 45 |
| A11 | jmh-sf01 | `LdbcExecutionBenchmark`, 30 queries × {interpreted, eager} × {1, 4} threads, grid preset, `-prof gc`, pinned | 45 min | 60 |
| A12 | jfr-sf01 | `--jfr` cells with NMT: HEAD interpreted LDBC SF0.1 at 1 and 4, eager at 1; `types-small` core shapes interpreted and eager at 1; `jfr view` summaries; JMH `-prof jfr` for 7 queries | 40 min | 50 |
| A13 | profile-sf01 | (a) `perf stat` per query, HEAD and native, at 1 and 7; (b) async-profiler CPU, wall, and alloc for the 10 worst-gap queries of A4/A5 at 1 worker, and `perf record` of native for the same | 35 min | 45 |
| A14 | attribution-sf01 | the 104.6 attribution (`attribution.py`) over SF0.1, q01, q03, q08, q09, all its settings | 20 min | 30 |
| A15 | load-sf01 | interactive mix (30 LDBC queries on SF0.1); 1, 2, 4, 8, 16 clients; pool of 7 shared and pool of 7 with one worker per query; native and HEAD interpreted; 20 s warm-up, 45 s measurement | 35 min | 45 |
| A16 | micro-jmh | every module JMH benchmark (D14), grid preset, `-prof gc` | 30 min | 40 |
| A17 | gc-sf01 | HEAD interpreted LDBC SF0.1 at 1 worker under the 4 GC variants of D5, 1 fork each | 28 min | 35 |
| A18 | repeat-a | HEAD interpreted LDBC SF0.1 at 1 worker × 1 fork, then the shared cell | 13 min | 20 |
| A19 | calibration-closing | | 2 min | 15 |

- **Totals for A:** expected about 9 h 20 min; the bounds add up to 12 h 20 min.
- **Drop order for A:**
  1. A17
  2. A16
  3. A13b
  4. A15
  5. A9 (tiered and adaptive parts)
  6. A8 (4-worker part)
  7. A14
- A18 and A19 are never dropped.

**Profile `checkpoint-b` (instance B, medium graphs):**

| # | Phase | Content | Expected | Bound |
|---|---|---|---|---|
| B0 | build | HEAD jars, JMH classes, the B0 bench jar from its tarball, facts | 15 min | 40 |
| B1 | datasets | LDBC SF0.1; LDBC SF1 (download and build, first); LSQB SF1 (download and convert); `types-medium` (D13); temporal `medium` and `large` | 90 min | 160 |
| B2 | calibration-1 | D7 | 2 min | 25 |
| B3 | shared-cell-1 | D2 | 6 min | 15 |
| B4 | coverage | one cold run per query, HEAD interpreted and native at 1 worker: LDBC SF1 (30), LSQB q1–q9 (15-minute fork limit each), temporal (34) on `medium`. Records status, diagnostic, rows, and checksums | 45 min | 60 |
| B5 | native-sf1 | native LDBC SF1 at 1, 4, 7; LSQB short set at 1, 7; temporal `medium` and `large` runnable set at 1, 7 | 35 min | 50 |
| B6 | head-sf1 | HEAD interpreted LDBC SF1 at 1 (2 forks), 4, 7; LSQB short at 1, 4, 7; temporal `medium` and `large` at 1, 7 | 45 min | 60 |
| B7 | codegen-sf1 | HEAD eager LDBC SF1 at 1 and 7; adaptive at 1; LSQB short eager at 1 and 7; temporal eager at 1 | 35 min | 50 |
| B8 | calibration-2 | | 2 min | 15 |
| B9 | types-medium | D13 core shapes at `types-medium`: native, HEAD interpreted, HEAD eager at 1 worker; native and HEAD interpreted at 7 | 40 min | 55 |
| B10 | lsqb-long | the 104.7 long policy (3 runs, no warm-up, 30-minute limit): LSQB queries outside the short set that ran in B4, plus q3 with `--memory-budget 24g`; native and HEAD interpreted at 1 and 7, HEAD eager at 7 | 75 min | 100 |
| B11 | load-sf1 | interactive mix (LDBC SF1, 30 queries; a query over 60 s natively leaves the mix) and analytic mix (LSQB short set); 1, 2, 4, 8, 16 clients; pool of 7 shared and one worker per query; native and HEAD interpreted; plus HEAD eager with 1, 8, 16 clients under the one-worker policy; 30 s warm-up, 60 s measurement | 85 min | 105 |
| B12 | jfr-sf1 | `--jfr` cells with NMT: HEAD interpreted LDBC SF1 at 1 and 7, eager at 1, LSQB short at 1 and 7, `types-medium` core shapes interpreted and eager at 1; `jfr view` summaries | 40 min | 50 |
| B13 | jmh-sf1 | `LdbcExecutionBenchmark` on SF1, 30 queries × {interpreted, eager} at 1 thread, grid preset, `-prof gc` | 25 min | 40 |
| B14 | tree-sf1 | B0 interpreted LDBC SF1 at 1 worker, then HEAD again, 1 fork each | 15 min | 25 |
| B15 | repeat-b | shared cell | 6 min | 10 |
| B16 | calibration-closing | | 2 min | 15 |

- **Totals for B:** expected about 9 h 25 min; the bounds add up to 12 h 50 min.
- **Drop order for B:**
  1. B14
  2. B11 (eager part)
  3. temporal `large` parts of B5–B7
  4. B13
  5. B9 (7-worker part)
  6. B12 (`types-medium` part)
- B15 and B16 are never dropped.

The bounds add up to more than the session bound by design. A phase that ends early leaves time
for later ones, and the drop order applies only when the remaining bounds no longer fit. Both
profiles are expected to drop their first one or two items.

### D9. Report tables (offline, from `checkpoint.py report`)

1. **Gap to native per dataset, query, and worker count.** Geometric means, per-query table,
   each number with its spread and fact/noisy label.
2. **Regression across trees.** Per query: B1/B0 and HEAD/B1 at 1 and 4 workers (SF0.1), and
   HEAD/B0 at 1 worker (SF1), against the noise floor of D2.
3. **Code generation.** Eager/interpreted and adaptive/interpreted per query, scale, and type,
   with regions generated and fallen back from the code-generation facts. The fused-region share
   of query time comes from the JFR `RegionCompile` and `OperatorMorsel` events of the recorded
   cells.
4. **Data types.** Per type and query shape: gap to native, eager/interpreted, heap bytes per
   execution, at `types-small` and `types-medium`. A type × shape heat map is the first figure of
   the report.
5. **Graph size.** Gap to native and Ladybug4j time per row against size, along three ladders:
   - LDBC SF0.1 → SF1;
   - temporal `small` → `medium` → `large`;
   - `types-small` → `types-medium`.
6. **Cold start.** Open, prepare, and first execution per query: native, HEAD, and HEAD with the
   AOT cache.
7. **Memory.** Peak RSS, heap bytes per execution, and GC count and time per query and mode.
   Native peak RSS beside them. NMT summaries for the recorded cells.
8. **GC variants.** Median and p95 per query under each collector, relative to G1.
9. **Load.** Throughput and p50, p95, and p99 against clients, per mix, policy, engine, and mode.
10. **Hot spots.** Per recorded query:
    - top methods (`jfr view hot-methods`);
    - allocation by class and by site (`allocation-by-class`, `allocation-by-site`);
    - contention and GC pauses;
    - the project events per operator;
    - async-profiler flame graphs (HTML) where present.
11. **Microbenchmarks.** Every module JMH result (D14), time and B/op.
12. **Coverage.** Status per workload query at HEAD, against 104.7.
13. **Hardware counters.** IPC, and cache and TLB misses per query and engine, where present.

The report writes `report.md` and `report.json` next to the results. The session report in this
design.md keeps only the summary numbers with their exact scope.

### D10. Correctness without committed SF1 captures

LDBC SF1 has committed table counts only. Every Ladybug4j cell on a dataset without committed
query captures is checked against the same session's native cell of the same query: row count
and order-insensitive checksum. The report lists every disagreement. A cell that disagrees is
excluded from every timing table, as the "Correctness gates timing" rule requires. Committed
captures (SF0.1, LSQB, temporal `small`) are still checked as today.

### D11. Output layout and size

Results go to `~/session-124-1-<profile>/`, with one directory per phase. JFR files are kept
(estimated 5–15 GB per instance) and compressed with `zstd` at the end of each JFR phase.
Async-profiler output is HTML plus collapsed stacks. The maintainer provisions at least 200 GB of
gp3 storage per instance. `remote.sh fetch` copies everything into `.agents-memory/124-1/<profile>/`.

### D12. Unattended operation

- `remote.sh start <profile>` starts the session in tmux. The session needs no input after that.
- The agent polls `remote.sh status` about once an hour while the maintainer sleeps. If the
  session process ended without finishing, the agent restarts it, which resumes the session.
- The agent does not edit or re-sync the kit during the night, with one exception: a kit defect
  that stops a profile in its first half. The agent then stops the tmux session, fixes the
  defect, re-syncs, resumes, and records the fix in "Session report".
- Polling depends on the maintainer's laptop staying awake. The sessions do not: they finish
  either way, and `fetch` runs in the morning.

### D13. Typed experiment: one generated dataset, type × shape × size

No pinned dataset holds every supported type at a size where per-value costs show. The fixture
databases (`int-widths-db`, `floats-db`, `temporal-db`) hold tens of rows. The maintainer asked
for experiments across data types, so this change adds one deterministic generated dataset,
built like the temporal datasets of change 103:
- a seeded stdlib generator;
- CSV written under the build cache;
- one database built with the released `lbug_cli`;
- the manifest pins the generator parameters, the CSV checksums at `types-small`, and the native
  table counts.

Query results are not committed; D10 checks them against native in the same session.

**Schema.**
- **Node table `T`:**
  - `id SERIAL`;
  - `bucket INT8`, uniform over 0–99, the group-by key;
  - one column per type family:

  | Family | Columns |
  |---|---|
  | integers | `BOOL`, `INT8`, `INT16`, `INT32`, `INT64`, `UINT8`, `UINT16`, `UINT32`, `UINT64`, `INT128` |
  | floating point | `FLOAT`, `DOUBLE` |
  | decimal | `DECIMAL(18,4)`, `DECIMAL(38,10)` |
  | temporal | `DATE`, `TIMESTAMP`, `TIMESTAMP_NS` |
  | strings | `STRING` short with low cardinality (100 values, dictionary-friendly); `STRING` long with high cardinality (about 40 bytes, unique) |
  | nested | `LIST(INT64)` of length 0–8, `ARRAY(DOUBLE, 4)`, `STRUCT(a INT64, b STRING)`, `MAP(STRING, INT64)` |

  - a 10 % null variant of `INT64`, `DOUBLE`, `DECIMAL(18,4)`, and long `STRING`.
- **Relationship table `E(FROM T TO T)`:** uniform random targets with properties `w INT64`,
  `x DOUBLE`, `ts TIMESTAMP`, and `s STRING`.

Numeric values are uniform over a known range, so the generator computes exact filter thresholds
for selectivities of 1 %, 10 %, and 50 %. A type that the `v0.22.1` CSV reader cannot load (task
2.1 checks `UINT128`, `MAP`, and `ARRAY`) is left out and recorded in the manifest with the reason.

**Scales.**

| Scale | Nodes | Out-degree | Edges | Instance |
|---|---|---|---|---|
| `types-tiny` | 10 k | 4 | 40 k | laptop dry runs and offline tests only |
| `types-small` | 1 M | 4 | 4 M | A |
| `types-medium` | 10 M | 2 | 20 M | B |

**Query shapes**, generated from templates into a committed query file per scale, each file
pinned by SHA-256:
1. `scan`: `RETURN count(n.c)`;
2. `filter-1`, `filter-10`, `filter-50`: a comparison at that selectivity, then `count(*)`;
3. `expr`: a depth-4 arithmetic or temporal predicate (numeric and temporal only), the shape that
   fusion targets;
4. `agg`: `min`, `max`, and `sum` or `avg` where defined;
5. `group`: `sum` or `count` grouped by `bucket`;
6. `topk`: `ORDER BY n.c LIMIT 10`;
7. `distinct`: `count(DISTINCT n.c)`;
8. `extend`: `MATCH (a:T)-[e:E]->(b:T) WHERE e.<p> < k RETURN count(*)` for each edge property;
9. `nested`: `size`, `list_contains`, struct field filter, map lookup.

Two facts found at `v0.22.1` while generating the queries (2026-11-11):
- native binds no `count`, `min`, `max`, or `sum` over `DECIMAL` (Binder exception), so the
  decimal columns get only scan (as `IS NOT NULL`), filters, `expr`, and `topk`;
- a `sum` over an unsigned column returns `UINT128`, which the result checksum does not define,
  so unsigned columns use `max` instead.

Every type loads from CSV, so the manifest's `excludedTypes` is empty. All shapes over all
columns make 202 queries, and all 202 run natively at `types-tiny`. The **core shapes** are `scan`, `filter-10`,
`expr`, `group`, and `extend`, about 80 queries; `types-medium` runs only those. The value
generator and the thresholds are tested offline. The `check` gate validates only the query files
and the pins; it never builds the dataset.

**Make targets:**
- `make types-dataset SCALE=tiny|small|medium` builds a scale;
- `make types-queries` regenerates and pins the query files.

### D14. Module microbenchmarks

Every existing JMH benchmark runs once with the grid preset and `-prof gc` (A16):
- common: vector views, selection iteration, scratch allocation, lease lifetime, governor
  admission;
- storage: page read and storage read;
- function: string kernels and vector ID hash;
- codegen: generated filter;
- processor: order by and skip/limit;
- main: pipeline, hash join, aggregate.

These isolate per-component costs and allocation without the end-to-end noise. The spike grid is
excluded: it measures the 104 spike variants, not HEAD's kernels.

## Risks / Trade-offs

- **[LDBC SF1 build time is unknown on an instance]** → B1 has a 130-minute bound and builds SF1
  first. If SF1 fails, B6, B7, and B10–B13 report the missing dataset per step, and LSQB and
  temporal still run.
- **[LDBC cells are noisy]** → 3 forks at 1 worker, the D2 noise floor, and the fact/noisy labels.
  JMH (A10, B12) gives tight per-execution numbers for the same queries.
- **[Baseline trees may not build on a fresh instance]** (dependency downloads, Gradle cache) →
  each tree's build is a non-required step, and A6 and B13 skip a missing tree and record it.
- **[AOT cache flags misbehave with the fat jar]** → A9 records the failure and keeps the plain
  cold forks.
- **[The VM hides the PMU]** → recorded as absent (D6).
- **[JFR and profilers distort time]** → recorded cells never feed a timing table.
- **[The typed dataset at `types-medium` takes long to generate and load]** → generation is
  stdlib Python, about 3–5 GB of CSV. B1 builds it after SF1 and LSQB, under its own step bound,
  and a failure skips B9 and the typed part of B12.
- **[A type does not load natively from CSV]** → it is left out with the reason recorded (D13);
  the other types still run.
- **[q3 with a 24 GiB budget may exhaust the 32 GiB instance]** → the fork timeout and the
  runner's memory limit apply. The OS keeps about 6 GiB. A failure is recorded and the phase
  continues.
- **[Instance drift, as in 1047b]** → D2 and D7. A drifting session's numbers are labelled noisy
  but still analyzed for shape.

## Open questions for the maintainer

1. Approve the async-profiler pin (D6), or drop A11b.
2. Approve the unattended calibration policy (D7).
3. Confirm the baseline trees `2544e2e` and `b41a13d` (D3).
4. Storage per instance of at least 200 GB (D11, D13), and the same availability zone for both
   instances.
5. Approve the typed dataset and its make targets (D13). They are the only new dataset of this
   change.

## Session report

### Setup (2026-11-11, before the sessions)

- **Instances.** The maintainer provided the two `c7i.4xlarge` instances of change 104.7
  (us-east-1f, Ubuntu 26.04.1, 120 GB root volumes, not the 200 GB of D11).
  - The host `ec2-3-238-196-243` already held every 104.7 dataset, so it runs profile
    `checkpoint-b`.
  - The host `ec2-100-48-47-7` runs `checkpoint-a`. LDBC SF0.1 and temporal `tiny` were built
    there before the session.
  - The dataset pins did not change between `2544e2e` and HEAD, so the existing builds were
    reused.
- **Disk.** 120 GB is enough because the typed CSV files are removed after each build
  (`datasets.py types` regenerates them from the seed). `types-medium` is a 4.26 GB database
  after a 7-minute generate-and-build on instance B.
- **Profilers.**
  - async-profiler 4.6 is pinned by SHA-256 in `provision.sh` (approved by the maintainer).
  - Linux `perf` comes from `linux-tools` for the running kernel, with `perf_event_paranoid=1`.
  - The VM exposes cycles, instructions, branch misses, and dTLB misses. `LLC-load-misses` is
    not supported, and the cache-reference and cache-miss counters read 0.
- **Tree.** Both sessions ran the uncommitted working tree on HEAD `cd1d7f5`, because the
  maintainer was away and commits happen only from the host. `session-sync.json` on each
  instance records the uncommitted path count.
- **Dry run.** The dry run of `checkpoint-a` on instance A (SF0.1 and temporal `tiny`, short
  settings) passed every phase up to `load-sf01`, including the AOT training (a 43 MB cache),
  the recorded cells with `jfr view` summaries and NMT, JMH with the mode parameter, and
  `perf stat`. Phases `gc-sf01`, `repeat-a`, and the profile-B phases were not dry-run.
- **Typed queries at `types-tiny`** (laptop, correctness only):
  - all 202 run natively;
  - Ladybug4j runs all 202 in interpreted and eager mode after the decimal thresholds became
    integer casts, since a runtime STRING-to-DECIMAL cast is unsupported (`LBJ-binder-unsupported-casts`);
  - every result equals native's (rows and order-insensitive checksum).
- **Start.** Both sessions started at 22:27 UTC.

### Sessions (2026-11-11 22:27 UTC to 2026-11-12 07:03 UTC)

**Scope.**
- Two `c7i.4xlarge` (us-east-1f), tree HEAD `cd1d7f5` plus the uncommitted kit, placement as in
  104.7 (controller on core 0, "wide" = cores 1-7).
- Neither session dropped anything. The phases that overran their bounds and lost cells:
  - A `codegen-sf01`: native temporal `small` cut;
  - A `jfr-sf01`: JMH under JFR lost, later rerun in `extra-a`;
  - B `native-sf1`, `head-sf1`, `codegen-sf1`: every temporal `large` cell at 7 workers lost;
  - B `types-medium`: 7-worker cells lost;
  - B `jfr-sf1`: partial recordings.
- Raw data is in `.agents-memory/124-1/` (not authoritative).

**Stability: both sessions are not stable, so every absolute number below is noisy.**

| Session | Calibration JMH median | Native calibration median | Shape of the drift |
|---|---|---|---|
| A | 4,587 -> 4,649 -> 5,033 ns (+9.7 %) | +9.4 % | the machine slowed for both engines alike |
| B | 5,027 -> 10,029 (+99.5 %, at 01:53) -> 4,395 ns | 329 -> 653 -> 291 ms | steal time negligible: a host-side slowdown that steal does not show |

On B, the same HEAD SF1 cell ran 20 % faster at 06:50 than at 00:05. B numbers from before about
06:30 that compare two different phases are therefore unreliable. Same-cell, interleaved
comparisons hold: the shared cell, the old trees, the load cells, and native beside Ladybug4j
within one cell. The shared cell's gap agreed between instances and between start and end
(A 17.3 and 17.8, B 17.6 and 17.5).

**Correctness.**
- **Same-session native cross-check.** Every Ladybug4j result equals native's in every gap cell,
  except:
  - `f-topk` at `types-small`: `ORDER BY` a FLOAT column `LIMIT 10` returns different values
    from native. Open defect.
  - `d-group` and `dn-group` at 4 workers: a parallel `sum(DOUBLE)` depends on the order of
    addition in both engines. A query-design artifact, not a defect.
- **Defects found by the coverage pass at temporal `medium`:**
  - 9 path control queries fail an allocator invariant (`IllegalStateException`: "allocator
    handed out 24250000 bytes ... expected the pinned rounded target 33554432");
  - `a06_risk_score_case` (both variants) fails with "Cannot evaluate expression with type
    AGGREGATE_FUNCTION";
  - `b02_fan_in_window_ctl` and LSQB q3 stop at the 4 GiB per-query limit.
- **Harness gap.** `--memory-budget` does not raise the per-query limit, so the q3 run with 24 GB
  measured nothing.
- **Coverage.** LDBC SF1 30/30. LSQB 8/9 (q5-q9 run since 116-118). Temporal `medium`: 8 ok, 14
  unsupported, 12 failed.

**Summary numbers (geometric means, all noisy).**

*Gap to native:*

| Workload | Gap |
|---|---|
| LDBC SF0.1, 1 / 4 / 7 workers | 8.8 / 3.9 / 3.1 |
| LDBC SF1, 1 worker | 6.9-8.7 (drift-bounded) |
| LDBC SF1, 4 / 7 workers | 3.8 / 4.0 |
| LSQB q2+q4, 1 worker | 12.0 |
| LSQB long queries (q1, q5-q9), 1 / 7 workers | 45 / 47 |
| temporal `medium`, 1 worker, 8 runnable queries | 2.5 |

*Typed experiment, gap to native:*

| Scale | Interpreted | Eager |
|---|---|---|
| `types-small` | 3.0 | 2.1 |
| `types-medium` | 2.6 | 1.8 |

Gap by shape at `types-small`:
- count-distinct 0.72, faster than native;
- expression 2.3;
- scan and group 2.6;
- top-k 3.6;
- aggregates 4.0;
- filters 4.4;
- extend with an edge filter 9.5.

*Regression across trees (interleaved, two rounds on A):*

| Comparison | Result |
|---|---|
| HEAD vs B0 at SF0.1, 1 worker | 1.052 and 1.078 |
| HEAD vs B0 at SF0.1, 4 workers | 1.022 and 1.008 |
| HEAD vs B0 at SF1, 1 worker | 0.912 (B) |

The split between 105-107 and 108-124 is not stable between rounds.

*Code generation, eager / interpreted:*

| Measurement | Result |
|---|---|
| Runner cells, SF0.1 | 0.97 (1 worker), 0.86 (4 workers) |
| JMH per execution | 0.83 (SF0.1, 1 worker), 0.85 (SF0.1, 4 workers), 0.79 (SF1) |
| Typed experiment, core shapes | 0.70 (`small`), 0.67 (`medium`) |

Tiered is 0.94 and adaptive 1.01-1.02 of interpreted.

*Cold start* (open + prepare + first execution, SF0.1): native 114 ms, Ladybug4j 1,869 ms,
Ladybug4j with a JDK AOT cache 1,139 ms.

*GC variants vs G1:* Parallel 1.01, ZGC 1.08, G1 with a fixed 2 GB heap 1.05.

*Load (executions per second, Ladybug4j against native):*

| Mix and policy | Ladybug4j | Native |
|---|---|---|
| SF0.1 interactive, one worker per query, 8 clients | 442 | 4,802 |
| SF1 interactive, one worker per query, 8 clients | 61 | 487 |
| LSQB analytic, one worker per query, 8 clients | 1.1 | 7.1 |

Eager mode does not change throughput.

*Memory, median heap per execution:*

| Cell | Median heap per execution | Largest | Peak RSS |
|---|---|---|---|
| SF0.1 | 218 KB | | |
| SF1 | 428 KB | 1.9 GB (one query) | at most 442 MB |
| `types-medium` | 2.4 MB | 4.3 GB (one query) | at most 821 MB |

The decision (task 6.2) is pending the maintainer.

### Maintainer decision (task 6.2, 2026-11-12)

- **Follow-up changes, inserted after 124.1 in the order table:**

| Change | Topic |
|---|---|
| 124.2 | allocation rounding above Arrow's chunk size |
| 124.3 | carried aggregates in later clauses |
| 124.4 | harness: per-query limit option, typed data without `-0.0` and order-dependent sums |
| 124.5 | native join-order parity (LSQB q3, q6, temporal `b02`) |
| 124.6 | count-chain rewrites (LSQB q1, q9) |
| 124.7 | distinct aggregate state per entry |
| 124.8 | one shared arena per query execution |
| 124.9 | kernel loop contract |

- **Default per-query memory limit:** unlimited, so the effective limit is the database budget, as
  in native. The option stays. The contract edit of `Limits` is approved and is carried out by
  change 124.4.
- **Native's `-0.0` top-k behaviour:** not recorded as a spec scenario. The typed data avoids
  negative zero (change 124.4).
- **Instances:** stopped after the sessions, not terminated, and the datasets stay on them.
- **Still open:**
  - reopening 104.5 D1 (change 124.8);
  - narrowing K7 (change 124.9);
  - the AGENTS.md edits proposed by 124.8 and 124.9;
  - the fate of changes 129 and 132.
- **The full write-up** is `docs/not-for-humans/benchmark-2026-11-checkpoint.md`, approved as a
  `docs/not-for-humans` exception.

### Stale requirements (sweep before archive, 2026-11-12)

This change's deltas modify `benchmark/perf-harness` "Session noise calibration" and add new
requirements. The sweep of `openspec/specs/benchmark/*` found the following requirements still
true with the new fields and modes; none needs a delta:
- "Benchmark result document" lists required fields and does not exclude new ones; the `memory`
  object is added by the new requirement.
- "Load result document" is likewise not exclusive; `peakRssBytes` is added per run.
- "Runner help describes its formats" holds because the help names the new fields.
- "Scripted remote measurement session" holds for profiles.
- "Native runner result document" holds.
