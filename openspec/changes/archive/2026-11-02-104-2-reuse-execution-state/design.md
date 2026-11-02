# Design

## Evidence (change 104, 2026-11-02)

Local JFR attribution, laptop, 1 thread (`.agents-memory/104/profiles/`; proportions only):

| Query | Worker and operator state creation | Top allocation sites |
|---|---|---|
| q03 | 46–65 % | `RelTableScanState.<init>` lines 98, 104, 111, 114, 115 (`long[]` of 2 048) |
| q08 | 23 % | `AggregateEntries.<init>`, `HashTable$WorkerPartitions.<init>`, `HashJoinBuild$LocalState.<init>` |
| q07 | 11 % | `RelTableScanState.<init>` |
| q09 | 18 % | `RelTableScanState.<init>` |

Heap allocated per execution (`LdbcExecutionBenchmark`, local smoke, GC profiler): q01 529 KB,
q03 343 KB, q08 752 KB, q09 676 KB.

AWS baseline of `LdbcExecutionBenchmark` (2026-11-02 11:19 UTC, c7i.4xlarge, `full` preset: 3 forks ×
10 × 2 s, `-prof gc`, 1 thread, pinned to CPU 1 of the change 104 placement; raw JSON in
`.agents-memory/104/aws/2026-11-01/ldbc-execution-jmh/`). It ran right after calibration 4 of the
change 104 session; the labels apply the 5 % rule of change 104 design D3 to each score's own error.
The fork means agree within 3–6 %; the larger errors come from iteration-to-iteration swings,
consistent with young collections driven by the allocation per execution. Native warm medians at
1 thread on the same instance (phase 3): q01 0.06 ms, q03 0.01 ms, q08 0.18 ms, q09 0.05 ms,
q17 0.86 ms, q20 0.26 ms, q26 0.13 ms.

| Query | µs per execution | Score error (99.9 %) | Label | Heap per execution | Fork means (µs) |
|---|---|---|---|---|---|
| q01 | 2,378 | 7.1% | noisy | 514 KB | 2,377, 2,453, 2,305 |
| q03 | 331 | 0.3% | fact | 336 KB | 332, 330, 332 |
| q08 | 2,638 | 5.1% | noisy | 730 KB | 2,604, 2,676, 2,634 |
| q09 | 1,878 | 12.5% | noisy | 676 KB | 1,865, 1,829, 1,941 |
| q17 | 29,650 | 6.2% | noisy | 901 KB | 30,032, 29,326, 29,590 |
| q20 | 20,582 | 3.0% | fact | 241 KB | 20,799, 20,848, 20,100 |
| q26 | 2,241 | 6.1% | noisy | 615 KB | 2,223, 2,232, 2,268 |

## Open points for planning

- Do lazily sized scratch arrays alone remove most of the cost? If so, the statement pool may not
  be needed, and the main-spec change with it. Measure the first step before deciding the second.

## Decision: no statement shell pool (maintainer, 2026-11-02)

The 3.2 gate dropped step 2. After step 1, worker and operator state creation is still 48.5 % of
q03 samples and 19.4 % of q08 (local, "Session report"), but about two thirds of it is native
buffer allocation (`ValueVector.allocate`, `ScratchBuffers.allocate`). A shell pool could hold no
native lease without breaking the "Cleanup on every path" baselines, so it could only reuse heap
shells, about a third of the remainder (roughly 15 % of q03). Native buffer reuse is change 104.3.
Consequences:
- "Worker-local and shared state" stays unchanged; the MODIFIED delta and its scenarios "Reused
  shells carry no data" and "Failed execution discards its shells" are removed.
- Open point (a), statement versus connection ownership of a pool, does not arise.
- Open point (c): the ADDED requirement "Per-execution allocation of a prepared statement", with
  its scenario "Scratch follows the rows served", covers the storage scan states; no storage delta
  is added.
- The step 1 budget (`Connection.EXECUTION_BUDGET_BYTES_PER_OPERATOR`, 16 KiB) is final for this
  change. Pooling may be reconsidered after change 104.3 if heap shell creation then dominates.

## Session report

### Step 1 local attribution (2026-11-02, laptop; proportions and heap only, timings are not facts)

