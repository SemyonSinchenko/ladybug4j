# Design

## Decisions

### D1. Instances and hours

Maintainer decisions: three instances, each session within 12 hours (15 at most), because an
18-hour session risks too much (2026-11-15, during change 125); no earlier Ladybug4j tree in the
session (2026-11-16, D2). Expected minutes from the 124.15 phase times (`EXPECTED` in
`checkpoint3.py`); each instance carries about 25 minutes of fixed cost (build, three
calibrations, shared cell, repeat):

| Profile | Timing phases (expected minutes) | Diagnostic phases (D4) | Total |
|---|---|---|---|
| `checkpoint4-a` (LDBC) | gaps-a 135 (SF1 1 worker with three forks), cold-warm 35, idle 8, jvm 30, memory 80 | recordings-a extended 120, JIT logs 40, native profiles 40, jmh-a 76 | about 10.5 h |
| `checkpoint4-b` (typed) | coverage-b3 45, typed3 310, fanout 25, idle-b 65, typed-large-repeat 30, memory-large 40 | profiles-b 60, recordings-b 41, native profiles 30 | about 11.5 h |
| `checkpoint4-c` (graph workloads, codegen, kernels) | lsqb-temporal 300 (a lower bound), codegen3 135 | micro-jmh 76, kernel twins 40, perfasm 30, temporal recordings 40, string facts 15 | about 11.3 h |

The tree ladder of 124.15 (`trees3`, 85 minutes) and the base-tree cells are gone; the native
cells every family already runs carry the decision. Typed `large` is built on B only. Drop order
per profile, first dropped first: A `memory`, `jvm`, `jmh-a:t4`, `idle`; B `idle-b`,
`memory-large`, `typed-large-repeat`, `fanout:t4`; C `lsqb-temporal:t7`, `perfasm`,
`micro-jmh`. Diagnostic phases of the thesis tables' worst queries are never dropped before timing
phases that have no diagnostic counterpart. The hours are re-estimated when the profiles are
written; the split moves phases rather than exceeding 12 hours.

### D2. Ratios against native from one session

Every ratio the report states divides a Ladybug4j cell by the native cell of the same query,
dataset, worker count and session, run interleaved on the same host. No earlier Ladybug4j tree is
measured (maintainer, 2026-11-16: the project is an unpublished experiment; only the gap with
native matters). The comparison with change 124.15 is computed offline from its fetched results by
the existing cross-session comparison and is labelled context.

### D3. Thesis tables

The report answers the two thesis parts of the proposal:

- **Same class on small and medium data.** Per query of LDBC SF0.1 and SF1, typed `small` and
  `medium`, the fan-out ladder, LSQB SF1 and temporal `medium`: the Ladybug4j / native ratio at 1
  and 4 workers, and, for every query measured at two scales of one workload, the fit
  `t_ladybug4j = a + b * t_native` across the scales, so a constant overhead (`a`) is separated from
  a per-row factor (`b`). The tables list the ratio distribution (median, geometric mean, worst
  five) per workload and per query class, and every query whose ratio grows with scale.
- **Wins on medium and larger data.** Typed `medium` and `large` core shapes (`scan`, `filter-10`,
  `expr`, `group`, `extend`) and temporal `medium` and `large`, interpreted, eager and adaptive
  against native: which shapes Ladybug4j wins, by how much, and the codegen share of the win.

The report states where Ladybug4j stands on each part; it does not decide the thesis.

### D4. Diagnostic recordings for offline analysis

Profiled forks are never timing cells. Per profile, on the queries of its thesis tables (all
queries where the run fits, otherwise the ten worst ratios and the five best):

- **Flight recordings** with the JDK `profile` settings, the project's events, and the JIT events
  (`jdk.Compilation`, `jdk.CompilationFailure`, `jdk.Deoptimization`, `jdk.CompilerInlining`,
  `jdk.CodeCacheFull`), per query and mode.
- **async-profiler** CPU (1 ms), wall (5 ms), allocation (256 KiB) and lock profiles as JFR files,
  per query; the warm-up is cut away offline by the fork's measured window, as the agent's
  `delay` is ignored by async-profiler 4.6.
- **Compilation logs**: `-XX:+LogCompilation` per query in a separate fork, so inlining decisions,
  failed inlines and deoptimizations of hot kernels can be read offline.
