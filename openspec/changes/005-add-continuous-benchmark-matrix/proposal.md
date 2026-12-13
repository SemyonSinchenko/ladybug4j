# Proposal

Depends on: 002-split-test-tiers-and-fix-flaky-tests (ARM hosts join once 011-relax-platform-and-optional-modules lands).

Status: draft stub from the 2026-12-11 reset; scope to be designed.

## Why

This matrix is the measuring base of all three goals: the parity line of 007 (LDBC and LSQB, warm
JVM), the scenario workloads of 006, and the evidence of each catalog entry of 017. It replaces the
former one-shot parity gate (legacy draft 155) and must also correct the narrow evidence base behind
many kept and removed mechanisms: almost every gate since legacy change 124 ran in one AWS session
on one c7i (Sapphire Rapids) host, 2 forks, 1 worker pinned to one CPU, C-states off, on LDBC
SF0.1/SF1, the synthetic temporal workload and the typed set. Known effects of that scope:

- Deep idle states flip verdicts: with C6 on, change 135.20 made LDBC q09 SF1 at 4 workers 2.3x
  slower; region mode (124.8) cost 1-worker cells +40-75 % with C6 on and saved 34-75 % with it off.
- Noise exceeds most 5 % thresholds: `COUNT_STAR` over INT64 and INT32 runs identical code yet
  differed by 13 % (136); drift is 3-13 % per day; 1-worker fork spread median 1.36x, max 6.3x
  (124.15). q11, q12, q17 and q19 are bimodal per fork and unattributed (135.6.2).
- LDBC uses SF1 parameters at every scale, so 21 of 30 queries return no rows at SF0.1 (47 D5).
  Kit gaps (150.0): the LDBC download needs curl (urllib gets 403), the `extend` and `vectorApi`
  profiler patterns match nothing, temporal-large rows are missing, LSQB long queries are dropped.