Step 1 sizes heap scratch to need through `HeapScratch` (next power of two of the largest batch
served, at least 16, at most the batch capacity): `RelTableScanState`, node-scan position scratch,
`SelectionEdits.Saved`, `HashJoinBuild$LocalState`, the unflat-key state of `HashJoinProbe`,
`HashTable$WorkerPartitions` heap directories, `AggregateWorker` (with `AggregateEntries.growable`),
`HashAggregate$LocalState` handles, `OrderBySink`, and `ResultCollector`.

Per-execution budget test (`ExecutionAllocationBudgetTest`, benchmark-small fixture, two-hop query
returning 7 rows, 11 operators, 1 worker, caller plus worker thread): 156 KB per execution with
step 1, 351 KB with `RelTableScanState` scratch reverted to full capacity. The allowance
`Connection.EXECUTION_BUDGET_BYTES_PER_OPERATOR` is 16 KiB (176 KB for this plan).

Heap per execution, `make jmh-smoke INCLUDE='LdbcExecutionBenchmark' JFR=true` (`smoke` preset:
1 fork, 2 × 1 s warmup, 3 × 1 s measurement, `-prof gc`, JFR on, 1 thread). Errors are wide at
this scope; the "before" column is the change 104 local smoke from "Evidence".

| Query | Heap per execution, change 104 | Heap per execution, step 1 |
|---|---|---|
| q01 | 529 KB | 174 KB |
| q03 | 343 KB | 84 KB |
| q08 | 752 KB | 403 KB |
| q09 | 676 KB | 198 KB |
| q17 | — | 570 KB |
| q20 | — | 185 KB |
| q26 | — | 159 KB |

JFR attribution with the change 104 method (bench jar, 1 thread, 20 000 runs, JFR `profile`,
same bucket script; change 104 profile in parentheses):

| Query | Samples | Worker and operator state creation | Top allocation sites |
|---|---|---|---|
| q03 | 167 (540) | 48.5 % (46.3 %) | `IndexReadContext.<init>`, `StreamingTask.validateEndOfStream`, `PageFile.acquireReadSnapshot`, `QueryProfile.<init>`, `ResultCollector$RootSink.<init>`, 5–7 % each |
| q08 | 653 (640) | 19.4 % (23.1 %) | `OperatorProfile.<init>` 12 %, `HeapScratch.ensure` 9 %, `HashAggregateScan$LocalState.<init>` 6 %, `ArrowSegments.retain` 5 % |

`RelTableScanState.<init>` is no longer an allocation site of note (it held the top five q03 sites,
9 % each, in change 104), and `AggregateEntries.<init>` left the q08 top sites. The q03 local
median fell from 0.61 ms to 0.28 ms, a laptop number only.

Inside the remaining state-creation share, native buffer allocation dominates:
`ValueVector.allocate` 60 %, `ScratchBuffers.allocate` 5 %, `DataChunk.create` 2 % of q03's
state-creation samples; `ScratchBuffers.allocate` 46 % and `ValueVector.allocate` 20 % of q08's.
Heap shells (`PagePins.<init>`, node scan states, operator profiles, other `<init>`) are the rest,
about a third. Raw profiles are in `.agents-memory/104-2/`.

### AWS gate (task 5.1, 2026-11-02)

Same instance as the change 104.1 gate (c7i.4xlarge, Xeon 8488C, Temurin 25.0.4.1+1), rebooted
since; placement single-thread CPU 1. The kit ran phases 0, 2, and 11 only (`session.py --phases
0,2,11 --results ~/session-104-2`), reusing the datasets on the instance. Phase 11:
`LdbcExecutionBenchmark`, `full` preset (3 forks × 10 × 2 s, `-prof gc`), 1 thread. Raw JSON in
`.agents-memory/104-2/aws/session-104-2/` (scratch).

Calibration 1: JMH 4,781 ns (spread 0.8 %), native 316.6 ms (spread 1.7 %), stable. The change
104.1 gate measured 4,645 ns and 304.5 ms, so this session's machine is 2.9 % (JMH) and 4.0 %
(native) slower. "Before" is the change 104.1 "After" column; "adj." divides by the JMH drift.

