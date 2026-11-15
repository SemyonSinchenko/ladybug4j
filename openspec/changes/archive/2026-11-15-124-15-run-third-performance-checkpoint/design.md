# Design

## Context

- Change 124.10 phase times (instance A / B, minutes): `gaps-a` within 180; `trees` cut at 130 with
  round 2 SF1 missing; B `coverage-b` cut at 80 (temporal `medium` native took 37 minutes), `codegen`
  cut at 70 before the adaptive-threshold cells, `lsqb-temporal` cut at 150 with 2 LSQB and 20 temporal
  queries done; the B follow-up kept only a partial `trees-typed`.
- 124.10 found per-fork bimodal kernel compilation (change 124.11), so one-fork typed cells were
  unreliable; B's shared cell drifted 28 % for Ladybug4j while native stayed flat.

## Decisions

### D1. Instances and pre-build

Two `c7i.4xlarge` for 15 hours each (comparable with 124.1, 124.10). Datasets missing on the instances
are built in an attended run before the night (typed `large` takes about 42 minutes, the ladder
seconds). Shallow idle states by default, recorded and restored (124.10 D2).

### D2. Profile A (`checkpoint3-a`)

As `checkpoint2-a`, with: `trees` over five trees (124.10, after 124.11, after 124.12, after 124.13,
HEAD) at SF0.1 1 and 4 workers and SF1 1 worker, one round, bound 170 minutes; `execution` and `idle`
unchanged so their ratios compare directly with 124.10; `memory` keeps all cells. Expected total about
14.5 hours; drop order `jvm:shenandoah`, `jmh-a:t4`, `memory:chunks`, `execution:sf1`, `idle`.

### D3. Profile B (`checkpoint3-b`)

As `checkpoint2-b`, with: `coverage-b` without temporal `medium` native (bound 80); `typed` one-worker
cells with two forks (bound 330); `fanout` unchanged; `codegen` with the adaptive thresholds first
(bound 90); `lsqb-temporal` with LSQB short and long and temporal `medium` and `large` at 1 worker,
7 workers droppable (bound 180); new phases `idle-b`, `memory-large`, `typed-large-repeat` from the
124.10 follow-up. Expected total about 14.5 hours; drop order `recordings-b`, `typed-large-repeat`,
`lsqb-temporal:t7`, `profiles-b:medium`, `fanout:t4`, `memory-large`.

### D4. Cross-session comparison

The report reads a previous session's fetched results and, for every gap, ratio and family table the
two sessions share, lists the new value, the previous value and their ratio. A cell is labelled noisy
when either session's stability verdict failed, or when the two sessions' shared cells differ by more
than the noise rule for that engine. Native's change between sessions is listed beside each
Ladybug4j ratio, so host drift is visible.

### D5. Fork spread

For cells with two or more forks, the report lists per query the ratio of the slowest to the fastest
fork median and flags queries above 1.3, together with any recompilation storm from the change 124.11
JIT facts.

### D6. Session report and decision

As change 124.10: setup, stability, coverage and correctness, the family tables with fact or noisy
labels, the comparison with 124.10, the ranked candidate problems, and the maintainer's decision on
the order from change 125 on.

## Maintainer's answers (task 1.1, 2026-11-14)

- **Instances and hours.** Two instances (A `ec2-13-221-58-187`, B `ec2-44-200-186-196`, both
  c7i, 16 vCPUs, Xeon 8488C) from about 19:30 UTC until about 09:00 UTC (10:00 CET) on 2026-11-15,
  not 15 hours each. The maintainer's plan: run what was planned, analyse the first results, and
  run hypothesis tests on the collected data in the remaining time.
- **Pre-build.** None needed: B (the 124.10 instance B, new address) holds every dataset
  including typed `large` and temporal `medium` and `large`; A holds what profile A uses.
- **SF3.** Not added.
- **Extra cells.** The morning hypothesis cells, chosen from the first results (section
  "Hypothesis cells" below).

## Applied plan (tasks 2.1-2.3)

- **Bounds.** Each session runs with `--end-by` (A 06:30 UTC, B 07:15 UTC), so the drop planner
  removes the droppable cells that no longer fit; the morning keeps about two hours for analysis,
  hypothesis cells, and the report.
- **Kit.** `checkpoint3.py` on top of `checkpoint2.py`: profiles `checkpoint3-a` and
  `checkpoint3-b`; phases `trees3`, `coverage-b3`, `typed3` and `codegen3` replace their 124.10
  counterparts, every other phase is the 124.10 handler. `remote.sh` runs `checkpoint3-*` into
  `~/session-124-15-<profile>`.
