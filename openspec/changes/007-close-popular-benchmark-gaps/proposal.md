# Proposal

Depends on: 005-add-continuous-benchmark-matrix.

Status: draft stub (maintainer direction 2026-12-13); scope to be designed.

## Why

Goal 1 of the 2026-12-13 direction: geomean parity with native on the popular benchmarks on a warm JVM.
The last same-session native comparison (legacy 150.0, AWS c7i, before legacy 136-142) put LDBC SF1 at 1.55
of native at 1 worker, 1.00 at 4, 0.86 at 8, and SF10 at 1.34 at 1 worker. The gaps are specific and known:
q03 and q09 (point lookups whose cost grows with data; per-execution setup dominates, prepare 10 ms against
1.1 ms execution for q03h), q17 and q19 (3-4x at every scale), LSQB q2 and q4 (1.6-2.6x with identical
hash-join plans, i.e. execution, not plan choice), the fan-out ladder (about 1.6x), and typed top-k and
grouping (1.31 and 1.18). Several numbers come from single sessions with one or two forks per cell.

## Evidence from the change 005 session (2026-12-13/14)

Scope: AWS c7i.4xlarge (Xeon 8488C, AVX-512; SF10 on r7i.4xlarge, same CPU generation), C1E and C6 disabled,
Temurin 25.0.4.1, tree 7e4c7998, matrix kit plans `ldbc-sf1`, `ldbc-sf10`, `lsqb-sf1` (4 rounds, one fork per
cell per round, 10 s warm-up plus the compile-quiescent rule, >= 10 runs and 5 s), interpreted mode, native
v0.22.1 in the same session; ratios are Ladybug4j / native of the medians of fork medians. Fixed-cost group:
native below 2 ms. Profiles: async-profiler CPU 1 ms and JFR (`attribution-sf1`, `attribution-wave2`), 1 worker,
SF1, 20-30 s windows after 20-30 s of warm-up; native `perf` per symbol. Raw results are not committed.

| Suite | 1 worker | 4 workers | 8 workers | Noise twin (1 worker) |
|---|---|---|---|---|
| LDBC regression SF1 (all / fixed / data) | 1.35 / 1.41 / 1.14 | 0.98 / 0.96 / 1.06 | 0.81 / 0.71 / 1.24 | 1.01 (0.97-1.08) |
| LDBC regression SF10 (all / fixed / data) | 1.31 / 1.58 / 1.06 (noisy) | 1.11 / 1.14 / 1.08 | 0.92 / 0.95 / 0.88 | 0.91 (0.83-1.04) |
| LSQB SF1, all nine (data) | 1.36 | 1.55 | 1.68 | 1.00 (0.98-1.02) |

Adaptive code generation at 4 workers: LDBC SF1 1.00 (interpreted 0.98), LSQB 1.62 (interpreted 1.55).

Attributed causes, largest first (each to be fixed here or handed to its owner change):

1. **Quadratic bound-batch sort in the CSR extend.** `RelTableScanState.sortByOffset` is a stable insertion
   sort of every captured bound batch: 28.8 % of q01, 32.7 % of q13, 8.6 % of LSQB q4, 4.4 % of q19. Native
   sorts the same batch with `std::sort` (9.6 % of q13). q01's extend over 841 unsorted persons takes 0.26 of
   its 0.33 ms; native runs the whole query in 0.15 ms.
2. **Per-row work in the flat hash-join probe.** `TableColumnGather.writeFlat` runs once per match and payload
   column (window set-up with checks, write token, copy, a shared `LongAdder` copy counter, and for strings a
   vector reset per row): `setBaseAndCount` 33.7 % of LDBC-shaped ic09, `unsafe_setmemory` + `resetForReuse` +
   `fillRange` 40 % of bi04; LSQB q2/q5/q8 spend 25-35 % in `FlatKeyState.next/keysEqual/emit` and
   `InternalIdValues.copyRange` where native's `JoinHashTable::probe` + `compareEntry` is the same algorithm.
3. **Per-row semi-mask test.** `ChunkedNodeGroup.intersectMask` calls `SemiMask.isMasked` per row, an aligned
   `MemorySegment` read with bounds, alignment and session checks C2 does not hoist: 28.7 % of q12, 23.4 % of
   q02, 14.2 % of q04; in q08 23 % of all samples are the alignment check alone.
4. **Per-value page pinning.** `PagePins.pin`/`lookup` run per gathered value or string range: 21 % of q05,
   7 % of q06, 50.8 % of the scenario's DOUBLE filter, 17 % of its edge `CONTAINS`.
5. **Per-batch metrics and checks on one-row batches.** `SelectionEdits.tupleCount` (a checked product computed
   only for profile row counts) 5-8 % of LSQB queries after FLATTEN; `MemoryMetrics.recordCopy` on a shared
   `LongAdder` 6.5-6.8 % of LSQB q2/q8 at 4 workers; `PackedChildSlices.invariantViolation` 5.5 % of LSQB q4;
   `requireCovered`/`checkedView`/`view` 5-10 % across the probe-bound queries.
