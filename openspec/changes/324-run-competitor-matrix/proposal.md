# Proposal

Depends on: 318-add-benchmark-workloads, 319-add-native-format-profiles, 314-add-server-distribution.

Status: draft stub placed by the maintainer on 2026-12-26. It absorbs draft 035 (complete benchmark
matrix coverage), whose text follows.

## Why

The thesis needs a public comparison: a pure-Java engine with dynamic class loading against native
and other graph engines, on standard suites, at several scales, embedded and as a server.

## What Changes

- A matrix at SF 0.1, 1 and 10 over the workloads of 318 for: native Ladybug, Relate (Neo4j),
  lance-csr, DuckPGQ, Neo4j Community, Ladybug4j in process through Arrow, and Ladybug4j as a Bolt
  server on localhost (314). Ladybug4j runs interpreted at SF 0.1 and eager at the larger scales.
- Each system's version, configuration, warm-up and loading pinned in the plan; results with their
  scope (host, CPU, idle states, workers, forks, warm or cold) and noise cells, run on AWS by the
  maintainer.
- The re-measure list and coverage gaps of draft 035 below, run on the same kit.

## Carried from draft 035

### Why

Change 005 delivered the matrix kit (plans, rotated rounds, noise twins, fixed-cost and data groups, warm
attribution) and one AWS session: LDBC regression SF1 and SF10, LSQB SF1, the LDBC-shaped set at SF1 and SF10,
scenario `medium`, temporal `medium` classes A and B, and an LSQB switch plan, all on c7i.4xlarge (SF10 on
r7i.4xlarge) with deep idle states off (results in `openspec/history/measurements.md`, 005 and 006). It did not
cover:

- **Hosts and idle profiles:** AMD and ARM hosts; a default-idle profile beside the tuned one; SF10 on a c7i host
  with a noise twin (the r7i twin ran 0.91 of its cell, so the 1-worker SF10 numbers are labelled noisy).
- **Modes of measurement:** cold cells (spawn to first result), load mode with throughput and p99 at 1, 4 and 16
  clients and its per-query worker caps and thread bound across clients (104.7, 124.13, 128).
- **Workloads on the matrix:** typed (`types-medium`), fan-out, a strings workload, temporal `large` and class C,
  LSQB above SF1 (only `hf-lsqb-sf1` is pinned), LDBC SF0.1 with its own parameters (21 of 30 regression queries
  are empty there), FinBench as an external temporal dataset (103).
- **Report scope:** fixed-cost ratios with an in-JVM drain window beside the Arrow window (about 10 % of LDBC q03
  is Arrow stream import and close inside the Java window, absent from native's); RSS with a fixed heap size (G1
  heap growth makes point-query RSS 230-800 MB against 145 MB native while the engine keeps 1-25 MB).
- **Kit gaps:** preflight against the maximum CPU frequency (the c7i guests expose none); adaptive
  `compileNanos` double counting (135.6.2); break-even on series medians (150.0); owner counts by purpose per
  execution (135.5); per-phase end-of-production events (104.6 H5); a tree list in plans that is not a host path
  (`lsqb-switches` names `../lb005-w`, a sibling tree on the host).
- **Legacy 151 re-gate:** class A, B and C against native and the same tree, with the ablation of code
  generation, the time-ordered adjacency and the time-respecting rewrite, very sparse windows and the adjacency
  threshold T = 1/32; mechanisms that lose as defaults become opt-in rules (016), not removals (maintainer,
  2026-12-13). The 005 session measured classes A and B only (17 queries without controls: interpreted 0.63,
  adaptive 0.48 of native at 1 worker).
- **JMH fork bimodality:** `KernelLoopBenchmark` `contains` at 95 % selectivity is about 17 or 35 us per batch by
  fork in every tree (004 gate); find the JIT decision before such a cell backs a decision; report JMH fork by fork.
- **Attribution items not reached:** DEC128 depth 16 fused 2.5x slower than the interpreter, error-bearing cells
  2.5x faster interpreted, C2 SuperWord 2x slowdowns (104 grid); the shared kernel about 2x slower inside
  generated regions (134); CPU spread doubling short queries (104.6 H5); typed scans and filters 1.58x/2.26x native
  (135.10 F4); grouping about 2x native instructions per row (135.13); u8-agg 1.61x and the per-batch SUM overflow
  check (135.14); the compressed semi-mask variant (20); LSQB q1's scaling (now 0.31-0.44 of native at 4-8
  workers, 1.31 at 1).