- **Tree ladder (D2, revised).** Four trees, not five: 124.10 (`277451e`), after 124.11 (`t1211`),
  after 124.12 (`t1212`), and HEAD. Change 124.14 removed its only engine change again, so the tree
  after 124.13 is HEAD for every measured path. One round, the tree order alternating per cell.
- **Profile A order.** As 124.10 with `idle` moved before `jvm`, because the scheduler changes of
  124.13 and the open default-idle result of 124.14 make it the most informative of the late cells;
  it is still the last to drop. Drop order: `jvm:shenandoah`, `jmh-a:t4`, `memory:chunks`,
  `execution:sf1`, `jmh-a`, `recordings-a`, `idle`.
- **Profile B order.** `coverage-b3` (no temporal `medium` native), `typed3` (a second one-worker
  interpreted fork at `small` all and `medium` core), `fanout`, `codegen3` (adaptive thresholds
  first), `lsqb-temporal` (1 worker; 7 workers droppable), `idle-b`, `memory-large`, then the
  droppable `micro-jmh`, `typed-large-repeat`, `recordings-b`. `profiles-b` is left out: its
  attribution is a morning hypothesis tool, not a night cell. Drop order: `recordings-b`,
  `typed-large-repeat`, `micro-jmh`, `lsqb-temporal:t7`, `fanout:t4`, `codegen3:adaptive`,
  `memory-large`.
- **Expected minutes** from the 124.10 phase times (A 617 minutes in 124.10, B 813 with
  overruns): A about 600, B about 830 before drops.

## Session report (task 4.2, 2026-11-15)

### Setup and stability

| | A `checkpoint3-a` | B `checkpoint3-b` |
|---|---|---|
| Instance | `ec2-13-221-58-187` (124.10's A) | `ec2-44-200-186-196` (124.10's B, new address) |
| Ran | 18:50-04:56 UTC, every phase, no drop | 19:13-07:03 UTC (`--end-by` 07:30) |
| Drops | none (datasets overran 30 minutes building temporal and typed `medium` on A) | `recordings-b`, `typed-large-repeat`, `micro-jmh` planned at the start; `codegen3` overran |
| Stability | **not stable**: closing calibration 6 % faster than the first | **not stable**: closing calibration 93 % slower; calibration 2 passed |
| Against 124.10 | native 9-18 % slower at the start: every compared cell **noisy** | native 0.98 (shared cell): compared cells **fact** |

B's closing calibration ran right after `idle-b` was cut at its bound (06:56) with the load
average still about 2: most likely the cut killed the runner but not its fork JVM, which kept
running through `repeat-b` and the calibration. Those two are invalid; every B cell before 06:56
lies between two passing calibrations and is labelled fact here, although the report's automatic
label (any failed verdict) says noisy. **Kit defect to fix before the next checkpoint:** a cut
step must kill its whole process tree. `idle-b` itself kept typed `small` default and shallow
native and default interpreted; its shallow interpreted cell was cut, so EN1 on per-row work has
no Ladybug4j ratio. `memory-large`, `micro-jmh`, `typed-large-repeat` and `recordings-b` were
dropped.

Results and reports: `.agents-memory/124-15/aws/checkpoint3-{a,b}` (`report.md`, made with
`checkpoint3.py report --previous` against the 124.10 results), hypothesis cells in
`.agents-memory/124-15/hyp`, night notes in `.agents-memory/124-15/NOTES.md`. Correctness: no
disagreement with native in any gap cell.

### Tree ladder (A, one round, interleaved on one host, one fork per cell)

| Change | SF0.1 1 worker | SF0.1 4 workers | SF1 1 worker |
|---|---:|---:|---:|
| 124.11 / 124.10 | 0.780 | 1.002 | 0.814 |
| 124.12 / 124.11 | 0.967 | 1.000 | 1.116 |
| HEAD (124.13-124.14) / 124.12 | 1.030 | 0.843 | 1.022 |
| **HEAD / 124.10** | **0.777** | **0.844** | **0.928** |

One-worker cells move single queries up to 3x between neighbouring trees (SF1 q19 14.9 -> 44.7 ->
20.1 ms), so the one-fork 1-worker ratios are leads (hypotheses H2, H3 below).

### Families against 124.10