- **JMH** with the GC profiler (LDBC execution benchmark, the module micro-benchmarks) and, for the
  Vector API kernels and their scalar twins, `perfasm` where `hsdis` and `perf` run on the instance;
  where they do not, the session records why.
- **Native**: the per-operator profile of every query (`PROFILE` through `liblbug`) and a `perf`
  CPU profile of the native runner on the same queries, so operator time can be compared with
  Ladybug4j's per-operator attribution.
- **Hardware counters**: `perf stat` (cycles, instructions, cache and branch misses) for native and
  Ladybug4j per typed core shape where the instance exposes the counters; absent counters are
  recorded as absent.

Every recording is listed in the session's diagnostic index (query, engine, mode, workers, kind,
file).

### D5. Absorbed checks (maintainer, 2026-11-16)

Former drafts 146, 148, 149 and 150 were removed and their questions moved here; the session report
answers each, and a follow-up change is drafted only where the answer shows a win:

| Former | Question in this round | Evidence already recorded |
|---|---|---|
| 146 | Modes per query (cold, warm, 1 and 4 workers) on LDBC and the class A queries that run; per-operator attribution and the Amdahl ceiling; change 104 kill criteria; change 107 D9 default-mode rule; continue, re-aim or narrow | Change 134: eager / interpreted LDBC SF0.1 1.04 (t1), 1.05 (t4), typed `small` 0.93; adaptive 1.01 and 0.99; the rule keeps `INTERPRETED` |
| 148 | Each Vector API kernel and SIMD block against a plain scalar loop under C2 (JMH smoke over density, null fraction, ASCII, length, batch size) and end to end; a kernel without a win is listed for removal | `kernel-decisions.md` records |
| 149 | ASCII-eligible string rows per workload; decode time in integer, date and timestamp codecs that encoded-domain comparisons could skip | Change 133: string decode shares |
| 150 | String-predicate share per workload; dictionary repetition of every filtered string column | Change 133 E2 (names 2.6-3x, text unique); change 132 profiles: string predicates 0-0.6 % of nine LDBC queries, 1.9 % of q17 |

The class A queries of change 103 that need change 145's temporal functions are skipped, as their
full end-to-end gate moves to the temporal thesis gate.

### D6. Session report and decision

Setup and stability, coverage and correctness, the thesis tables (D3), the ranked places where
wall time goes with the diagnostic files behind each (D4), the absorbed checks (D5), the offline
comparison with 124.15 as context, and the maintainer's decision on the order that follows.

## Maintainer's answers (task 1.1, 2026-11-16)

- **Baseline.** Ladybug4j against native only; no earlier Ladybug4j tree in the session. The
  comparison with 124.15 is offline context (D2).
- **Goals.** Where Ladybug4j stands on both thesis parts (D3), and data for offline analysis of
  where wall time goes and where C2 struggles (D4), rather than per-change attribution.
- **Hours.** Three instances, 15 hours each approved; the sessions start on the night of
  2026-11-16 and run unattended.
- **Extra cells.** When the first results show something suspicious or worth checking, the agent
  may extend the round with further hypothesis cells.
- **SF3, SF10.** Not added.
- **Disk.** Old tree copies on the instances may be removed if space runs short; session results
  are kept.

## Applied plan (tasks 2.1-2.3)

- **Kit.** `checkpoint4.py` on top of `checkpoint3.py`; `remote.sh` runs `checkpoint4-*` into
  `~/session-135-<profile>`. New phases: `gaps-a4` (adaptive at 1 and 4 workers, two forks at one
  worker), `cold-modes` (former 146 cold, per mode), `typed4` (adaptive at typed `medium` and
  `large` core), `lsqb-temporal4` (temporal `medium` per mode, warm and cold), `diag-a`, `diag-b`,
  `diag-c`, `kernels`, `string-facts`.
- **Former 148.** Both Vector API kernels (`AsciiVectorKernels`, `VectorHashFunctions`) and the
  D10 bitmask block already have JMH benchmarks that run the scalar and the vector path side by
  side (`StringKernelBenchmark`, `VectorIdHashBenchmark`, `KernelLoopBenchmark`,
  `CompareToBitmaskBenchmark`), so no new benchmark code is needed: `kernels` runs them at the
  smoke preset and again with `perfasm` (`-Pprof` passes a JMH profiler to the `jmh` task).
  `hsdis` is the JDK's Capstone plugin compiled on the instance from `src/utils/hsdis` of
  jdk25u (the Ubuntu FCML package lacks `decode_instructions_virtual`).