| Query | Before (µs) | After (µs) | Error (99.9 %) | Label | Change | Fork means (µs) | Heap per execution (bytes) before → after |
|---|---|---|---|---|---|---|---|
| q01 | 1,776 | 1,993 | 11.1% | noisy | +12 % (+9 % adj.) | 1,987, 2,016, 1,976 | 525,735 → 161,220 |
| q03 | 343 | 343 | 1.2% | fact | 0 % (−3 % adj.) | 339, 344, 346 | 343,853 → 80,832 |
| q08 | 2,741 | 3,073 | 9.5% | noisy | +12 % (+9 % adj.) | 3,010, 3,050, 3,160 | 748,016 → 381,384 |
| q09 | 1,871 | 2,037 | 14.0% | noisy | +9 % (+6 % adj.) | 2,016, 1,975, 2,119 | 692,201 → 202,919 |
| q17 | 15,260 | 16,947 | 5.8% | noisy | +11 % (+8 % adj.) | 17,265, 16,804, 16,772 | 920,659 → 500,220 |
| q20 | 17,451 | 19,230 | 3.8% | fact | +10 % (+7 % adj.) | 18,984, 19,519, 19,187 | 246,293 → 124,149 |
| q26 | 1,625 | 1,689 | 11.1% | noisy | +4 % (+1 % adj.) | 1,696, 1,677, 1,693 | 629,792 → 141,021 |

Heap per execution falls by 49–78 % on every query. Time does not follow: q03 is unchanged after
the drift, q08 does not improve, and q20 (+7 % adjusted, error 3.8 %) and q17 (+8 % adjusted,
error 5.8 %) regress beyond their own errors. The gate fails as measured; the change is held for
the maintainer before archiving.

### Same-session A/B on the instance (2026-11-02)

To separate the machine from the change, one tmux job on the same instance ran the kit phases 0, 2,
and 11 first over the committed HEAD tree (b79ff73, the change 104.1 code; `~/session-104-2-a-head`)
and then over this change's tree again (`~/session-104-2-b-change`). Calibration 1 of the three
runs: 4,781 / 4,789 / 4,845 ns (JMH; spread 0.8 / 0.5 / 4.2 %) and 316.6 / 315.1 / 318.9 ms
(native), all stable. On this day the instance runs the HEAD code about 3–13 % slower than the
change 104.1 gate measured it, so the regressions in the table above are drift, not this change.

| Query | HEAD (µs, error) | Change, run 1 (µs, error) | Change, run 2 (µs, error) | Change vs HEAD | Heap per execution HEAD → change |
|---|---|---|---|---|---|
| q01 | 2,010 (12.3 %) | 1,993 (11.1 %) | 1,911 (10.2 %) | −0.8 %, −4.9 % | 526 → 161 KB |
| q03 | 366 (0.4 %) | 343 (1.2 %) | 335 (1.1 %) | −6.3 %, −8.6 % | 344 → 81 KB |
| q08 | 3,120 (10.6 %) | 3,073 (9.5 %) | 3,081 (9.5 %) | −1.5 %, −1.2 % | 749 → 382 KB |
| q09 | 2,188 (15.6 %) | 2,037 (14.0 %) | 2,056 (16.7 %) | −6.9 %, −6.0 % | 693 → 203 KB |
| q17 | 17,516 (8.0 %) | 16,947 (5.8 %) | 16,731 (6.2 %) | −3.2 %, −4.5 % | 921 → 497 KB |
| q20 | 19,416 (3.3 %) | 19,230 (3.8 %) | 18,713 (4.0 %) | −1.0 %, −3.6 % | 246 → 124 KB |
| q26 | 1,935 (15.5 %) | 1,689 (11.1 %) | 1,834 (16.4 %) | −12.8 %, −5.2 % | 630 → 141 KB |

- No query regresses: both runs of the change are faster than HEAD on every query.
- q03 improves by 6–9 %, well beyond its 0.4–1.2 % errors (fact under the change 104 5 % rule).
- q08 improves by 1–1.5 %, inside its 9.5–10.6 % errors: not an improvement the gate can claim.
  Its remaining state-creation cost is native buffer allocation (local attribution above), the
  subject of change 104.3.
- The other queries move by 1–13 %, inside their own errors; heap per execution falls 49–78 %
  on every query.

The maintainer accepted this outcome on 2026-11-02: q03 improves, no query regresses, and q08's
unchanged time is left to change 104.3 (per-execution native buffers).