Re-measure list carried from 005 (each item: its evidence scope, and the 005 session's status):
- vector capacity 2,048 (135.23: interpreted only, one run per capacity, SF up to 1) and the 1,024 rule (151.4:
  gain 0.926 inside a base drift of 0.924); 005: LSQB SF1 interpreted at 1 and 4 workers, 1,024 and 4,096 both
  1.00 of 2,048; other workloads open;
- morsels per worker (124.13's laptop-tuned M = 8 failed at scale; 128's W = 16k compared only 16k and 64k in one
  session, 1 worker not run); 005: rows per worker 1 at 4 workers took LSQB to 0.82 of the default (q6 0.40, q3
  0.53), so the worker count from source rows is a parity cause (007);
- scheduler: ForkJoinPool lost at shallow idle and won 0.908 under default idle states (124.14, one fork per
  cell, SF0.1);
- single-worker cold gaps (cold LDBC SF1: 2,694 ms at 1 worker vs 1,107 ms at 4, 150.0);
- recursive frontier threshold 1,000 and maximum depth 30 (native constants, never measured);
- direct-join density 4 and chunk shift 14 (change 20: tiny database), and the `int` direct-join flavor (36
  risks); 005: direct join off 1.00-1.01 on LSQB SF1;
- worker credit chunk 1 MiB (change 15: worker-scale measurement never done);
- vector ID hashing on AVX-512; 005: done (kernel 0.25-0.38 of scalar, on by default at 512 bits; LSQB end to end
  0.99-1.00);
- vector string kernels on AVX-512 (135.12: 11-77 % faster per bucket, EQUALS 1.2-2.8x, CONTAINS up to 4.8x;
  removed by 160 because LDBC string predicates are 0-1.9 % of time); 005: `StringKernels.contains` is 21 % of
  LDBC q05 and of scenario `str-edge-contains`, so the removal reason no longer holds there;
- native image (one Community build, 150.0); mmap page access (change 16: 7 % faster, below a 15 % rule, laptop,
  hot cache, 48 MB, 1 thread);
- 104's kill criteria K1, K3, K7 (one session); adaptive trigger 200 ms (151.2, never at SF10); temporal adjacency
  threshold 1/32 (149, one synthetic distribution); 150.1 options B, C, D (average degree about 10 only);
  scan-predicate keep limit 0.5 (126); minimum spill run 2 MiB (140), the read-back window, and one repartitioning
  write against sub-partition re-read passes (138); the default codegen mode (134 never ran its typed medium and
  SF1 cells); 005: adaptive against interpreted at 4 workers is 1.00/0.98 on LDBC SF1, 1.62/1.55 on LSQB, 1.82/1.75
  on the LDBC-shaped set, 0.31/0.35 on scenario edges, 0.49/0.55 on scenario nodes;
- memory constants: pool shares 40/40/10/10 and the 80 % budget (29, 31: invented values), per-frame page-cache
  heap views at large caches (32 D3), budget sensitivity (135: typed large 1.49x slower at 4 GiB than 8 GiB), region
  chunk 256 KiB and the region growth-exclusion size limit (124.8), 64-byte allocator rounding, merged hash
  partition directories and the `DecodeScratch` start size (104.5); the region retention rule itself moved to 011;
- result-batch buffer recycling, and result reservations drawing on the unused EXECUTION floor (37);
- GC choice: Parallel GC at 0.91 of G1 (124.10 MM4, 7 queries, t4); Graal as JIT (150.0 Q7, CE only);
- interpreter Vector API compare-to-bitmask (124.9 D10, 151.3: JMH 3.8-6.4x, never on AWS in the interpreter);
  the expression-region share of interpreted time (100: LDBC SF0.1, laptop, single executions: median about 3 %, q13 66.9 %, q22 41.7 %, q02 26.6 %; see 013-4 C45);
- the generated extend step kernel and per-edge loop at degree 256-1024, and arithmetic/AML extend predicates at
  more than one worker (135.2, 135.16);
- generated hash, aggregate and top-k stages at SF10 (136), with 136's open gate items;
- early-completion volatile read refreshed per morsel (46);
- RE2/J NFA regex against native's DFA (156.1); 005: scenario `str-regex` 1.13-1.15 of native.

### What Changes

- Plans for the missing hosts, idle profiles, cold and load cells, workloads and scales above; the kit and report
  gaps fixed; the legacy 151 re-gate; the re-measure items run, each either confirmed with its new scope or
  handed to the change that owns its mechanism.

### Non-goals

Fixing the gaps the plans find (007, 008, 009, 011, 013-1..013-5).

### Impact

`benchmark` (matrix plans, runners, report), `benchmark/harness/datasets`.