- **Measured window.** The runner records per fork the wall-clock start and end of the measured
  executions (`measuredWindow`), so an async-profiler recording of the whole fork is cut to the measured
  executions offline (async-profiler 4.6 ignores its `delay` option).
- **Native per-operator profiles.** `native_profile.py` runs each query five times, then once as
  `PROFILE`, and keeps native's profile text.
- **String facts (formers 149, 150).** `string_facts.py` reads, per STRING property of every node
  table, rows, distinct values and ASCII rows through native (`regexp_matches`); the filtered
  columns are picked from the query texts in the report.

## Session report (task 3.2, 2026-11-16 to 2026-11-17)

### Setup and stability

- Three c7i.4xlarge instances (16 vCPUs, us-east-1), shallow idle states (C1E and C6 off) during
  every timing cell, restored after each session. Sessions: A 2026-11-16 22:20 to 07:38 UTC, B
  22:18 to 12:27 UTC (and 15:08-16:06 UTC to re-record 75 deleted CPU recordings), C 22:18 to
  16:40 UTC (the maintainer allowed more than 15 hours). Diagnostic index: A 2480 files, B 1746,
  C 798; nothing absent. The follow-up hypothesis cells ran on A after its session (07:35 to
  11:05 UTC).
- Stability verdicts: A failed only on its closing calibration (+99 %), which overlapped the start
  of the follow-up chain (a stale `session stopped` line released it three minutes early);
  calibrations 1 and 2, which bracket every A timing phase, agree. B drifted +7.5 % (JMH) and
  +8.0 % (native) between calibrations 1 and 2; the typed `large` repeat four hours later is
  1.078x the first run (median 1.07, 17 of 92 queries beyond 10 %). Every thesis ratio pairs
  native and Ladybug4j interleaved on one host (D2), so the drift cancels in the ratios; a typed
  `large` ratio carries about +-8 %.
- Kit faults found and repaired during the session (all recorded with their reruns):
  - C's temporal cells were skipped because the runnable-query filter reads a coverage phase only
    profile B has; `Checkpoint4.temporal_runnable` now runs one coverage pass first.
  - The fit check counts every fork at its full measurement window, so the cold cells (COLD's
    60 s window) and two other cells were skipped although they take minutes; cold windows are
    now 10 s, and the remaining skipped cells were rerun by hand (cold AOT, typed `large` repeat).
  - Profiled forks stopped after 10 runs, so a sub-millisecond query's measured window held a
    dozen samples; async-profiler and native `perf record` forks now run up to 20000 runs.
  - A resumed session's drop planner counts a nearly finished phase at its full expected time;
    `plan_drops` now honours `expectedRemaining` from the session state.