6. **Worker count from source rows only.** LSQB q6 ran one worker at a 4-thread setting (11,000 source persons
   fanning out to 1.67 billion rows), so its ratio goes 0.47 -> 1.29 -> 2.54 with workers; q3 (1.07 -> 3.99),
   LDBC q30 (0.63 -> 2.35) and q11 (1.05 -> 2.02 at SF1, 0.59 -> 2.19 at SF10) also lose their 1-worker
   standing as native scales. The `lsqb-switches` plan measures `scheduler.rowsPerWorker=1`.
7. **Per-execution fixed cost** (the fixed-cost group, 24 of 30 LDBC queries at SF1): zeroing and native
   allocation (`unsafe_setmemory` 6-10 %, libc 4-17 %), region and stream-epoch closes, result hand-off
   between threads, a checkpoint fingerprint read and WAL check per query (about 4 % of q03), 110-960 KB of heap
   per execution, RSS 360-800 MB against native's 145 MB. About 10 % of q03 (~9 us) is the Arrow C stream import
   and close inside the Java timed window, which the native window (execute until the result is materialized)
   does not contain; report fixed-cost ratios also with an in-JVM drain.
8. **String handling.** `StringKernels.contains` 21 % of q05 (native `Find::find` 1-3 %), `compareBytes` 16 % of q06,
   string payloads materialized through joins in q19 (`commitUtf8` + `writeStringWindow` 24 %).

9. **The LDBC-shaped set of 005** (multi-hop and whole-graph shapes whose work grows with data): 1.48 / 1.75 /
   1.81 at 1 / 4 / 8 workers at SF1 (stable), 2.00 / 2.28 at SF10 (context). The same causes 2, 5 and 6 dominate
   (per-row flat probe and string payloads: bi02, bi04, ic02, ic04; serial execution at 8 workers: bi04 uses about
   1.35 cores at SF10 and reaches 23.5x native, q11 about 1.1 cores); ic06 exhausts the 26 GB execution pool where
   native answers in 2.0 s.

Does the gap depend on data? Same query sets at SF1 and SF10 (SF10 on host R, one session each; the SF10
LDBC-shaped cells have no noise twin, so the scale comparison is context):
- LDBC regression, the 14 queries above 2 ms native at SF10: 1.03 -> 1.06 at 1 worker, 0.97 -> 1.08 at 4, 0.82 ->
  0.88 at 8. Flat on aggregate; per query q19 1.9 -> 3.3, q17 2.2 -> 2.9, q27 0.34 -> 1.7 and q07 2.3 -> 2.8 grow,
  q11, q08 and q02 shrink.
- LDBC-shaped, the 13 queries measured at both scales: 1.34 -> 2.00 at 1 worker, 1.52 -> 2.28 at 8; ic04 3.4 ->
  6.9, bi05 0.44 -> 2.5, ic01 0.08 -> 0.44. Not flat.
- LSQB exists at SF1 only here.

Measured switches (plan `lsqb-switches`, LSQB SF1, switched / same-tree default, 4 forks): one worker per source row
(`scheduler.rowsPerWorker=1`) 0.82 at 4 workers (q6 0.40, q3 0.53), so LSQB at 4 workers 1.27 of native instead of
1.56; vector internal-ID hash forced on 0.99-1.00; vector capacity 1,024 and 4,096 1.00; direct join off 1.00-1.01.

Proposed restatement of the target (for the maintainer; the session's data favour it):
- **Same class on data queries:** for queries above 2 ms native, the geomean Ladybug4j / native is at most about
  1.2 at 4 and 8 workers, no query above 2x, and each query's ratio changes from SF1 to SF10 by no more than the
  noise band; no query fails where native answers.
- **Fixed-cost queries** (below 2 ms native) are reported and owned by 008 as a per-execution budget in
  microseconds, not gated on the ratio.
- **1-worker cells** stay in every report: they are warm and compile-quiescent (JIT under 10 % of samples), so
  they are the clearest attribution cell, but they are not the gate.

Items proposed to move here from 018, because they block parity rather than add an optional rule: worker count from
expansion (C42, measured above), the ic03 join order around the recursive extend (C33), and completing ic06
(018 C32 for the volume, 027 for what must spill).

Not a cause: plan choice on these suites. LSQB's plans equal native's (hash joins; legacy 141), and every
regression-set query returns native's checksum. The LDBC-shaped workload of 005 is where plan choice differs
(018).

## What Changes

- Fix the target before measuring: geomean Ladybug4j/native <= 1.0 on LDBC (SF1, SF10) and LSQB (all nine
  queries) at 1, 4 and 8 workers, warm, with per-scale parameters; report the worst queries, no per-query cap.
- Attribute each gap on the 005 matrix (>= 4 forks, same-session HEAD-vs-HEAD noise cells) with JFR and
  async-profiler, then fix it here or hand it to the change that owns the mechanism (008 for retained state,
  018 for plan choices, 009 for decode).
- Keep the result as the parity line of the roadmap's thesis section, re-measured whenever 005 runs.

## Non-goals

Cold start (026); beating native on these suites (a non-goal: parity is the bar here).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `benchmark/perf-harness` (parity report); operator capabilities as fixes need.

## Impact

`processor`, `storage`, `planner`/`optimizer`, `benchmark`.