- Never measured: load throughput and p99 at 4-16 clients (150.0 follow-up; LDBC SF1 throughput
  0.55-0.72 of native, p99 about 2x); spill-on performance at any scale (140's gate task is
  unchecked; 137's +2-4 % spill-off cost at 1 worker is unattributed, no HEAD-vs-HEAD run).

Re-measure list (each item: the current evidence scope):
- vector capacity 2,048 (135.23: interpreted only, one run per capacity, SF up to 1) and the 1,024
  rule (151.4: gain 0.926 inside a base drift of 0.924);
- morsels per worker (124.13's laptop-tuned M = 8 failed at scale; 128's W = 16k compared only
  16k and 64k in one session, 1 worker not run);
- scheduler: ForkJoinPool lost at shallow idle and won 0.908 under default idle states (124.14,
  one fork per cell, SF0.1);
- single-worker gaps (cold LDBC SF1: 2,694 ms at 1 worker vs 1,107 ms at 4, 150.0);
- recursive frontier threshold 1,000 and maximum depth 30 (native constants, never measured);
- direct-join density 4 and chunk shift 14 (change 20: tiny database, error bars larger than
  differences), and the `int` direct-join flavor (36 risks);
- worker credit chunk 1 MiB (change 15: worker-scale measurement never done);
- vector ID hashing on AVX-512 (enabled only on the laptop's AVX2 profile, change 21);
- vector string kernels on AVX-512 (135.12: 11-77 % faster per bucket, EQUALS 1.2-2.8x, CONTAINS
  up to 4.8x; removed by 160 because LDBC string predicates are 0-1.9 % of time);
- native image (one Community build, 150.0); mmap page access (change 16: 7 % faster, below a 15 %
  rule, laptop, hot cache, 48 MB, 1 thread);
- 104's kill criteria K1, K3, K7 (one session); adaptive trigger 200 ms (151.2, never at SF10);
  temporal adjacency threshold 1/32 (149, one synthetic distribution); 150.1 options B, C, D
  (average degree about 10 only); scan-predicate keep limit 0.5 (126); minimum spill run 2 MiB
  (140: 72,482 runs and 19 GB read at a 12 MiB limit), the read-back window, and one repartitioning
  write against sub-partition re-read passes (138); the default codegen mode (134 never ran its
  typed medium and SF1 cells);
- memory constants: pool shares 40/40/10/10 and the 80 % budget (29, 31: invented values),
  per-frame page-cache heap views at large caches (32 D3: about 105 MB at 10 GiB, an estimate),
  budget sensitivity (135: typed large 1.49x slower at 4 GiB than 8 GiB, t7), region chunk 256 KiB
  and the region growth-exclusion size limit (124.8, laptop smoke), 64-byte allocator rounding,
  merged hash partition directories and the `DecodeScratch` start size (104.5 open questions);
- result-batch buffer recycling, and result reservations drawing on the unused EXECUTION floor
  instead of evicting the page cache's last block (37, never measured);
- GC choice: Parallel GC at 0.91 of G1 (124.10 MM4, 7 queries, t4); Graal as JIT (150.0 Q7, CE only);
- interpreter Vector API compare-to-bitmask (124.9 D10, 151.3: JMH 3.8-6.4x, never on AWS in the
  interpreter, end to end unproven); the expression-region ceiling of 26.6 % (100: LDBC SF0.1,
  laptop, one core, single executions);
- the generated extend step kernel and per-edge loop at degree 256-1024, and arithmetic/AML extend
  predicates at more than one worker (135.2, 135.16: gated at 1 worker only);
- generated hash, aggregate and top-k stages at SF10 (136 never ran its SF10 cell), with 136's open
  gate items: the result-merge share rule, the per-row slope, the LDBC adaptive residual (+2-7 %);
- early-completion volatile read refreshed per morsel (46, conditional, never measured);
- RE2/J NFA regex against native's DFA on the strings workload (156.1, no gate).

## What Changes

- A matrix of workloads: LDBC (per-scale parameters), LSQB (all 9 queries, on AWS), temporal, AML,
  typed, strings (new), fan-out; scales SF0.1, SF1, SF10; 1, 4 and 8 workers; cold and warm; at
  least 4 forks; native as one engine column (its timing scope stated on every figure).
- Same-session HEAD-vs-HEAD noise cells; tuned and default idle states; AMD and ARM hosts.
- Load mode with throughput and p99 at several client counts.
- Preflight checks: CPU frequency against maximum, recorded idle states, no timing under
  `perf stat` (it made q10 5.7x slower).
- Fix the kit gaps above; attribute LDBC q03, q09, q17, q19, LSQB q2 (2.73-2.90 s vs native
  1.65-1.74 s) and q4 (245-255 ms vs 95-96 ms) (141, 1 worker), fan-out (1.6x native, 150.0) and
  temporal b02 (about 2x native, 151); one per-fork JIT-log investigation of the bimodal queries.
- Run the re-measure list; a decision archived before a measurement-method fix is re-gated here.
- FinBench as an external temporal dataset beside the one synthetic shape (103).
- Method: 1-worker cells pinned to one CPU with a 20-60 s quiescent warm-up measure compiler
  contention and are costly; decide the spare-CPU option (135.6: spread 1.72 vs 2.44) (135.5.1,
  135.6.1, 135.8.1).
- More kit gaps: adaptive `compileNanos` double counting (135.6.2; `BenchmarkWorker` sums
  per-execution codegen compile time), break-even on series medians misreads LDBC t4 (150.0),
  async-profiler as a build-only tool (excluded in 27), owner counts by purpose per execution
  (135.5), per-phase end-of-production events (104.6 H5).
- More attribution: DEC128 depth 16 fused 2.5x slower than the interpreter, error-bearing cells
  2.5x faster interpreted, C2 SuperWord 2x slowdowns (104 grid); the shared kernel about 2x slower
  inside generated regions (134); CPU-spread cost doubling short queries (104.6 H5); typed scans
  and filters 1.58x/2.26x native (135.10 F4); grouping hash table about 2x native instructions per
  row and the hash-join probe outside LDBC (135.13); u8-agg 1.61x and the per-batch SUM overflow
  check (135.14); semi-mask `intersectMask` 8-16 % of q02/q12 and validity-reset zeroing 3-8 %
  (135.10, 135.11), with the compressed semi-mask variant (20); LSQB q1 (104.7: 1,361x, no scaling).
- Load mode also decides per-query worker caps and a thread bound across clients (104.7, 124.13,
  128: a 1-thread engine with 4 clients keeps about 5 cores busy).

- Re-gate legacy change 151 (temporal thesis; its gate was truncated, built from earlier sessions): class A,
  B and C against native and the same tree, with the ablation of code generation, the time-ordered adjacency
  and the time-respecting rewrite, including very sparse windows and the adjacency's selectivity threshold
  (T = 1/32, set after one a02 regression). Mechanisms that lose as defaults become opt-in rules (012), not
  removals (maintainer decision 2026-12-13).

- Report JMH cells fork by fork, not only as means: change 004's gate (AWS c7i.4xlarge, full preset, 6
  forks per tree) found `KernelLoopBenchmark` `contains` at 95 % selectivity bimodal by fork, about 17 µs
  or 35 µs per batch, in every tree, and the share of slow forks moved with an unrelated generator change.
  Find the cause (a JIT decision in the string kernel's loop) before such a cell backs a decision.

## Non-goals

- Pass/fail gates on native ratios; ratios are reported, not gated.
- Running the full matrix locally (maintainer-run on AWS).

## Capabilities

### Modified Capabilities
- `benchmark/perf-harness`: matrix, noise cells, idle profiles, preflight, load mode, schema.
- `benchmark/workloads`: per-scale LDBC parameters, LSQB set, strings workload.

## Impact

`benchmark` (runner, kit scripts, dataset builders, `harness-config.json`), `Makefile`. The historical campaign scripts under `benchmark/harness/remote/` (`session.py`,
`checkpoint2.py`, gate scripts) still name the `spike` module that change 002 removed; this change
replaces or deletes them.