- Coverage and correctness: LDBC SF1 30/30, LSQB 9/9, fan-out 24/24, typed `small` 202/202 equal
  native by rows and order-insensitive checksum; temporal `medium` runs 20 of 34 queries (14 need
  change 145's temporal functions).

### Thesis tables (ratio = Ladybug4j / native warm median, same session and host)

| Workload | 1 worker interpreted | eager | adaptive | 4-7 workers interpreted | 124.15, 1 worker |
|---|---|---|---|---|---|
| LDBC SF0.1 (30) | 3.03 | 3.18 | 3.17 | 1.00 (t4), 0.88 (t7) | 6.09 |
| LDBC SF1 (30) | 2.81 | 2.94 | - | 1.46 (t4), 1.33 (t7) | 5.66 |
| Typed `small` all (202) | 2.05 | 2.07 | - | - | - |
| Typed `medium` core (92) | 1.76 | 1.63 | 1.70 | 1.88 (t7) | - |
| Typed `large` core (92) | 1.62 | 1.59 | 1.58 | 1.75 (t7) | - |
| Fan-out ladder (24) | 4.12 | 4.00 | - | 4.01 (t4) | 5.13 |
| Temporal `medium` (20) | 0.65 | 0.62 | 0.63 | 0.74 (t4), 0.75 (t7) | - |
| LSQB short (2) | 3.41 | - | - | 4.63 (t7) | - |

Geometric means. Typed `large` core per shape, 1 worker, interpreted / eager: `expr` 1.02 / 0.65,
`scan` 1.28 / 1.40, `filter-10` 1.91 / 2.18, `group` 2.20 / 2.38, `extend` 6.18 / 6.60; temporal
expressions (`dt`, `ts`, `tsns`) 2.6-3.3. Native is pathologically slow on `u64`, `INT128` and
`DECIMAL` arithmetic (`u64-expr` 34 s native against 0.57 s eager; `i128-expr` 62 s against 1.5 s),
which gives Ladybug4j 5-50x there; eager halves decimal expressions (`dec18-expr` 0.51 to 0.17).

**Same class on small and medium data: not yet.** At one worker the fit
`t_ladybug4j = a + b * t_native` over SF0.1 and SF1 gives a median constant of about 0 ms and a
median factor of 3.2 (typed: factors 1.8-2.8, `extend` 5.6), so the gap is a per-row factor, not a
constant overhead. With 4 and 7 workers Ladybug4j is at or below native on LDBC SF0.1. Two
measurement effects inflate the one-worker numbers (below), and one point-lookup defect grows with
data size; with them removed the steady-state one-worker gap on the ten worst LDBC queries is
2.4x (SF0.1) and 3.2x (SF1).

**Wins on medium and larger data: only on arithmetic.** Generated code wins on expressions (0.65x
native on typed `large`, 1.6x over interpreted) and Ladybug4j wins temporal `medium` (0.64x) in
every mode, the latter without help from code generation. Scans, filters, grouping and extension
stay 1.3-6x behind, and eager or adaptive do not move them.

### Where the time goes (diagnostic index: 2480 files on A, 1671 on B)

1. **Warm-up length, not steady state, in the one-worker cells.** On the ten worst LDBC queries,
   a 60-90 s warm-up instead of the cells' 10-30 s lowers the ratio to native from 4.17 to 2.44
   (SF0.1) and 4.69 to 3.16 (SF1). A second CPU for the JVM does not help (3.61, 4.99): the cost
   is code that is not yet compiled, not compiler threads sharing the core. During a short query's
   measured window the C2 thread still takes 40-55 % of the pinned CPU for about 16 s. C1-only
   execution is 2.37x slower than the default. The warm-up rule (stable spread) does not see the
   compiler.
2. **Per-JVM steady states (bimodal forks), caused largely by OSR inlining.** Eight forks per
   query: q11 3.5-7.6 ms, q19 2.5-12.7 ms, q12 1.4-4.5 ms (adaptive), q17 2.1-5.5 ms; no
   recompilation storm. In a slow q19 fork C2 compiled
   `HashTable$WorkerPartitions.appendEntries` three times as OSR methods of 70-94 KB of code
   (about 1 s of C2 each) and `Column.resolveDenseRanges` at 62-88 KB, and the hot operators
   (`OrderBySink.consume`, `HashAggregate$LocalState.execute`, `RunSort.insertionSort`,
   `ChunkedNodeGroup.decodeFiltered`) never received a C2 version of their own; in the fast fork
   `appendEntries` is 11-13 KB and the operators reach C2 at 10-12 s. With
   `-XX:-UseOnStackReplacement` the slow forks drop from 4/8 to 2/8 (q11) and 6/8 to 3/8 (q19)
   and the pooled medians by 35-36 %. SuperWord is not involved (the single-fork 2x of the `jvm`
   phase was this bimodality).
3. **Shared-arena closes per execution grow with the data (the point-lookup defect).** q03 is a
   primary-key lookup whose native time is flat (14 to 19 us) while Ladybug4j grows 55 to 384 us
   from SF0.1 to SF1 and stays 16-20x native after a long warm-up. Steady-state profiles per
   execution: arena close on the query threads 6 to 105 us, VM thread 12 to 182 us
   (`VM_HandshakeAllThreads`, `CloseScopedMemoryClosure`, context switches), while the lookup
   itself grows 16 to 43 us; q09 behaves the same. Each `Arena.ofShared()` close
   (`MemoryOwner`, `ExecutionRegion`) is a handshake with every thread, reached from the export
   release (`ArrowArrayStream.release` -> `PublicationRetain.close` ->
   `MemoryOwner.closeOwnerArena`); the number of such closes per execution evidently grows with
   the data touched (to be counted in the follow-up).
4. **Per-execution fixed costs.** JMH (full preset): every execution allocates 79-280 KB of heap,
   q03 79 KB in 46 us; `StreamingTask$Worker.create` is about a quarter of q03's SF0.1 time.
   `perf stat` over LDBC at one worker: 2.4-2.7x native's cycles, 1.9-2.1x its instructions, IPC
   1.6-1.9 against 2.0-2.4, 4-5x the branch misses per instruction, and 1.33 million context
   switches against about 3000 (per-execution thread hand-offs and handshakes).
5. **Extension and grouping execute too many instructions.** Typed `medium` IPC is 3.8 for
   `extend` and 3.6 for `group` with few branch misses, yet `extend` is about 6x native and the
   fan-out ladder 4x: the gap is instruction count per edge or row, not stalls.
6. **Cold start.** LDBC SF0.1 one worker, medians: native open 77 / prepare 39 / first execution
   1.2 / total 119 ms; Ladybug4j 300 / 755 / 719 / 1782 ms; with the session's AOT cache
   204 / 493 / 292 / 990 ms (0.56x). Prepare is the largest part. After 1000 executions most
   queries still run 2-5x their steady-state time.
7. **Not a factor:** the collector and heap size (G1, Parallel, ZGC, Shenandoah within noise at
   4 workers); idle-state sensitivity on LDBC is in the `idle` tables; memory budgets matter at
   typed `large` (4 GiB 1.49x slower than 8 GiB at 7 workers, native high-water 3.3-4.0 GiB).

8. **Temporal `large`: Ladybug4j scales linearly where native does not.** Both one-worker cells hit
   the 60-minute step limit (as in 124.15); the per-query outcomes of the queries both engines
   finished (11) give Ladybug4j / native 5.37 (geometric mean), against 0.64 at temporal `medium`.
   From `medium` to `large` native's time grows 1.4-2.6x per query and Ladybug4j's 8.6-9.9x
   (`c03_paths_k2_endpoints_ctl` 4.2x in both), so on the window aggregates (`a01`-`a06`) and the
   relay pairs (`b01`) native does not read the data in proportion to its size. Inferred, not
   verified: native prunes by statistics on the relationship-side time predicates (node-scan zone
   maps exist in Ladybug4j; relationship-property pruning was not checked). Proposed follow-up
   below.

### Absorbed checks (D5)

- **Former 146 (scan-predicate gate).** Modes per query, warm, one worker, against interpreted:
  eager 1.05 (LDBC SF0.1 3.18 / 3.03), 1.05 (SF1 2.94 / 2.81), typed `medium` 0.93, typed `large`
  0.98, temporal `medium` 0.95; adaptive 1.05, 0.99 (t4), 0.97, 0.98, 0.97. Cold (first
  execution in a fresh process): eager 0.93-0.95 of interpreted. Per-operator attribution: the
  generated region covers expressions only; on LDBC, scans, extension, joins and setup dominate,
  so the Amdahl ceiling outside expression regions caps the end-to-end gain near the measured
  1.0-1.05; typed `expr` is the exception (eager 0.65x native, 1.6x over interpreted; decimal
  expressions 3x). Change 104 kill criteria and change 107 D9: the default stays `INTERPRETED`.
  Decision (maintainer, 2026-11-17): continue, re-aimed at the extend (changes 135.1 and 135.2)
  where predicates and aggregates on edges run per neighbour batch. The `codegen3` adaptive
  threshold cells (0.80-0.93 of interpreted on typed `medium`, 0.87-0.97 on LDBC SF1) are
  confounded: their interpreted and eager baselines ran with JFR recording, the adaptive cells
  without.
- **Former 148 (SIMD kernels).** JMH smoke against the scalar path in the same benchmark:
  vector ID hash 4.1x (one table) and 2.4x (three tables) faster; the D10 compare-to-bitmask
  block 3.8-6.4x at every selectivity and selection form; ASCII `EQUALS` 1.2-3.1x; ASCII
  `CONTAINS` 3.6-4.8x on 128-byte haystacks, 1.1-1.2x on 32-byte, 1.5x slower on 8-byte. All
  keep their place. `StringKernelPolicy`'s measured table (lines 299-303) still records
  `CONTAINS` as losing everywhere, so the vector path is not chosen where it now wins: a small
  follow-up (re-measure and update the table). Side finding: in `KernelLoopBenchmark`, `add`
  with 10 % nulls is 8x slower than without nulls on the `ALL` form (17 us against 2.1 us) while
  `lt-filter` and `and` barely change: the nullable arithmetic path does not vectorize
  (perfasm output in the session's `kernels-perfasm` log). End to end, string predicates are
  0-1.9 % of the LDBC queries (change 132), so the string kernels do not move the thesis tables.
- **Former 149 (encoding facts).** ASCII share of string values: LDBC SF1 98.8 % (`content`
  82-96 %), typed 100 %, so the ASCII paths apply to almost every row. Decode share of the
  integer, date and timestamp codecs: from the typed CPU recordings, decode is a minor share of
  `filter-10` and `scan` against per-batch and selection work (change 135.1 analysis);
  encoded-domain comparisons are not warranted before change 135.1. No follow-up.
- **Former 150 (dictionary predicates).** Repetition of the filtered string columns: `Tag.name`
  1.0x, `Organisation.name` 1.05x, `Forum.title` 1.3x, `content` 1-3x, `firstName` 7.5x; only
  `browserUsed` repeats heavily and one query filters it. With string predicates at 0-1.9 % of
  the LDBC queries there is no win. No follow-up.

### Session problems

The kit faults listed under "Setup and stability", and: a resumed profiling phase deleted 75 valid
CPU recordings on B (stale-file removal ran for finished steps; fixed, the forks re-recorded); the
JMH results of the `kernels` phase stayed in the build directory and were fetched by hand; the
follow-up chain on A started three minutes early from a stale log line and overlapped A's closing
calibration (the affected native cold cell was rerun); a resume script waited for the wrong last
line and B idled 09:07-10:07 UTC.

### Proposed follow-up (for the maintainer)

Temporal `large` scaling (item 8): why native's time grows 1.4-2.6x and Ladybug4j's 9-10x from
temporal `medium` to `large`; whether relationship-property predicates prune by statistics in
native and not in Ladybug4j. Drafted as change 135.7, placed after 135.6 pending the maintainer's
confirmation.

## Maintainer's decisions on the interim report (2026-11-17)

1. **Cold start** and per-query CLI use are native's domain; the project focuses on the warm JVM on
   small and medium data. No follow-up for cold start.
2. **Generated code:** the maintainer keeps the code-generation thesis, in particular the generated
   extend kernels for temporal paths and complex edge-property predicates such as the
   anti-money-laundering case, where relationship properties take part in the conditions.
3. **Extension first:** the extend fixes and the extend-step kernels (formerly change 148) are
   packed at the top of the order, before change 136: change 135.1
   `135-1-batch-extend-over-bound-nodes` (decoded row windows over bound nodes, the analysis'
   E1, E2, E5, and E4 if chosen) and change 135.2 `135-2-add-extend-step-kernels` (the former
   148, with E3: predicates evaluated once per decoded window, interpreted and generated). Hash
   grouping, analysed together, became change 135.3 `135-3-cut-group-instructions`.
4. **Point-lookup growth:** change 135.4 `135-4-investigate-point-lookup-growth`.
5. **Per-execution overhead:** change 135.5 `135-5-cut-per-execution-overhead`. It partly grows with
   the data: from SF0.1 to SF1 (LDBC, one worker, runner facts) heap per execution grows 1.47x
   (geometric mean; q13 149 KB -> 3.2 MB), shared-arena closes per execution 1.44x (q03 1 -> 7,
   q30 43 -> 125), memory owners and context switches per execution too (q03 26 -> 46 owners,
   4 -> 41 switches). The maintainer noted that setup cannot be absolutely flat (data-dependent
   dictionaries, maps and worker counts; native's heap objects grow with the data too) and that the
   question is the speed of the growth: the requirement bounds setup by the plan and the morsels
   claimed, not by pages or rows, and reports the growth.
6. **Slow JIT steady states:** fixed in the code, not by JVM flags: change 135.6
   `135-6-stabilize-jit-steady-states`.
7. **Before the next checkpoint:** changes 135.1-135.6 in place.
8. **Outcome (task 4.1):** the maintainer accepted the round's outcome as very useful
   (2026-11-17) and asked to archive it and continue with the next change in the order table.
   Change 135.7 (temporal `large` scaling) is the agent's proposal and awaits confirmation.

The offline analysis of extension and grouping is recorded in change 135.1's design D1.