- **Gaps to native, LDBC (A, noisy; the gap ratio cancels the host's drift).** New gap / 124.10
  gap: interpreted SF0.1 0.78 (1 worker), 0.80 (2), 0.86 (4), 0.77 (7), SF1 0.87; eager 0.89,
  0.88, 1.03, 0.95, 0.98.
- **Typed (B, fact).** Interpreted at 1 worker: `small` 0.69 of the 124.10 time (gap 2.77 ->
  1.99), `medium` 0.71 (2.21 -> 1.71), `large` 0.68 (2.17 -> 1.52); 7 workers `medium` 0.93,
  `large` 0.89. **`small` core at 4 and 7 workers: 2.54x and 3.38x slower** (gap 2.07 -> 5.38 and
  1.83 -> 6.68): hypothesis H4.
- **Fan-out ladder (B, PR5).** 1 worker, ns per bound node: count 610 -> 589, filter-10 818 -> 659,
  sum 857 -> 752, two-hop 631 -> 517. **4 workers worse**: count 181 -> 273, two-hop 97 -> 239
  (gap 5.69 -> 8.34): H4.
- **Execution (A, EM2).** One worker per pipeline / shared workers: 124.10 0.83-0.90, now
  0.99-1.05 at 2, 4 and 7 workers: sharing no longer costs (124.13's goal).
- **Load (A, EM3).** Ladybug4j executions per second, SF0.1 8 clients: 1 worker per query
  251 -> 1074, 4 workers 624 -> 925 (native 5644 -> 4960 and 3211 -> 2918, the host).
  **SF1 1 client 4 workers 78 -> 31**: H4.
- **Idle states (A, EN1).** Shallow / default at 4 workers: Ladybug4j 0.465 -> 0.405 (more
  sensitive), native 0.584 -> 0.665: H5.
- **Memory (A, MM1).** Owner mode / region: 1 worker 1.47 (unchanged), 4 workers 3.11 -> 2.11,
  7 workers 4.50 -> 2.25, SF1 4 workers 2.50 -> 1.69; the region still wins, by less.
- **JIT (A, JV2).** C1 only / default 4.52 (4.49); no SuperWord / default 0.97 (1.10).
- **Codegen (B).** Eager / interpreted at 1 worker: typed `small` 0.97, `medium` 0.88, `large`
  0.87, fan-out 1.08 (124.10: 0.93, 0.82, 0.83, 1.10): the interpreted path gained more.
  CG2, first measured: adaptive on typed `medium` core at thresholds 1 k and 10 k is 0.82 and 0.79
  of interpreted and 0.93 and 0.89 of eager (the adaptive cells used the LDBC windows, the typed
  baselines the shorter typed ones, which favours adaptive; a lead). Each adaptive cell took 38
  minutes, and the phase overran before its recorded cells.
- **Fork spread (B, D5).** Typed `small` all and `medium` core at 1 worker: 39 of 294 queries
  over 1.3, max `es-extend` 4.1 (1.75 s against 7.2 s, the per-JVM slow mode also seen in 124.12);
  no recompilation storm in any fork.
- **LSQB and temporal (B).** LSQB short at 1 worker gap 7.27 -> 6.22; temporal `medium` 0.88 ->
  0.73 (Ladybug4j faster than native).

### Hypothesis cells (instance A, 04:58-07:00 UTC, shallow idle states recorded and restored)

- **H4, confirmed: the minimum of 8 morsels per worker (124.13 D2) starves sources of many node
  groups.** A table with at least as many node groups as threads gets one morsel per node group
  (131,072 rows), so typed `small` (1 M nodes, 8 groups) runs `ceil(8 / 8) = 1` worker. HEAD with
  `scheduler.minMorselsPerWorker=1` / the default 8: typed `small` core 4 workers 0.330 and 0.341
  (two forks; 83 of 92 queries over 2x faster), 7 workers 0.253; LDBC SF1 4 workers 0.984, with
  the large scans faster (q30 0.31, q20 0.53) and small ones slower (q22 1.83, q21 1.72). Neither
  constant is right: the rule must count work, not morsels.
- **H3, confirmed: one-fork 1-worker LDBC cells are unreliable.** LDBC SF1 at 1 worker, two forks
  per tree (three trees): fork spread median 1.36, 48 of 90 query cells over 1.3, max 6.3. The
  tree ladder's 1-worker steps and every one-fork 1-worker LDBC ratio are therefore leads.
- **H2, partly confirmed: SF1 at 1 worker lost about 12 % after 124.11.** Best of two forks per
  query: 124.12 / 124.11 1.069, HEAD / 124.12 1.048, HEAD / 124.11 1.120. Given H3, the size is
  uncertain, but both later changes point the same way at 1 worker on SF1.
- **H1, confirmed: generated stages did not gain at 4 workers.** Eager, LDBC SF0.1 4 workers,
  best of two forks: HEAD / 124.10 1.044, where interpreted gained 0.844 (tree ladder). With the
  family table (eager / interpreted 0.82-0.93 in 124.10, 0.87-0.97 now), the work of 124.11-124.13
  helped the interpreted kernels and the scheduler path, not the fused stages.
- **H5, confirmed: HEAD is slower under the default idle states.** LDBC SF0.1 4 workers, default
  idle states, best of two forks: HEAD / 124.12 1.182, while under shallow states HEAD / 124.12 is
  0.843 (tree ladder) and 124.13's own gate measured 0.84. 124.13's gain holds only with shallow
  idle states; with the instance defaults it is a loss.
- **H5b, confirmed: the idle-state loss comes from M = 8.** Default idle states, LDBC SF0.1 4
  workers: HEAD with M = 1 / the 124.12 tree 0.697, HEAD with M = 8 / the 124.12 tree 0.994,
  M = 1 / M = 8 0.701 (two forks each for HEAD, one for the base; the H5 run's 1.18 shows the
  base's fork noise). Fewer workers leave cores idle long enough for deep states, and the wake-ups
  cancel 124.13's gain; with M = 1 HEAD keeps a 30 % gain under the instance defaults.

### Ranked candidate problems

1. **124.13's worker-count rule (H4, H5, H5b).** M = 8 morsels per worker gives one worker to any
   source with as many node groups as threads (typed `small` 4 and 7 workers 2.5-3.4x slower than
   124.10, fan-out 4 workers 1.5-2.5x per bound node, SF1 1 client 4 workers 60 % fewer executions
   per second) and loses 124.13's gain under default idle states. M = 1 recovers both (0.25-0.34 on
   typed `small`, 0.70 under default idle states) but spreads a few small SF1 sources (q21, q22
   1.7-1.8x slower at 4 workers under shallow states).
2. **Fused stages did not follow the interpreter (H1).** Eager gained nothing at 4 workers since
   124.10 and its gap to native fell 2-12 % where interpreted fell 13-23 %.
3. **Per-JVM modes at 1 worker (H3).** LDBC SF1 fork spreads have a median of 1.36; typed `small`
   `es-extend` still has its 4x slow mode. One-fork 1-worker cells cannot carry a decision.
4. **SF1 1 worker after 124.11 (H2).** About 12 % slower over 124.12 and 124.13, size uncertain
   (H3).

### Proposed follow-up (the maintainer numbers it)

**Worker count from the source's work, measured under both idle states.** Replace 124.13's
`ceil(morsels / 8)` with a rule on the source's exact row count (rows per worker at least a
measured bound, for example 16 k rows), so small tables keep one worker and multi-group tables get
every thread; until then `DEFAULT_MIN_MORSELS_PER_WORKER = 1` removes the regression (H4, H5b) at
the cost of the small-source fan-out of 124.13's laptop attribution. Its gate must run typed
`small`, SF1, the fan-out ladder at 4 and 7 workers, and SF0.1, each under shallow and default
idle states, with two forks per 1-worker cell.

## Worker-count regression analysis (maintainer request, 2026-11-15)

**Mechanism.** Change 124.13 D2 starts `min(threads, ceil(morsels / M))` workers with M = 8,
chosen on a laptop over LDBC SF0.1 only. The node-scan morsel plan (`NodeScanMorsels.plan`) has
two regimes: a table with fewer node groups than threads is split into row ranges aligned to
2,048 rows, aiming at eight morsels per thread; a table with at least as many node groups as
threads gets **one morsel per node group (131,072 rows)**. M = 8 was calibrated on the first
regime (SF0.1's small tables, where eight morsels are about 16 k rows) and starves the second:
typed `small` (1 M nodes, 8 node groups) at 4 or 7 threads has 8 morsels and runs **one
worker**; SF1 tables of 16-24 node groups run 2-3 workers at 4 threads. The fan-out ladder's
source and the SF1 scans fall in the same regime.

**Evidence.**

| Cell | Result |
|---|---|
| Typed `small` core, 4 / 7 workers, HEAD / 124.10 (B, fact) | 2.54x / 3.38x slower; per query 4 workers equal 1 worker |
| Fan-out ladder 4 workers, ns per bound node (B) | count 181 -> 273, two-hop 97 -> 239 |
| SF1, 1 client, 4 workers, executions per second (A) | 78 -> 31 |
| HEAD M = 1 / M = 8, typed `small` 4 workers (two forks) | 0.330, 0.341 (83 of 92 queries over 2x faster) |
| HEAD M = 1 / M = 8, typed `small` 7 workers | 0.253 |
| HEAD M = 1 / M = 8, SF1 4 workers | 0.984: q30 0.31, q20 0.53; q22 1.83, q21 1.72 |
| Default idle states, SF0.1 4 workers: HEAD M = 8 / 124.12, M = 1 / 124.12 | 0.994, 0.697 |

**Why 124.13's gate missed it.** The gate ran LDBC SF0.1 only (first regime) and under shallow
idle states only; the laptop attribution that picked M had the same two blind spots.

**What a fix must satisfy.** One rule for both morsel regimes: the worker count follows the
source's work, for example its exact row count divided by a measured rows-per-worker bound, so
a 1 M-row table gets every thread and a 1,500-row table one worker; small sources must not fan
out where the extra workers only cost wake-ups (SF1 q21, q22 under shallow states), while under
the default idle states more workers paid even at SF0.1 (0.70). The gate must cover both regimes
and both idle states, with two forks per 1-worker cell (H3). Interim option: M = 1, which is
124.13's caller-runs without the morsel rule's starvation.

**Status.** Engine changes are a non-goal of this change; the fix is a new change for the
maintainer to number and place.

## Maintainer's decision (task 5.1, 2026-11-15)

- The runtime model comes first (milestone M6a): the fixes of this session's findings, then the
  fourth checkpoint that measures them (136), then the rest of the runtime model (spilling
  137-140, intersect 141, factorized accumulate 142, the planning-time budget 143), and only then
  further data types, functions, paths and algorithms.
- Every active draft was renumbered from 125 in execution order on 2026-11-15; the order table's
  "Until 2026-11-15" column maps them to the numbers last committed. This design cites the new
  numbers from this section on; sections above cite the numbers of the session (for example
  "the order from change 125 on").
- Scan filter fusion (formerly 133) is **126**, with in-scan predicates, late materialization,
  cheap predicates first and zone maps; the comparisons on encoded values moved to **149**
  (`149-publish-encoding-facts`).
- New changes from this session: **125** kit fixes, **127** plan and access paths, **128** worker
  count from source work (the regression analysis above), **129** per-bound-node extend cost,
  **130** per-execution heap allocation, **131** fixed setup and teardown, **132** memory checks
  and JIT in hot paths, **133** zero-copy strings, **134** generated-stage gains and the adaptive
  default, **136** the fourth checkpoint; **135** (generated hash and aggregate stages, formerly
  142) widened to top-k and moved before spilling.
- Parked: what `threads` bounds under several clients (128's non-goals).
## Findings added after the session report (2026-11-15)

- **Typed gaps by shape (B, 1 worker, Ladybug4j / native, `small` / `medium` / `large`):**
  expressions eager **0.74 / 0.61 / 0.55** (6-9 of 19 queries faster than native), interpreted
  1.18 / 1.05 / 0.98; `DISTINCT` 0.64 at `small` (15 of 19 faster); scans 2.1-2.3 / 1.6 / 1.34;
  filters 1.4-2.1 / 1.4-1.5 / 1.24-1.29; grouping 2.2-2.6; aggregation 3.9 (`small`); top-k
  3.3-3.7 (`small`); extend 8.0-10.0 at every scale. Temporal `medium` 0.73 (12 of 20 faster).
- **Per-row fit, LDBC (A, 1 worker, `t = F + R x scale` through SF0.1 and SF1):** per-row cost
  0.9-1.7x native on q05, q08, q11, q12, q26, q30; 3-11x on q01, q02, q04, q06, q07, q10, q13,
  q16, q18, q19, q21, q25; 40-67x on q09, q17, q20, q29 (geomean over 24 measurable queries 4.4);
  fixed part 0.6-1.5 ms on the short queries against native's 0.1-0.5 ms.
- **Plans against native `PROFILE` (SF0.1):** q20 native evaluates both predicates inside the scan
  (4 rows out); q17 reads `t.name` through a primary-key lookup per edge; q29 scans the whole Post
  table under a semi mask; q09 native starts from operators labelled `PRIMARY_KEY_SCAN_NODE_TABLE`
  on `name` values although every primary key is `ID` (to verify in the pinned source); results
  equal native's in every case.
- **Native extends one bound node per batch too** (its implicit flatten of the bound group, as
  change 124.12 D4 found), so the extend gap is the per-batch cost of a one-row batch, not the
  batch shape.
- **Profiles of the ten worst queries (A, 1 worker, second half of each fork, Java threads):**
  planning 0 %; memory-access machinery 28.7 % as the leaf frame, about 13 % in checks; string
  column copy and per-row validity about 13 %; `BlockUnpack::int32` 3.5 %; region chunk zero-fill
  1.4 %; VM handshakes 0.7 %; the C2 threads 41 % of all samples in the measured half.
- **Heap per execution (A, JMH GC profiler and FC2):** 84-376 KB per execution on every query,
  q03 included; since 124.10 q30 26 MB -> 0.58 MB and q11 1.04 -> 0.44 MB. Top sites: semi-mask
  `long[]` sized by the table, scan position scratch, per-worker profiles, join key state, scan
  states, page pins, page-sized buffers per execution.
- **Scaling with workers (A, EM1, SF0.1):** Ladybug4j 4 workers / 1 worker 0.66 (124.10 0.64);
  native 1.92 (2.03): native's short queries get slower with more threads, which is part of why
  the 4-worker gaps are smaller than the 1-worker ones.
- **Cold first execution (A, JV1):** q01 83 -> 117 ms, q09 31 -> 51 ms, q03 5.1 -> 7.5 ms, q02
  36 -> 42 ms since 124.10; q17 992 -> 476 ms.
- **Memory budgets (A, MM2, SF1):** a 512 MB budget is no slower than the default; region chunk
  sizes (MM3) unchanged since 124.10 (1 MiB chunks 1.11x the 256 KiB default).

## Thesis status (maintainer question, 2026-11-15)

Against the goal "not slower than native except a constant factor on small and medium data, and
faster on expressions and temporal work through code generation":

- **Faster, already shown:** expressions through generated stages (0.55-0.74 of native, the gain
  growing with scale) and temporal work (0.73); one fork per cell, to confirm with two (136).
- **A constant factor, shrinking with scale:** scans and filters (about 1.25-1.35x at `large`),
  and LDBC's scan- and join-dominated queries per row (0.9-1.7x).
- **Not yet a constant factor:** extension (8-10x, change 129), grouping, aggregation and top-k
  (2.2-3.9x, flat with scale), very short queries (a fixed term of 0.6-1.5 ms, changes 130 and
  131), and the plan and access-path cases (changes 126, 127).
- Suggested sharpening, recorded for the maintainer: state the constant factor as a per-row bound
  plus a bounded fixed cost per query.

## Coverage of the findings (final check, 2026-11-15)

| Finding | Where it is recorded or addressed |
|---|---|
| Tree ladder per change | Session report (above) |
| A host drift, A unstable | Session report; same-session baselines in 136 |
| B closing calibration invalid (cut step left its fork running) | 125 |
| Datasets built but unused, overrunning phases, adaptive cells 38 min, unequal windows | 125 |
| Worker count starves multi-group sources (H4), idle-state loss (H5, H5b) | 128 (gate under both idle states); analysis section above |
| Extension 8-10x, fan-out per bound node | 129 |
| Plans and access paths: q20, q29 predicates in the scan | 126 |
| q17, q29 plan shape, q03, q09, the 3-11x per-row dozen | 127 |
| Comparisons on encoded values | 149 (moved from 126) |
| Heap per execution, semi masks on the heap, region chunk zero-fill | 130 |
| Fixed setup, end and handshake costs | 131 |
| Memory checks in hot loops, `BlockUnpack`, JIT activity, VM handshakes, cold first execution, per-JVM slow modes (H3) | 132 |
| String copy per row | 133, with 126's late materialization |
| Generated stages did not gain (H1); adaptive mode as default (CG2 lead) | 134 |
| Grouping and aggregation 2.2-3.9x | 135 (in the batch before 136) |
| LSQB 6.2x (cyclic patterns) | 141's measurement |
| SF1 one worker after 124.11 (H2) | 136 |
| Cells never run (memory-large, micro-jmh, typed large repeat, recordings-b, idle-b interpreted) | 136 |
| `threads` under several clients (caller-runs uses client threads) | Parked by the maintainer; 128 non-goals |
| Typed by shape, per-row fit, heap per execution, scaling, cold start, budgets, thesis status | This design (sections above) |
| Top-k 3.3-3.7x at typed `small` | 135, widened to top-k and moved before the spill changes into the batch the fourth checkpoint (136) measures (maintainer, 2026-11-15) |
