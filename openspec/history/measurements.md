# Measurements

Non-normative. Measurement tables from the first 182 changes that are worth keeping, copied from their
archived designs on 2026-12-11. Every table carries its scope line (host, scale, workers, forks, mode,
warm or cold, noise label). Ratios are Ladybug4j time over native time unless a table says otherwise.
Read the scope before drawing a conclusion: most gates ran on one AWS host type with deep CPU idle
states disabled and one or two forks per cell; laptop and smoke numbers are labelled as such and are
never evidence for a rule. Parts follow the archive order.

## Part 1

### 15 — memory/view/selection JMH smoke (2026-10-26)
Scope: i5-1335U laptop (12 threads), Temurin 25.0.4.1+1, dev container; JMH 1.37 `-f 1 -wi 2 -w 1s -i 3 -r 1s -prof gc`; scale n/a (2,048-row batch); native n/a; smoke, laptop.

| Case | Score (ns/op) | Alloc (B/op) |
|---|---|---|
| `VectorViewBenchmark.perRowAccessors`, 2,048 longs, no nulls | 1,740 ± 409 | 0 |
| `VectorViewBenchmark.batchView`, no nulls | 458 ± 154 | 48 (the view) |
| `LeaseLifetimeBenchmark.leaseReadClose`, `OWNER` | 121 ± 50 | 104 |
| `LeaseLifetimeBenchmark.leaseReadClose`, `CHECKED_LEASE` | 8,000 ± 6,649 | 216 |
| `LeaseLifetimeBenchmark.leaseReadCloseFourThreads`, `OWNER` | 151 ± 10 | 104 |
| `LeaseLifetimeBenchmark.leaseReadCloseFourThreads`, `CHECKED_LEASE` | 45,680 ± 160,879 | 216 |
| `GovernorAdmissionBenchmark.monitor`, 4 threads | 701 ± 2,280 | 0 |
| `GovernorAdmissionBenchmark.compareAndSet`, 4 threads | 613 ± 73 | 0 |
| `GovernorAdmissionBenchmark.credit`, 4 threads | 645 ± 439 | 0 |

| Form, density | `nextPosition` | `SelectionCursor` | raw segment loop |
|---|---|---|---|
| `INDEXED`, 10% | 1,199 | 280 | 17 |
| `BITMASK`, 10% | 766 | 183 | 116 |
| `INDEXED`, 90% | 50,855 | 2,633 | 117 |
| `BITMASK`, 90% | 6,958 | 2,622 | 966 |

String kernels, 2,048-row ASCII morsel, ALL, no nulls (vector allocates per row due to non-intrinsified masked loads):

| Shape | Scalar (ns/op) | Vector (ns/op) | Vector alloc (B/op) | Improvement |
|---|---|---|---|---|
| `EQUALS` 8 | 37,800 | 120,962 | 393,377 | −220% |
| `EQUALS` 32 | 59,268 | 34,526 | 160 | +41.7% |
| `EQUALS` 128 | 138,451 | 45,637 | 160 | +67.0% |
| `CONTAINS` 8 / 3 | 34,142 | 88,067 | 508,177 | −158% |
| `CONTAINS` 128 / 20 | 415,972 | 782,306 | 2,204,774 | −88.1% |

### 16 — page-access mechanism, pool vs mmap (2026-10-26)
Scope: i5-1335U laptop, 38 GiB, Linux 7.2.11, dev container, Temurin 25.0.4.1+1; mid-scale fixture 48,672,768 B, fixture in page cache; 1 thread; 2 fresh JVMs per candidate, 1 warmup + 5 timed runs; native v0.21.1 fixture; warm; smoke, laptop.

| Candidate | Reads per run | Timed runs (ms) | Median (ms) | Peak RssAnon growth (KiB) | Peak RssFile growth (KiB) |
|---|---|---|---|---|---|
| pool (64+ frames of 4 KiB) | 6,068 | 231, 210, 212, 183, 155 | 210 | 86,500 | 180 |
| mapped (1 MiB windows) | 31 | 173, 174, 168, 162, 162 | 168 | 56,668 | 5,668 |
| pool, second JVM | 6,068 | 194, 160, 161, 164, 190 | 164 | 80,564 | 244 |
| mapped, second JVM | 31 | 300, 232, 201, 252, 167 | 232 | 85,600 | 5,368 |

### 16 — storage read paths before/after, JMH smoke (2026-10-26)
Scope: same laptop and JDK; mid-scale fixture; JMH 1 fork, 2×1 s warmup, 3×1 s measurement, GC profiler; one 2,048-row batch per op; "before" = parent commit 0e1b043 with a temporary adapter; smoke, laptop.

| Case | Before ns/op | After ns/op | Before B/op | After B/op | Before page reads/op | After page reads/op |
|---|---|---|---|---|---|---|
| node scan, bit-packed INT64 (`creationDate`) | 37,460 ± 56,369 | 7,080 ± 892 | 15,294 | 63 | 3.49 | 2.51 |
| node scan, nullable DATE (`birthday`) | 48,928 ± 7,032 | 7,515 ± 1,907 | 16,693 | 57 | 3.86 | 1.02 |
| node scan, dictionary STRING (`city`) | 144,849 ± 101,110 | 63,656 ± 37,633 | 40,113 | 138 | 3.37 | ≈ 0 |
| CSR expansion, hub (`KNOWS` fwd node 7) | 135,163 ± 47,792 | 23,676 ± 6,183 | 61,240 | 144 | 14.67 | ≈ 0 |
| CSR expansion, sparse (5 nodes in 3 groups) | 16,978 ± 2,329 | 1,386 ± 166 | 144,312 | 4,092 | 10.0 | ≈ 0 |
| CSR range count (2,048 bound nodes) | 37,462 ± 2,058 | 13,973 ± 9,838 | 51,108 | 0.1 | 4.0 | ≈ 0 |

### 21 — generated filter regions and vector ID hash (2026-10-28)
Scope: i5-1335U (AVX2, no AVX-512), JDK 25.0.4, 256-bit species; benchmark-small-db batch (2,048 rows); JMH 1 fork, 2×1 s warmup, 3×1 s measurement, GC profiler, single thread; Janino backend (since replaced); smoke, laptop. Units are µs/op (B/op).

| filter | selection | scalar | generated dense | generated sparse |
|---|---|---|---|---|
| `c.content CONTAINS "World War II" AND c.length > 1000` | ALL | 119.4 (433 B) | 94.4 (0.7 B) | 96.1 (0.7 B) |
| same | BITMASK 10% | 11.0 (432 B) | 8.5 (0.1 B) | 8.3 (0.1 B) |
| same | BITMASK 25% | 26.6 (432 B) | 21.2 (0.2 B) | 21.2 (0.2 B) |
| same | BITMASK 50% | 54.6 (432 B) | 37.8 (0.3 B) | 40.7 (0.3 B) |
| `p.birthday > DATE` literal | ALL | 11.4 (192 B) | 2.0 (0 B) | 2.1 (0 B) |
| same | BITMASK 10% | 1.36 (144 B) | 0.59 (0 B) | 0.60 (0 B) |
| same | BITMASK 25% | 3.13 (144 B) | 1.08 (0 B) | 1.22 (0 B) |
| same | BITMASK 50% | 5.77 (144 B) | 1.64 (0 B) | 2.20 (0 B) |

| table IDs | scalar (ns/op) | vector (ns/op) |
|---|---|---|
| 1 | 3825 (48 B) | 1716 (0 B) |
| 3 | 3769 (48 B) | 2313 (0 B) |

Skipped as non-evidence: change 19 PipelineBenchmark (setup-dominated, tiny fixture) and change 20 HashJoinBenchmark q9 (error bars exceed every difference).

### 43 — AggregateBenchmark smoke (2026-10-30)
Scope: laptop dev container, Intel Core i5-1335U (12 HW threads), 38 GiB, Linux 7.2.11, Temurin JDK 25.0.4.1; benchmark-small-db (250 persons); one whole execution per op, 1 worker; JMH smoke preset, 3 measured iterations, GC profiler; native not compared; noise: smoke (error bars wider than the means)

| Case | Query | Time/op | B/op |
|---|---|---|---|
| `q12` | LDBC q12: ungrouped `COUNT(DISTINCT c.ID)` over two joins | 700 µs ± 2001 | 581 799 ± 16 689 |
| `groupedCount` | `MATCH (p:Person) RETURN p.gender, COUNT(*)` | 542 µs ± 1221 | 353 569 ± 8 694 |

### 87 — Flaky-test baseline pass counts on the unchanged tree (2026-10-31)
Scope: 12-core dev container, repeat runner with a fresh JVM per repetition, tree 6e16ff2; not a performance measurement; noise: laptop

| Test | 50 runs, 6 parallel | 100 runs, 24 parallel |
| --- | --- | --- |
| `PipelineRuntimeTest.closingTheSchedulerCancelsQueuedWorkerJobs` | 50/50 | 100/100 |
| `QueryCancellationHarnessTest` | 50/50 | 25/100 |
| `InterruptSafeDatabaseTest` | 50/50 | 100/100 (method) |
| `DatabaseMemoryTest` | 11/50 | not run |
| `IndexEvictionStressTest` | 8/50 | not run |
| `RebuiltIndexAllocationTest` | 49/50 (32 B per lookup) | not run |
| `HashJoinTest.aListGroupBuild…` | 38/50 (up to 7,665 B per batch) | not run |

### 104.1 — LDBC string-copy gate, before/after (2026-11-02)
Scope: AWS c7i.4xlarge (Xeon 8488C), Ubuntu 26.04.1, Temurin 25.0.4.1+1; LDBC SF0.1; JMH `LdbcExecutionBenchmark` full preset (3 forks × 10 × 2 s, `-prof gc`); 1 thread pinned to CPU 1; warm prepared statements, interpreted; session machine 2.8 % (JMH) / 3.1 % (native) slower than at baseline time per calibration; noise label per row as in the design ("fact" / "noisy" under the 5 % rule). Native warm medians, 1 thread, same instance (104 phase 3): q01 0.06 ms, q03 0.01 ms, q08 0.18 ms, q09 0.05 ms, q17 0.86 ms, q20 0.26 ms, q26 0.13 ms.

| Query | Before (µs) | After (µs) | Error (99.9 %) | Label | Change | Fork means (µs) | Heap per execution (bytes) before → after |
|---|---|---|---|---|---|---|---|
| q01 | 2,378 | 1,776 | 10.2% | noisy | −25 % | 1,731, 1,821, 1,777 | 526,113 → 525,735 |
| q03 | 331 | 343 | 0.7% | fact | +3.5 % | 341, 345, 341 | 343,988 → 343,853 |
| q08 | 2,638 | 2,741 | 6.9% | noisy | +3.9 % | 2,785, 2,715, 2,723 | 747,753 → 748,016 |
| q09 | 1,878 | 1,871 | 13.2% | noisy | −0.4 % | 1,890, 1,862, 1,860 | 692,331 → 692,201 |
| q17 | 29,650 | 15,260 | 5.4% | noisy | −49 % | 15,136, 15,298, 15,346 | 922,426 → 920,659 |
| q20 | 20,582 | 17,451 | 3.0% | fact | −15 % | 17,510, 17,360, 17,484 | 246,501 → 246,293 |
| q26 | 2,241 | 1,625 | 9.4% | noisy | −27 % | 1,664, 1,630, 1,580 | 630,224 → 629,792 |

### 104.2 — same-session A/B, HEAD vs lazy scratch (2026-11-02)
Scope: AWS c7i.4xlarge (Xeon 8488C), Temurin 25.0.4.1+1; LDBC SF0.1; JMH `LdbcExecutionBenchmark` full preset (3 forks × 10 × 2 s, `-prof gc`); 1 thread pinned to CPU 1; warm prepared statements, interpreted; one tmux job, HEAD (b79ff73) then change twice; calibrations 4,781 / 4,789 / 4,845 ns JMH, stable; noise: errors in parentheses (99.9 %).

| Query | HEAD (µs, error) | Change, run 1 (µs, error) | Change, run 2 (µs, error) | Change vs HEAD | Heap per execution HEAD → change |
|---|---|---|---|---|---|
| q01 | 2,010 (12.3 %) | 1,993 (11.1 %) | 1,911 (10.2 %) | −0.8 %, −4.9 % | 526 → 161 KB |
| q03 | 366 (0.4 %) | 343 (1.2 %) | 335 (1.1 %) | −6.3 %, −8.6 % | 344 → 81 KB |
| q08 | 3,120 (10.6 %) | 3,073 (9.5 %) | 3,081 (9.5 %) | −1.5 %, −1.2 % | 749 → 382 KB |
| q09 | 2,188 (15.6 %) | 2,037 (14.0 %) | 2,056 (16.7 %) | −6.9 %, −6.0 % | 693 → 203 KB |
| q17 | 17,516 (8.0 %) | 16,947 (5.8 %) | 16,731 (6.2 %) | −3.2 %, −4.5 % | 921 → 497 KB |
| q20 | 19,416 (3.3 %) | 19,230 (3.8 %) | 18,713 (4.0 %) | −1.0 %, −3.6 % | 246 → 124 KB |
| q26 | 1,935 (15.5 %) | 1,689 (11.1 %) | 1,834 (16.4 %) | −12.8 %, −5.2 % | 630 → 141 KB |

### 104.3 — cost of scratch allocate/close paths (2026-11-02)
Scope: `ScratchAllocationBenchmark` (common JMH), smoke preset (1 fork, 2 × 1 s warmup, 3 × 1 s measurement, `-prof gc`); laptop i5-1335U, clocks not pinned; 1 thread; standalone governor, OWNER lifetime mode; smoke, wide errors, read as proportions.

| Case | 16 KiB (ns/op) | 1 MiB (ns/op) |
|---|---|---|
| Arrow `buffer` plus `close`, no owner | 178 ± 40 | 175 ± 43 |
| `Arena.ofShared()` open plus close | 7,289 ± 4,859 | 7,444 ± 2,454 |
| Owner allocate plus close | 7,660 ± 10,159 | 8,222 ± 11,121 |
| Owner allocate, one store per 4 KiB page, close | 8,240 ± 8,621 | 9,829 ± 16,000 |
| `ScratchBuffers.allocate` (zero fill) plus close | 8,880 ± 14,382 | 31,867 ± 10,999 |
| Zero fill of an already touched buffer | 231 ± 10 | 19,150 ± 2,295 |

### 104.3 — shared-arena close handshakes per execution (2026-11-02)
Scope: laptop i5-1335U, bench jar, LDBC SF0.1, 1 thread, 1,000 measured runs with `-Xlog:handshake=debug` (logging on inflates times), interpreted; laptop.

| Query | Executions (cold, warmup, warm) | Arena closes per execution | Mean handshake | Handshake time per execution | Warm median (logging on) |
|---|---|---|---|---|---|
| q03 | 8,835 | 32.0 | 3.1 µs | 99 µs | 461 µs |
| q08 | 1,944 | 219.0 | 3.6 µs | 796 µs | 3,772 µs |

### 100 — expression-region share and first-compile cost, LDBC SF0.1 (2026-11-01)
Scope: laptop dev container, Intel Core i5-1335U, one performance core (`taskset -c 2`) shared with JFR and GC threads; Temurin 25.0.4.1+1; LDBC SF0.1, 30 regression queries; 1 worker; interpreted vs eager; one profile per query and mode (single executions, differences between wall columns are noise); code at 90b616d; smoke, laptop. Shares below a 10 ms execution floor not reported.

| Query | Rows | Interpreted ms | Eager ms | Region share, interpreted | Region share, eager | First-compile `CODEGEN` ms |
|---|---:|---:|---:|---:|---:|---:|
| q01 | 0 | 54.1 | 48.6 | 2.6% | 2.4% | 259.7 |
| q02 | 0 | 35.4 | 32.2 | 26.6% | 2.6% | 263.0 |
| q03 | 0 | 6.4 | 7.1 | below floor | below floor | discarded |
| q04 | 0 | 17.0 | 14.8 | below floor | 2.6% | 325.3 |
| q05 | 0 | 57.3 | 45.2 | 2.7% | 3.0% | 280.6 |
| q06 | 0 | 42.4 | 39.6 | 17.6% | 1.8% | 298.6 |
| q07 | 0 | 47.2 | 61.2 | 9.0% | 2.5% | 295.1 |
| q08 | 1 | 33.2 | 35.8 | 1.6% | 2.4% | 250.4 |
| q09 | 0 | 25.5 | 22.5 | 3.5% | 1.4% | 268.2 |
| q10 | 0 | 43.0 | 44.4 | 2.5% | 5.0% | 272.7 |
| q11 | 1 | 78.9 | 75.4 | 7.5% | 0.8% | 260.8 |
| q12 | 1 | 39.7 | 39.1 | 2.4% | 2.3% | 294.6 |
| q13 | 1 | 14.7 | 12.7 | 66.9% | 29.8% | 269.0 |
| q14 | 1 | 13.2 | 16.6 | 0.9% | below floor | 287.5 |
| q15 | 1 | 43.3 | 38.4 | 16.2% | 2.0% | 240.6 |
| q16 | 1 | 23.3 | 21.4 | 4.3% | below floor | 294.4 |
| q17 | 1 | 84.9 | 70.0 | 0.6% | 0.9% | 242.0 |
| q18 | 1 | 69.0 | 67.1 | 3.0% | 9.3% | 299.5 |
| q19 | 1 | 93.3 | 103.2 | 1.4% | 9.8% | 244.5 |
| q20 | 1 | 71.7 | 68.4 | 14.1% | 21.5% | 337.2 |
| q21 | 1 | 9.3 | 6.0 | 0.1% | below floor | 331.8 |
| q22 | 1 | 21.6 | 16.8 | 41.7% | 2.4% | 284.9 |
| q23 | 1 | 58.1 | 60.5 | 9.7% | 3.3% | 276.3 |
| q24 | 1 | 55.9 | 54.3 | 2.4% | 3.2% | 331.1 |
| q25 | 1 | 16.4 | 17.4 | 38.8% | 33.7% | 334.0 |
| q26 | 1 | 56.4 | 55.6 | 15.7% | 5.6% | 309.6 |
| q27 | 1 | 46.5 | 49.6 | 2.2% | 3.0% | 292.2 |
| q28 | 1 | 17.7 | 15.7 | 2.6% | 2.4% | 285.0 |
| q29 | 1 | 21.4 | 18.3 | 38.5% | 37.6% | 291.5 |
| q30 | 1 | 181.9 | 184.9 | 0.0% | 0.1% | 335.5 |

### 71 — WAL inventory left by native v0.22.1 per workload and leave-behind mode (2026-11-01)
Scope: released lbug_cli v0.22.1 (SHA-256 554b279f…5050) and `ladybug4j wal inspect --json`; W1/W7 COPY 2,000 Person + 5,000 Knows, W2 50 nodes + 50 rels one per transaction, W3–W6 on a 100-node/200-rel checkpointed base; L1 checkpointing off + normal exit, L2 SIGKILL after last commit, L3 defaults + normal exit; correctness inventory, not timing; deterministic.

| Cell | Artifacts | WAL bytes | Commits | Records | Support |
|---|---|---|---|---|---|
| W1 × L1 | WAL | 731 | 2 | CREATE_CATALOG_ENTRY 2 | DECODED 4, OPAQUE 2 |
| W1 × L2 | none | — | — | — | — |
| W1 × L3 | none | — | — | — | — |
| W2 × L1 | WAL | 21,471 | 102 | CREATE_CATALOG_ENTRY 2, TABLE_INSERTION 100 | DECODED 254, PARTIAL 50, OPAQUE 2 |
| W2 × L2 | WAL | 21,471 | 102 | CREATE_CATALOG_ENTRY 2, TABLE_INSERTION 100 | DECODED 254, PARTIAL 50, OPAQUE 2 |
| W2 × L3 | none | — | — | — | — |
| W3 × L1 | WAL | 1,117 | 4 | NODE_UPDATE 3, TABLE_INSERTION 3, REL_UPDATE 1 | DECODED 12, PARTIAL 3 |
| W3 × L2 | WAL | 1,117 | 4 | NODE_UPDATE 3, TABLE_INSERTION 3, REL_UPDATE 1 | DECODED 12, PARTIAL 3 |
| W3 × L3 | none | — | — | — | — |
| W4 × L1 | WAL | 1,338 | 3 | NODE_UPDATE 11, REL_UPDATE 2 | DECODED 17, PARTIAL 2 |
| W4 × L2 | WAL | 1,338 | 3 | NODE_UPDATE 11, REL_UPDATE 2 | DECODED 17, PARTIAL 2 |
| W4 × L3 | none | — | — | — | — |
| W5 × L1 | WAL | 921 | 4 | TABLE_INSERTION 1, NODE_DELETION 2, REL_DELETION 2, REL_DETACH_DELETE 2 | DECODED 11, PARTIAL 4 |
| W5 × L2 | WAL | 921 | 4 | TABLE_INSERTION 1, NODE_DELETION 2, REL_DELETION 2, REL_DETACH_DELETE 2 | DECODED 11, PARTIAL 4 |
| W5 × L3 | none | — | — | — | — |
| W6 × L1 | WAL | 1,832 | 10 | CREATE_CATALOG_ENTRY 3, DROP_CATALOG_ENTRY 2, ALTER_TABLE_ENTRY 3, UPDATE_SEQUENCE_NAMED 3, TABLE_INSERTION 2 | DECODED 25, PARTIAL 2, OPAQUE 6 |
| W6 × L2 | WAL | 1,832 | 10 | CREATE_CATALOG_ENTRY 3, DROP_CATALOG_ENTRY 2, ALTER_TABLE_ENTRY 3, UPDATE_SEQUENCE_NAMED 3, TABLE_INSERTION 2 | DECODED 25, PARTIAL 2, OPAQUE 6 |
| W6 × L3 | none | — | — | — | — |
| W7 × L1 | WAL | 25,086 | 113 | CREATE_CATALOG_ENTRY 2, TABLE_INSERTION 104, NODE_UPDATE 14, REL_UPDATE 4, NODE_DELETION 2, REL_DELETION 3, REL_DETACH_DELETE 2 | DECODED 294, PARTIAL 61, OPAQUE 2 |
| W7 × L2 | WAL | 24,380 | 111 | TABLE_INSERTION 104, NODE_UPDATE 14, REL_UPDATE 4, NODE_DELETION 2, REL_DELETION 3, REL_DETACH_DELETE 2 | DECODED 290, PARTIAL 61 |
| W7 × L3 | none | — | — | — | — |

### 104 — calibrations and stability (2026-11-01/02)
Scope: c7i.4xlarge (Xeon Platinum 8488C, 8C/16T, AVX-512), Temurin 25.0.4.1+1, (a) JMH spike variant 1, depth 4, INT64, in-cache, full preset; (b) native a03 on temporal small, 1 thread, 30 runs; native v0.22.1; calibration 4 after 8 idle hours; noise: unstable by rule, maintainer declared stable.

| Calibration | Time (UTC) | (a) JMH median, spread | (b) native `a03` median, spread |
|---|---|---|---|
| 1 | 11-01 22:49 | 4 885 ns, 0.5 % | 320.8 ms, 0.8 % |
| 2 | 11-02 02:36 | 4 815 ns, 0.8 % | 316.5 ms, 2.2 % |
| 3 | 11-02 03:17 | 4 795 ns, 0.8 % | 315.2 ms, 1.7 % |
| 4 | 11-02 11:18 | 4 518 ns, 0.3 % | 295.4 ms, 0.2 % |

### 104 — native scaling, 1 thread, classes A and B (2026-11-01/02)
Scope: same instance, native v0.22.1 released, CPU 1, 2 forks, warm median ms; temporal small/medium/large; large run read with calibration 4 drift (~6 %); mostly facts. The per-query 1/4-thread tables for small, medium, large and LDBC SF0.1 are in the design (lines 376–588) and can be re-measured with the pinned binary.

| Query | small | medium | large | medium/small | large/medium |
|---|---|---|---|---|---|
| a01_window_sum_1pct | 28.2 | 252.7 | 2,574 | 9.0× | 10.2× |
| a01_window_sum_1pct_ctl | 335.7 | 2,989.8 | 29,456 | 8.9× | 9.9× |
| a02_window_count_10pct | 31.1 | 306.5 | 3,150 | 9.9× | 10.3× |
| a02_window_count_10pct_ctl | 24.3 | 200.1 | 1,859 | 8.2× | 9.3× |
| a03_window_sum_50pct | 322.1 | 2,963.7 | 29,925 | 9.2× | 10.1× |
| a03_window_sum_50pct_ctl | 548.7 | 4,977.6 | 50,058 | 9.1× | 10.1× |
| a04_structuring_daily | 149.5 | 1,417.0 | 13,838 | 9.5× | 9.8× |
| a04_structuring_daily_ctl | 129.0 | 1,204.9 | 12,619 | 9.3× | 10.5× |
| a05_velocity_7d | 36.3 | 312.3 | 3,020 | 8.6× | 9.7× |
| a05_velocity_7d_ctl | 24.1 | 199.9 | 1,861 | 8.3× | 9.3× |
| a06_risk_score_case | 240.5 | 2,319.0 | 26,499 | 9.6× | 11.4× |
| a06_risk_score_case_ctl | 235.1 | 2,054.6 | 22,575 | 8.7× | 11.0× |
| b01_relay_pair | 358.2 | 3,269.7 | 34,843 | 9.1× | 10.7× |
| b01_relay_pair_ctl | 271.6 | 2,552.1 | 27,654 | 9.4× | 10.8× |
| b02_fan_in_window | 1,581.3 | 16,350.4 | timeout | 10.3× | — |
| b02_fan_in_window_ctl | 5,132.3 | 49,535.5 | failed | 9.7× | — |

(b02_fan_in_window_ctl at large fails natively: "Buffer manager exception: Unable to allocate memory! The buffer pool is full…" at the default buffer pool.)

### 104 — native class C at small: time against length bound (2026-11-01)
Scope: same instance, native v0.22.1, 1/4 threads, 2 forks, warm medians; facts.

| Length | Form | Time-respecting ms (1 / 4 threads) | Control ms (1 / 4 threads) | Valid paths (count form) | Endpoint pairs, respecting / control |
|---|---|---|---|---|---|
| 2 | exists | 7,722 / 5,991 | 3,629 / 3,581 |  |  |
| 2 | count | 7,767 / 5,940 | 3,615 / 3,567 | 3872 |  |
| 2 | endpoints | 137 / 90 | 49 / 48 |  | 41 / 6889 |
| 3 | exists | 16,700 / 9,681 | 5,644 / 5,228 |  |  |
| 3 | count | 16,687 / 9,917 | 5,552 / 5,225 | 4047 |  |
| 3 | endpoints | 253 / 144 | 75 / 68 |  | 44 / 21381 |
| 4 | exists | 38,250 / 18,008 | 9,490 / 7,810 |  |  |
| 4 | count | 37,600 / 18,111 | 9,023 / 7,733 | 4085 |  |
| 4 | endpoints | 508 / 251 | 135 / 105 |  | 44 / 54477 |

### 104 — Ladybug4j snapshot against native, LDBC SF0.1 (2026-11-02)
Scope: same instance, change 102 runner, 2 forks, 1 and 4 workers, warm; Java includes export/drain/checksum, native excludes result reading; noisy (0/30 cells facts on both sides).

| Workers | Mode | Status | Geo-mean Ladybug4j/native | Min | Max | Facts (both sides) |
|---|---|---|---|---|---|---|
| 1 | interpreted | {'ok': 30} | 19.7× | 3.3× | 98.4× | 0/30 |
| 1 | eager | {'ok': 30} | 20.1× | 2.9× | 162.2× | 0/30 |
| 1 | tiered | {'ok': 30} | 18.3× | 2.7× | 158.2× | 0/30 |
| 4 | interpreted | {'ok': 30} | 6.8× | 1.8× | 115.0× | 0/30 |
| 4 | eager | {'ok': 30} | 6.0× | 1.3× | 116.4× | 0/30 |
| 4 | tiered | {'ok': 30} | 5.9× | 1.5× | 113.6× | 0/30 |

### 104 — spike grid, ns per batch of 2 048 rows (2026-11-02)
Scope: same instance, JMH, CPU 1, 1 thread, 2 forks × (3×1 s warm-up, 5×1 s measure), -prof gc, synthetic Arrow-layout off-heap data; ± is the 99.9 % score error; `*` noisy. Cell key: shape:type:depth:selectivity:null%:selection:working-set:error-rate.

| Cell | Interpreter | Fused | Fused + Vector API | ClassFile |
|---|---|---|---|---|
| arith:INT64:d1:s100:n0:all:cache:e0 | 2,477 ±1% | 1,585 ±54%* | 769 ±1% | 1,208 ±1% |
| arith:INT64:d4:s100:n0:all:cache:e0 | 4,862 ±1% | 3,462 ±1% | — | 3,471 ±0% |
| arith:INT64:d16:s100:n0:all:cache:e0 | 20,384 ±5% | 14,082 ±1% | — | 14,047 ±1% |
| arith:DOUBLE:d1:s100:n0:all:cache:e0 | 749 ±1% | 731 ±1% | 638 ±2% | 713 ±1% |
| arith:DOUBLE:d4:s100:n0:all:cache:e0 | 2,873 ±1% | 1,303 ±1% | 1,154 ±7%* | 1,313 ±1% |
| arith:DOUBLE:d16:s100:n0:all:cache:e0 | 11,324 ±1% | 5,733 ±1% | 2,915 ±1% | 5,718 ±1% |
| arith:DEC64:d1:s100:n0:all:cache:e0 | 1,281 ±0% | 1,206 ±1% | 814 ±4% | 1,206 ±1% |
| arith:DEC64:d4:s100:n0:all:cache:e0 | 7,498 ±1% | 5,323 ±1% | — | 5,409 ±2% |
| arith:DEC64:d16:s100:n0:all:cache:e0 | 37,299 ±8%* | 30,656 ±2% | — | 30,708 ±2% |
| arith:DEC128:d1:s100:n0:all:cache:e0 | 2,531 ±1% | 2,526 ±1% | — | 2,526 ±1% |
| arith:DEC128:d4:s100:n0:all:cache:e0 | 10,334 ±1% | 7,921 ±1% | — | 7,956 ±1% |
| arith:DEC128:d16:s100:n0:all:cache:e0 | 41,791 ±2% | 105,805 ±1% | — | 105,335 ±2% |
| arith:TIMESTAMP:d1:s100:n0:all:cache:e0 | 1,278 ±1% | 1,205 ±1% | 807 ±5% | 1,203 ±1% |
| arith:TIMESTAMP:d4:s100:n0:all:cache:e0 | 10,724 ±83%* | 4,835 ±11%* | 1,525 ±4% | 4,585 ±1% |
| arith:TIMESTAMP:d16:s100:n0:all:cache:e0 | 21,086 ±4% | 13,889 ±1% | 4,593 ±1% | 13,859 ±1% |
| filter:INT64:d4:s0.1:n0:all:cache:e0 | 5,349 ±1% | 3,588 ±0% | — | 3,459 ±1% |
| filter:INT64:d4:s1:n0:all:cache:e0 | 5,244 ±4% | 3,812 ±1% | — | 3,765 ±1% |
| filter:INT64:d4:s10:n0:all:cache:e0 | 5,451 ±1% | 3,618 ±1% | — | 3,705 ±2% |
| filter:INT64:d4:s50:n0:all:cache:e0 | 6,617 ±1% | 4,008 ±1% | — | 3,999 ±1% |
| filter:INT64:d4:s100:n0:all:cache:e0 | 5,479 ±2% | 3,804 ±1% | — | 3,799 ±1% |
| filter:DOUBLE:d4:s10:n0:all:cache:e0 | 3,709 ±1% | 1,869 ±3% | 1,324 ±1% | 1,811 ±2% |
| filter:DEC64:d4:s10:n0:all:cache:e0 | 8,221 ±1% | 5,791 ±5%* | — | 5,708 ±1% |
| filter:TIMESTAMP:d4:s10:n0:all:cache:e0 | 5,386 ±1% | 3,496 ±0% | 2,000 ±2% | 3,510 ±1% |
| arith:INT64:d4:s100:n50:all:cache:e0 | 19,411 ±1% | 8,580 ±1% | — | 10,338 ±1% |
| filter:INT64:d4:s10:n50:all:cache:e0 | 21,050 ±1% | 6,428 ±1% | — | 8,529 ±1% |
| arith:INT64:d4:s100:n0:all:mem:e0 | 10,076 ±1% | 6,446 ±1% | — | 6,475 ±2% |
| arith:DOUBLE:d4:s100:n0:all:mem:e0 | 8,030 ±1% | 5,593 ±2% | 5,527 ±1% | 5,598 ±1% |
| filter:INT64:d4:s10:n0:all:mem:e0 | 12,612 ±1% | 7,885 ±1% | — | 7,932 ±1% |
| conj:INT64:d1:s10:n0:all:cache:e0 | 506 ±1% | 566 ±1% | 668 ±1% | 577 ±2% |
| conj:INT64:d2:s10:n0:all:cache:e0 | 1,592 ±1% | 1,525 ±3% | 1,065 ±1% | 1,434 ±1% |
| conj:INT64:d3:s10:n0:all:cache:e0 | 2,352 ±16%* | 1,926 ±3% | 1,229 ±1% | 2,235 ±1% |
| conj:INT64:d4:s10:n0:all:cache:e0 | 3,992 ±6%* | 2,392 ±1% | 1,464 ±5% | 2,037 ±2% |
| conj:INT64:d5:s10:n0:all:cache:e0 | 4,453 ±3% | 2,991 ±1% | 1,648 ±2% | 2,541 ±1% |
| conj:INT64:d6:s10:n0:all:cache:e0 | 5,053 ±2% | 3,453 ±2% | 1,806 ±1% | 3,466 ±4% |
| conj:DOUBLE:d4:s10:n0:all:cache:e0 | 4,023 ±3% | 2,805 ±1% | 1,513 ±7%* | 2,752 ±2% |
| case:INT64:d2:s100:n0:all:cache:e0 | 8,987 ±6%* | 2,554 ±12%* | — | 2,533 ±1% |
| case:INT64:d3:s100:n0:all:cache:e0 | 10,827 ±1% | 4,189 ±3% | — | 4,034 ±1% |
| case:INT64:d4:s100:n0:all:cache:e0 | 12,250 ±3% | 3,673 ±9%* | — | 3,454 ±1% |
| case:INT64:d5:s100:n0:all:cache:e0 | 13,938 ±2% | 4,036 ±2% | — | 3,641 ±1% |
| case:DEC64:d3:s100:n0:all:cache:e0 | 10,727 ±2% | 4,208 ±1% | — | 4,220 ±1% |
| classA:DEC64:d0:s1:n0:all:cache:e0 | 2,282 ±1% | 2,474 ±1% | — | 2,471 ±1% |
| classA:DEC64:d0:s10:n0:all:cache:e0 | 2,740 ±1% | 2,502 ±1% | — | 2,508 ±1% |
| classA:DEC64:d0:s10:n0:all:mem:e0 | 14,064 ±1% | 11,833 ±1% | — | 11,436 ±3% |
| classB:DEC64:d0:s100:n0:all:cache:e0 | 4,723 ±3% | 3,354 ±1% | — | 3,676 ±1% |
| classB:DEC64:d0:s100:n0:all:mem:e0 | 20,213 ±1% | 17,828 ±1% | — | 18,568 ±1% |
| csr:DEC64:d0:s10:n0:all:cache:e0 | 138,145 ±1% | 86,390 ±9%* | — | — |
| csr:DEC64:d0:s10:n0:all:mem:e0 | 532,871 ±3% | 412,373 ±2% | — | — |
| csr:DEC64:d0:s10:n0:idx:mem:e0 | 237,657 ±15%* | 169,994 ±4% | — | — |
| probe:DEC64:d0:s100:n0:all:cache:e0 | 10,834 ±2% | 8,547 ±1% | — | — |
| probe:DEC64:d0:s100:n0:all:mem:e0 | 77,901 ±4% | 90,684 ±2% | — | — |
| arith:INT64:d4:s100:n0:all:cache:e1 | 1,837 ±1% | 4,831 ±2% | — | 4,831 ±1% |
| arith:INT64:d4:s100:n0:all:cache:e10 | 1,806 ±1% | 4,573 ±2% | — | 4,593 ±2% |
| filter:INT64:d4:s10:n0:all:cache:e1 | 1,841 ±1% | 4,722 ±1% | — | 4,555 ±2% |
| filter:INT64:d4:s10:n0:all:cache:e10 | 1,843 ±2% | 4,405 ±1% | — | 4,715 ±1% |

### 104 — spike adaptivity sweeps, ns per batch (2026-11-02)
Scope: as the grid; 40 sweep cells; `mix` cells cycle ALL and BITMASK 1/10/50 % per batch; Adaptive = variant 6 (vector blocks from 25 % selected).

| Cell | Interpreter | Fused | Fused + Vector API | Adaptive |
|---|---|---|---|---|
| lin:INT64:d1:s100:n0:all:cache:e0 | 1,282 ±1% | 1,205 ±1% | 713 ±11%* | — |
| lin:INT64:d1:s100:n0:bits50:cache:e0 | 2,182 ±2% | 2,159 ±2% | 1,237 ±4% | — |
| lin:INT64:d1:s100:n0:bits10:cache:e0 | 543 ±6%* | 519 ±1% | 772 ±1% | — |
| lin:INT64:d1:s100:n0:bits1:cache:e0 | 112 ±2% | 103 ±1% | 281 ±1% | — |
| lin:INT64:d1:s100:n0:idx50:cache:e0 | 1,594 ±27%* | 1,365 ±1% | — | — |
| lin:INT64:d1:s100:n0:idx10:cache:e0 | 417 ±1% | 312 ±2% | — | — |
| lin:INT64:d1:s100:n0:idx1:cache:e0 | 80 ±5% | 61 ±1% | — | — |
| lin:INT64:d4:s100:n0:all:cache:e0 | 5,192 ±4% | 4,353 ±3% | 1,460 ±5% | — |
| lin:INT64:d4:s100:n0:bits50:cache:e0 | 8,203 ±1% | 4,237 ±1% | 2,493 ±1% | — |
| lin:INT64:d4:s100:n0:bits10:cache:e0 | 2,267 ±2% | 1,255 ±1% | 1,742 ±2% | — |
| lin:INT64:d4:s100:n0:bits1:cache:e0 | 503 ±30%* | 311 ±1% | 492 ±1% | — |
| lin:INT64:d4:s100:n0:idx50:cache:e0 | 6,714 ±1% | 3,981 ±1% | — | — |
| lin:INT64:d4:s100:n0:idx10:cache:e0 | 2,191 ±39%* | 1,096 ±1% | — | — |
| lin:INT64:d4:s100:n0:idx1:cache:e0 | 273 ±3% | 149 ±1% | — | — |
| lin:INT64:d8:s100:n0:all:cache:e0 | 10,896 ±1% | 7,405 ±1% | 2,488 ±2% | — |
| lin:INT64:d8:s100:n0:bits50:cache:e0 | 17,573 ±5%* | 7,394 ±1% | 2,534 ±4% | — |
| lin:INT64:d8:s100:n0:bits10:cache:e0 | 4,402 ±6%* | 1,953 ±2% | 2,505 ±2% | — |
| lin:INT64:d8:s100:n0:bits1:cache:e0 | 855 ±1% | 464 ±1% | 635 ±3% | — |
| lin:INT64:d8:s100:n0:idx50:cache:e0 | 16,844 ±27%* | 7,039 ±1% | — | — |
| lin:INT64:d8:s100:n0:idx10:cache:e0 | 4,369 ±2% | 1,724 ±1% | — | — |
| lin:INT64:d8:s100:n0:idx1:cache:e0 | 588 ±2% | 248 ±1% | — | — |
| linf:INT64:d4:s10:n0:all:cache:e0 | 5,353 ±1% | 3,476 ±1% | 1,978 ±1% | — |
| linf:INT64:d4:s10:n0:bits50:cache:e0 | 10,541 ±1% | 3,902 ±1% | 2,392 ±4% | — |
| linf:INT64:d4:s10:n0:bits10:cache:e0 | 2,967 ±1% | 982 ±1% | 1,630 ±1% | — |
| linf:INT64:d4:s10:n0:bits1:cache:e0 | 572 ±0% | 227 ±1% | 332 ±1% | — |
| linf:INT64:d4:s10:n0:idx10:cache:e0 | 1,847 ±3% | 880 ±1% | — | — |
| arith:DOUBLE:d1:s100:n0:all:cache:e0 | 730 ±1% | 717 ±2% | 648 ±3% | — |
| arith:DOUBLE:d1:s100:n10:all:cache:e0 | 5,634 ±1% | 5,634 ±1% | 1,068 ±6%* | — |
| arith:DOUBLE:d1:s100:n50:all:cache:e0 | 5,163 ±1% | 5,160 ±1% | 1,028 ±4% | — |
| arith:DOUBLE:d4:s100:n0:all:cache:e0 | 2,893 ±1% | 1,301 ±1% | 1,143 ±9%* | — |
| arith:DOUBLE:d4:s100:n10:all:cache:e0 | 20,936 ±3% | 10,089 ±1% | 1,635 ±2% | — |
| arith:DOUBLE:d4:s100:n50:all:cache:e0 | 18,748 ±1% | 8,731 ±1% | 1,717 ±4% | — |
| lin:INT64:d1:s100:n0:all:mem:e0 | 3,526 ±0% | 3,553 ±1% | 3,269 ±1% | — |
| lin:INT64:d4:s100:n0:all:mem:e0 | 16,469 ±49%* | 7,140 ±1% | 6,513 ±1% | — |
| lin:INT64:d16:s100:n0:all:mem:e0 | 42,521 ±3% | 22,684 ±1% | 21,685 ±1% | — |
| lin:INT64:d16:s100:n0:all:cache:e0 | 20,786 ±1% | 13,803 ±1% | 5,181 ±2% | — |
| lin:INT64:d2:s100:n0:mix:cache:e0 | 2,039 ±1% | 1,525 ±2% | 1,155 ±1% | 1,035 ±3% |
| lin:INT64:d8:s100:n0:mix:cache:e0 | 8,517 ±2% | 4,336 ±3% | 2,916 ±3% | 2,782 ±4% |
| arith:DOUBLE:d4:s100:n0:mix:cache:e0 | 2,875 ±1% | 1,180 ±1% | 1,209 ±3% | 1,098 ±1% |
| linf:INT64:d4:s10:n0:mix:cache:e0 | 4,811 ±2% | 2,123 ±1% | 1,810 ±2% | 1,717 ±1% |

Summary lines (copied): K7 over 40 sweep cells: geo-mean ns/batch fixed INTERPRETER 2,895, FUSED 1,710, FUSED_VECTOR 1,291; per-cell best 1,178; per-cell best beats best fixed by ≥1.2× on 8 of 40 cells (20%); fitted rule best t = 25 %, keeps 99%. K7 third condition: lin:INT64:d8 mix adaptive 2,782 ns against 1,860 for the better pure form per density measured alone (+50%); linf:INT64:d4 mix adaptive 1,717 against 1,395 (+23%). K6 (CALL/INLINE): arith:INT64:d4 INTERP 0.947, FUSED 0.978; arith:INT64:d8 INTERP 0.955, FUSED 0.961; arith:DEC64:d4 INTERP 0.958, FUSED 1.051; arith:DEC64:d8 INTERP 0.976, FUSED 0.997; arith:TIMESTAMP:d4 INTERP 0.960, FUSED 1.074; filter:DEC64:d4 INTERP 0.966, FUSED 1.001. K5 generate+compile warm JVM (µs, noisy): filter:INT64:d4 FUSED 6,385, FUSED_CLASSFILE 334; filter:DOUBLE:d4 FUSED 5,129, FUSED_VECTOR 7,275, FUSED_CLASSFILE 222; arith:INT64:d16 FUSED 16,803, FUSED_CLASSFILE 807; arith:TIMESTAMP:d8 FUSED 10,583, FUSED_VECTOR 14,685, FUSED_CLASSFILE 494; classA:DEC64:d0 FUSED 4,891, FUSED_CLASSFILE 253. Class unloading (2 000 stages): FUSED metaspace after 5.6 MB, 3,453 µs per class; FUSED_CLASSFILE 2.2 MB, 486 µs per class. `-XX:-UseSuperWord` (off vs on): arith:INT64:d1 INTERP 1,274 vs 2,477; arith:TIMESTAMP:d4 INTERP 5,174 vs 10,724; filter:INT64:d4 INTERP 6,505 vs 5,451.

### 104 — cold path (2026-11-02)
Scope: same instance, a fresh JVM per run, median of 5, query thread and JIT on cores 1 and 2, interpreter pre-warmed with 30 000 batches, break-even over 50 000 batches (−1 = not repaid).

| Cell | Backend | Generate + compile ms | First batch µs | C2 at batch | Mean µs/batch before C2 | Steady ns/batch | Warm interpreter ns/batch | Break-even batches (5 runs) |
|---|---|---|---|---|---|---|---|---|
| arith:INT64:d16:s100:n0:all:cache:e0 | FUSED | 95.3 | 1,070 | 405 | 215.0 | 14,387 | 20,300 | 32889, 34195, 37446, 38462, 38838 |
| arith:INT64:d16:s100:n0:all:cache:e0 | FUSED_CLASSFILE | 19.2 | 2,577 | 415 | 215.1 | 14,293 | 20,187 | 22645, 24068, 24655, 25125, 29016 |
| arith:TIMESTAMP:d8:s100:n0:all:cache:e0 | FUSED | 56.5 | 691 | 392 | 125.9 | 7,563 | 12,145 | -1, -1, 26142, 29329, 30033 |
| arith:TIMESTAMP:d8:s100:n0:all:cache:e0 | FUSED_CLASSFILE | 10.6 | 643 | 400 | 123.2 | 7,145 | 10,159 | 17746, 25709, 33271, 34199, 45784 |
| arith:TIMESTAMP:d8:s100:n0:all:cache:e0 | FUSED_VECTOR | 107.1 | 42,633 | 346 | 1,007.9 | 2,564 | 12,666 | -1, -1, -1, -1, 46267 |
| classA:DEC64:d0:s10:n0:all:cache:e0 | FUSED | 25.6 | 166 | 466 | 36.0 | 2,746 | 3,841 | -1, -1, 40653, 45106, 48465 |
| classA:DEC64:d0:s10:n0:all:cache:e0 | FUSED_CLASSFILE | 9.6 | 153 | 478 | 29.4 | 2,723 | 3,846 | 23406, 31962, 33121, 36672, 41208 |
| filter:DOUBLE:d4:s10:n0:all:cache:e0 | FUSED | 20.2 | 258 | 508 | 43.1 | 1,797 | 4,020 | 29386, 31552, 33105, 36213, 36872 |
| filter:DOUBLE:d4:s10:n0:all:cache:e0 | FUSED_CLASSFILE | 9.9 | 242 | 536 | 41.8 | 1,709 | 3,998 | 20692, 21892, 23460, 24531, 27588 |
| filter:DOUBLE:d4:s10:n0:all:cache:e0 | FUSED_VECTOR | 58.7 | 24,242 | 584 | 361.4 | 1,375 | 3,939 | -1, -1, -1, -1, -1 |
| filter:INT64:d4:s10:n0:all:cache:e0 | FUSED | 24.8 | 353 | 357 | 67.8 | 3,502 | 6,018 | 24211, 28762, 29760, 31807, 33671 |
| filter:INT64:d4:s10:n0:all:cache:e0 | FUSED_CLASSFILE | 7.3 | 350 | 364 | 75.1 | 3,990 | 5,827 | 30319, 33422, 35716, 37806, 38557 |

### 104 — tiering replay, total ms for L batches, interpret N then compile (2026-11-02)
Scope: offline replay from the cold-path runs above (median run); trimmed to columns N=0, N=256, N=10000 (the full table with N=16/64/1000 is at design lines 806–867).

| Cell (backend) | L | interpret only | N=0 | N=256 | N=10000 | best |
|---|---|---|---|---|---|---|
| arith:INT64:d16 (FUSED) | 1,000 | 20.05 | 226.91 | 228.33 | 20.05 | never |
| arith:INT64:d16 (FUSED) | 10,000 | 200.54 | 358.82 | 360.30 | 200.54 | never |
| arith:INT64:d16 (FUSED) | 50,000 | 1,002.70 | 925.23 | 926.85 | 987.26 | N=0 |
| arith:INT64:d16 (FUSED_CLASSFILE) | 50,000 | 1,009.35 | 859.66 | 861.19 | 918.74 | N=0 |
| arith:TIMESTAMP:d8 (FUSED) | 10,000 | 121.45 | 215.93 | 217.18 | 121.45 | never |
| arith:TIMESTAMP:d8 (FUSED) | 50,000 | 607.25 | 513.81 | 515.02 | 560.60 | N=0 |
| arith:TIMESTAMP:d8 (FUSED_CLASSFILE) | 50,000 | 507.20 | 460.64 | 461.29 | 488.21 | N=0 |
| classA:DEC64:d0 (FUSED) | 50,000 | 188.55 | 186.73 | 187.01 | 197.08 | N=0 |
| classA:DEC64:d0 (FUSED_CLASSFILE) | 50,000 | 193.10 | 175.13 | 175.45 | 186.71 | N=0 |
| filter:DOUBLE:d4 (FUSED) | 50,000 | 201.25 | 170.78 | 171.33 | 188.83 | N=0 |
| filter:DOUBLE:d4 (FUSED_CLASSFILE) | 50,000 | 193.70 | 141.55 | 142.09 | 163.00 | N=0 |
| filter:INT64:d4 (FUSED) | 50,000 | 300.90 | 254.08 | 254.70 | 277.54 | N=0 |
| filter:INT64:d4 (FUSED_CLASSFILE) | 50,000 | 291.35 | 267.70 | 268.17 | 284.51 | N=0 |

(For every cell, L ≤ 10,000 has best = "never". Note: the rows of this table are also a subset of the original.)

### 104.5 — AWS gate, trees A/B/C (2026-11-03)
Scope: change 104 c7i.4xlarge (16 vCPU), Ubuntu 26.04, Temurin 25.0.4.1, `LdbcExecutionBenchmark` full preset (3 forks × 10 × 2 s, -prof gc), 1 thread on CPU 1, LDBC SF0.1, interpreted; pass 1 A→B→C, pass 2 C→B→A; six calibrations within 0.2 %; stable. A = d692c4b (before 104.3), B = db79dcb (104.3), C = 104.5 working tree. µs per execution ± 99.9 % error; `*` = larger than both errors.

| Query | A pass 1 / pass 2 | B pass 1 / pass 2 | C pass 1 / pass 2 | A → B (1 / 2) | B → C (1 / 2) |
|---|---|---|---|---|---|
| q01 | 1,600 ±8.6 % / 1,609 ±9.8 % | 1,590 ±8.6 % / 1,602 ±8.8 % | 1,387 ±9.3 % / 1,426 ±10.8 % | −0.7 % / −0.5 % | −12.7 %* / −11.0 %* |
| q03 | 293 ±0.7 % / 299 ±0.9 % | 300 ±0.5 % / 300 ±0.7 % | 196 ±0.7 % / 199 ±0.4 % | +2.2 %* / +0.2 % | −34.5 %* / −33.5 %* |
| q08 | 2,485 ±5.5 % / 2,515 ±4.0 % | 2,418 ±5.0 % / 2,420 ±5.9 % | 1,059 ±9.8 % / 1,056 ±8.8 % | −2.7 % / −3.8 % | −56.2 %* / −56.4 %* |
| q09 | 1,635 ±12.7 % / 1,626 ±12.3 % | 1,634 ±10.9 % / 1,589 ±10.3 % | 1,021 ±10.9 % / 1,006 ±10.8 % | −0.1 % / −2.2 % | −37.5 %* / −36.7 %* |
| q17 | 14,117 ±5.7 % / 14,225 ±5.8 % | 14,063 ±6.3 % / 13,979 ±5.9 % | 13,737 ±7.0 % / 13,639 ±7.4 % | −0.4 % / −1.7 % | −2.3 % / −2.4 % |
| q20 | 17,018 ±5.2 % / 16,868 ±4.3 % | 17,000 ±5.0 % / 16,695 ±3.7 % | 17,054 ±4.4 % / 16,738 ±3.7 % | −0.1 % / −1.0 % | +0.3 % / +0.3 % |
| q26 | 1,466 ±8.4 % / 1,435 ±7.2 % | 1,361 ±7.6 % / 1,351 ±7.2 % | 1,210 ±7.1 % / 1,228 ±8.3 % | −7.2 % / −5.9 % | −11.1 %* / −9.1 %* |

Copied extras: arena closes per execution B → C (handshake log, 1 000 runs, 1 thread): q01 70 → 50, q03 32 → 20, q08 220 → 78, q09 138 → 76, q17 165 → 121, q20 35 → 28, q26 57 → 44; mean handshake 2.9–6.7 µs. Arena micro-benchmark on this CPU: `sharedArenaOpenClose` 7.2 µs ±0.02, `ownerAllocateFree` 7.7 µs, Arrow allocate and free 0.22 µs, zero fill of 1 MiB 24 µs. Four workers (full, CPUs 1–4), A → C: q01 3,777 → 2,834, q03 714 → 464, q08 6,863 → 3,171, q09 4,988 → 3,151, q17 18,107 → 16,860, q20 7,508 → 7,083, q26 3,001 → 2,300 (errors 0.5–2.5 %). All 30 LDBC queries (bench runner, 2 forks × 10 runs, noisy): C/A 0.673 geomean by fastest run; gap to native 13.8× → 9.3×.

### 104.6 — short-query wall-time attribution (2026-11-03)
Scope: c7i.4xlarge (Xeon 8488C), kernel 7.0.0-1016-aws, JDK 25.0.4.1+1, bench jar interpreted, LDBC SF0.1, 1 fork per query and setting, warm-up 10–30 s, 1 000 measured runs, recorded with ladybug4j.jfc plus the handshake log, and again unrecorded; calibration 1 stable (4 377 ns, 0.16 %); times in µs, shares of median query-event wall.

| Setting / query | Unrecorded bench | Recorded bench | Recorded / unrecorded | 104.5 JMH | Query wall | Caller CPU | Result wait | Join wait | Rest | Root production end | Last join worker's work | Handshakes | Arena closes |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 1-worker/q01 | 1,352 | 1,484 | 1.10 | 1387 | 1,437 | 3% | 80% | 17% | -0% | 24% | 15% | 11% | 50 |
| 1-worker/q03 | 194 | 220 | 1.13 | 196 | 210 | 3% | 95% | 0% | -0% | 86% | 0% | 26% | 20 |
| 1-worker/q08 | 1,074 | 1,278 | 1.19 | 1059 | 1,206 | 12% | 35% | 54% | -1% | 31% | 46% | 22% | 78 |
| 1-worker/q09 | 989 | 1,142 | 1.16 | 1021 | 1,099 | 3% | 63% | 34% | -0% | 50% | 30% | 22% | 76 |
| 1-worker-4-idle/q01 | 1,987 | 2,051 | 1.03 | - | 2,029 | 1% | 78% | 20% | -0% | 38% | 18% | 13% | 50 |
| 1-worker-4-idle/q03 | 482 | 483 | 1.00 | - | 468 | 2% | 98% | 0% | -0% | 91% | 0% | 21% | 20 |
| 1-worker-4-idle/q08 | 2,418 | 2,708 | 1.12 | - | 2,414 | 12% | 31% | 59% | -3% | 32% | 44% | 19% | 78 |
| 1-worker-4-idle/q09 | 1,867 | 1,937 | 1.04 | - | 1,915 | 2% | 71% | 28% | -0% | 64% | 26% | 19% | 76 |
| 4-workers/q01 | 2,738 | 3,088 | 1.13 | 2834 | 3,047 | 2% | 75% | 24% | -0% | 55% | 22% | 29% | 158 |
| 4-workers/q03 | 609 | 576 | 0.95 | 464 | 484 | 6% | 96% | 0% | -0% | 89% | 0% | 19% | 20 |
| 4-workers/q08 | 3,192 | 3,619 | 1.13 | 3171 | 3,545 | 6% | 26% | 69% | -1% | 23% | 65% | 28% | 177 |
| 4-workers/q09 | 3,115 | 3,455 | 1.11 | 3151 | 3,413 | 2% | 68% | 31% | -0% | 56% | 29% | 27% | 175 |
| 4-workers-1-cpu/q01 | 3,500 | 3,755 | 1.07 | - | 3,695 | 2% | 76% | 19% | -0% | 44% | 18% | 27% | 155 |
| 4-workers-1-cpu/q03 | 210 | 240 | 1.14 | - | 229 | 3% | 86% | 0% | 13% | 85% | 0% | 35% | 20 |
| 4-workers-1-cpu/q08 | 3,079 | 3,326 | 1.08 | - | 3,279 | 5% | 18% | 75% | -0% | 14% | 68% | 25% | 173 |
| 4-workers-1-cpu/q09 | 3,027 | 3,244 | 1.07 | - | 3,187 | 2% | 66% | 28% | -0% | 56% | 26% | 25% | 175 |

### 104.7 — sessions (2026-11-03)
Scope: two c7i.4xlarge (Xeon 8488C), Ubuntu 26.04.1, JDK 25.0.4.1+1, VM exposes nominal 2.4 GHz only; controller on core 0; "wide" = cores 1–7.

| Session | Instance | Phases | Calibration JMH median (spread) | Native median | Verdict |
|---|---|---|---|---|---|
| 1047a | A | 0, 2, 13 (4.9 h, no tier cut), 15 | 4,631 ns (0.4 %) -> 4,556 ns (0.8 %), -1.6 % | 303.2 -> 299.5 ms | stable |
| 1047b | B | 0, 2, 14 (1.6 h), 15, 16 (0.5 h), 17 | 4,472 -> 5,026 -> 5,032 ns (<= 0.1 %), +12.4 %, +12.5 % | 293.1 -> 330.9 -> 331.6 ms | not stable |

### 104.7 — scale map (2026-11-03)
Scope: session 1047a (stable), 1 fork, ≥10 s warm-up, 30 runs, interpreted (eager column separate), native v0.22.1 at the same thread counts; geomeans; LDBC cells mostly noisy (median spread 26 % at SF0.1, 35 % at SF1); LSQB and temporal mostly facts.

| Dataset | Queries | Gap at 1 | Gap at 7 | Ladybug4j speedup at 7 | Native speedup at 7 | Eager / interpreted at 1 and 7 |
|---|---|---|---|---|---|---|
| LDBC SF0.1 | 30 | 8.7 | 3.3 | 0.30 | 0.11 | 0.87, 0.86 |
| LDBC SF1 | 30 | 7.3 | 3.7 | 0.41 | 0.21 | 1.03, 0.91 |
| LSQB SF1 (q2, q4) | 2 | 10.8 | 13.1 | 4.31 | 5.23 | 1.04, 1.02 |
| Temporal medium | 2 | 3.5 | 3.2 | 3.35 | 3.12 | 1.02, 1.00 |
| Temporal large | 2 | 3.4 | 3.0 | 4.50 | 3.95 | not run |

Copied: LSQB at 1 thread: q2 3.80 s vs 1.57 s native (2.4x), q4 4.34 s vs 89.8 ms (48x), q1 224 s vs 165 ms (1,361x; 250 s at 7 workers); q3 fails at the per-query memory limit (native 3.9 s).

### 104.7 — attribution at scale (2026-11-03)
Scope: session 1047a, 1 worker, 1 000 runs (LDBC), 30 runs (LSQB); shares of query-event wall.

| Dataset, 1 worker | Wall | Caller CPU | Result wait | Join wait | Rest | Root production end | Handshakes |
|---|---|---|---|---|---|---|---|
| SF0.1 q03 | 0.21 ms | 3 % | 94 % | 0 % | 12 % | 86 % | 26 % |
| SF1 q03 | 0.82 ms | 9 % | 92 % | 0 % | -0 % | 54 % | 24 % |
| SF1 q08 | 1.71 ms | 8 % | 26 % | 66 % | -1 % | 22 % | 17 % |
| LSQB q2 | 3.91 s | 1 % | 0 % | 99 % | -0 % | 0 % | 0 % |
| LSQB q4 | 4.63 s | 0 % | 0 % | 100 % | -0 % | 0 % | 0 % |

### 104.7 — server view, executions/s (2026-11-03)
Scope: session 1047b (not stable, noisy), interpreted, 30 s warm-up, 60 s measure, engines back to back per cell; Ladybug4j / native; interactive = 30 LDBC on SF1, analytic = LSQB q2+q4 on LSQB SF1.

| Mix | Policy | 1 client | 4 clients | 8 clients | 16 clients |
|---|---|---|---|---|---|
| interactive | pool 1 (phase 14) | 12.8 / 77.4 | 12.7 / 74.3 | 12.7 / 75.8 | 12.9 / 77.5 |
| interactive | pool 7, all 7 per query (14) | 31.3 / 149.3 | 49.8 / 361.6 | 49.2 / 393.9 | 49.4 / 396.6 |
| interactive | pool 7, 1 per query (16) | 10.8 / 68.4 | 37.1 / 272.1 | 61.5 / 459.3 | 62.3 / 457.7 |
| analytic | pool 7, all 7 per query (14) | 0.9 / 5.7 | 1.2 / 6.7 | 1.1 / 6.5 | 0.9 / 6.2 |
| analytic | pool 7, 1 per query (16) | 0.2 / 1.1 | 0.6 / 4.1 | 1.1 / 7.0 | 1.0 / 6.8 |

### 105 — Vector API removal, GeneratedFilterBenchmark (2026-11-04)
Scope: laptop i5-1335U, Temurin JDK 25, JMH smoke (1 fork, 2×1 s warm-up, 3×1 s), GC profiler; before = Vector API blocks plus dense/sparse choice, after = one plain-Java loop; µs per 2 048-row batch; laptop smoke.

| filter | selection | before scalar | before dense | before sparse | after scalar | after generated |
|---|---|---:|---:|---:|---:|---:|
| contains-and-length | ALL | 297.31 | 165.22 | 216.47 | 129.73 | 130.16 |
| contains-and-length | BITMASK-10 | 14.65 | 12.54 | 10.86 | 11.08 | 9.03 |
| contains-and-length | BITMASK-25 | 32.89 | 36.96 | 29.41 | 26.33 | 22.02 |
| contains-and-length | BITMASK-50 | 136.97 | 47.08 | 67.54 | 52.82 | 48.91 |
| date | ALL | 16.27 | 3.31 | 2.37 | 11.80 | 3.72 |
| date | BITMASK-10 | 2.42 | 1.80 | 1.27 | 1.64 | 0.85 |
| date | BITMASK-25 | 25.48 | 2.92 | 1.98 | 3.52 | 1.61 |
| date | BITMASK-50 | 8.33 | 4.57 | 3.15 | 6.38 | 2.76 |

(Not included: 106's smoke no-regression table, whose error bars exceed the means; 104.5's laptop owner census, which holds counts only; the 104.6 laptop smoke. 107 and 118.1 have no recorded measurement tables: 107's measurement moved to change 127, and 118.1's task 4.2 smoke result was not written into the design.)

## Part 2

None in this subset. These changes made no performance claim and had no benchmark gate. The only numbers are allocation-test figures and one JFR attribution, quoted in prose:
- 114 I14: about 36 KB per extra batch (lower bound 0) and 42 KB (lower bound 1) of documented view-shell constants, for 25 operators and 9 path evaluators. Laptop, allocation test.
- 114 I15: `commitUtf8` took 56% of worker CPU, about 3 s per run, on a 70,000-path query (JFR, laptop). Fixed by 132.1.

### 124.1 — night checkpoint summary (2026-11-11/12)
Scope: 2x AWS c7i.4xlarge (Xeon Platinum 8488C, 8c x 2t, 32 GiB), us-east-1f; JDK 25; tree HEAD `cd1d7f5` + uncommitted kit; native v0.22.1; warm medians, 1-3 forks (3 at 1-worker HEAD LDBC); controller on core 0, wide = cores 1-7; default idle states. Noise: **noisy** (A drifted +9.7 %, B +99.5 % mid-session). Same-cell interleaved comparisons only hold.

Gap to native (geomean):

| Workload | Gap |
|---|---|
| LDBC SF0.1, 1 / 4 / 7 workers | 8.8 / 3.9 / 3.1 |
| LDBC SF1, 1 worker | 6.9-8.7 (drift-bounded) |
| LDBC SF1, 4 / 7 workers | 3.8 / 4.0 |
| LSQB q2+q4, 1 worker | 12.0 |
| LSQB long queries (q1, q5-q9), 1 / 7 workers | 45 / 47 |
| temporal `medium`, 1 worker, 8 runnable queries | 2.5 |

Typed experiment, gap to native:

| Scale | Interpreted | Eager |
|---|---|---|
| `types-small` | 3.0 | 2.1 |
| `types-medium` | 2.6 | 1.8 |

Gap by shape at `types-small`: count-distinct 0.72; expression 2.3; scan and group 2.6; top-k 3.6; aggregates 4.0; filters 4.4; extend with an edge filter 9.5.

Regression across trees (interleaved, two rounds on A; B0 = `2544e2e`):

| Comparison | Result |
|---|---|
| HEAD vs B0 at SF0.1, 1 worker | 1.052 and 1.078 |
| HEAD vs B0 at SF0.1, 4 workers | 1.022 and 1.008 |
| HEAD vs B0 at SF1, 1 worker | 0.912 (B) |

Code generation, eager / interpreted:

| Measurement | Result |
|---|---|
| Runner cells, SF0.1 | 0.97 (1 worker), 0.86 (4 workers) |
| JMH per execution | 0.83 (SF0.1, 1 worker), 0.85 (SF0.1, 4 workers), 0.79 (SF1) |
| Typed experiment, core shapes | 0.70 (`small`), 0.67 (`medium`) |

Tiered 0.94, adaptive 1.01-1.02 of interpreted. Cold start (open + prepare + first execution, SF0.1): native 114 ms, Ladybug4j 1,869 ms, with JDK AOT cache 1,139 ms. GC vs G1: Parallel 1.01, ZGC 1.08, G1 fixed 2 GB heap 1.05.

Load (executions per second):

| Mix and policy | Ladybug4j | Native |
|---|---|---|
| SF0.1 interactive, one worker per query, 8 clients | 442 | 4,802 |
| SF1 interactive, one worker per query, 8 clients | 61 | 487 |
| LSQB analytic, one worker per query, 8 clients | 1.1 | 7.1 |

Memory:

| Cell | Median heap per execution | Largest | Peak RSS |
|---|---|---|---|
| SF0.1 | 218 KB | | |
| SF1 | 428 KB | 1.9 GB (one query) | at most 442 MB |
| `types-medium` | 2.4 MB | 4.3 GB (one query) | at most 821 MB |

### 124.5 — join-order fix verification at workload scale (2026-11-12)
Scope: AWS c7i.4xlarge (`ec2-44-211-34-242`); JDK 25; LSQB SF1 and temporal `medium`; 4 workers; interpreted; one run each; `--query-memory-limit 4g`; native v0.22.1 via liblbug. Noise: single run (correctness + order-of-magnitude only).

| Query | Dataset | Result | Ladybug4j | Native | Native reserved / peak RSS |
|---|---|---|---|---|---|
| LSQB q3 | LSQB SF1 | equal checksum | 5.9 s, reserved 2.76 GB | ok | — |
| LSQB q6 | LSQB SF1 | equal checksum | 1.26 s, reserved 13 MB | ok | — |
| b02_fan_in_window_ctl | temporal `medium` | fails at 4 GiB in the `COUNT(DISTINCT)` aggregate | — | 57.5 s | 6.5 GB RSS |
| b02_fan_in_window_ctl, no limit | temporal `medium` | equal checksum | 78.4 s, reserved 14.8 GB | 57.5 s | 6.5 GB RSS |

Before: q3 and b02 failed at 4 GiB in a pattern build; q6 took 55.9 s at 1 worker (native 0.76 s).

### 124.6 — LSQB count-chain gap before the rewrites (2026-11-12, from 124.1)
Scope: AWS c7i.4xlarge, LSQB SF1, warm medians, 1 worker, checksums equal, native v0.22.1. Noise: session B (noisy drift, but gaps are orders of magnitude).

| Query | Native, 1 worker | Ladybug4j, 1 worker | Gap | Native operator |
|---|---|---|---|---|
| q1 | 0.171 s | 252.8 s | 1,477x | `COUNT_EXTEND_CHAIN` |
| q9 | 0.118 s | 99.4 s | 842x | `COUNT_ANTI_EDGE_CHAIN` |

After the change, counts equal native (q1 221,636,419; q9 1,596,153,418) on the laptop, 12 workers, correctness only; no timed AWS run in this change.

### 124.7 — distinct aggregate state, bytes per distinct entry (2026-11-12)
Scope: maintainer laptop, temporal `small` (seed 20261101), default options, interpreted; one run per shape; byte counters (not timings, so throttling irrelevant). Noise: deterministic counts.

| Bytes per distinct entry | `b02`, 1 worker | `b02`, 4 workers | INT64, 1 worker | INT64, 4 workers |
|---|---:|---:|---:|---:|
| Keys | 32.4 | 32.4 | 8.7 | 8.7 |
| Payload | 8.1 | 8.1 | 0 | 0 |
| Hash | 8.0 | 8.0 | 8.5 | 8.5 |
| Chain link (before / after) | 8.0 / 0 | 8.0 / 0 | 8.5 / 0 | 8.5 / 0 |
| Growth slack (before / after) | 56.5 / 0.3 | 57.5 / 1.8 | 25.8 / 0.3 | 26.1 / 0.8 |
| Allocator rounding (before / after) | 15.0 / 0.0 | 15.1 / 0.0 | 16.8 / 0.0 | 16.9 / 0.0 |
| **Resident total before** | 128.1 | 129.1 | 68.3 | 68.7 |
| **Resident total after** | 48.8 | 50.3 | 17.6 | 18.0 |
| Bound | 80 | 80 | 32 | 32 |
| Duplicates across runs and workers | 534 (0.01 %) | 458 (0.005 %) | 592,136 (6.3 %) | 588,762 (6.2 %) |

Verification on temporal `medium`: AWS c7i.4xlarge (instance B), 4 threads on 4 CPUs, interpreted, default memory options, `--forks 1 --runs 1`. Noise: single run.

| Fact | Before (124.5, unlimited run) | After | Native |
|---|---:|---:|---:|
| Result checksum | `e01d97a27c83767e` | `e01d97a27c83767e` | `e01d97a27c83767e` |
| `EXECUTION` pool high-water | 14.74 GB | 5.90 GB | — |
| Native bytes reserved | 14.85 GB | 6.00 GB | — |
| Peak RSS | 15.52 GB | 6.63 GB | 6.51 GB |
| `bytes_per_entry` of `distinct_state` | — | 48.7 | — |
| Distinct entries stored, duplicates | — | 98,311,471, 4,238 | — |

### 124.8 — execution region microbenchmark (2026-11-12)
Scope: maintainer laptop, 12 CPUs ~3.9 GHz, JDK 25, JMH `smoke` (1 fork, 2x1 s warm-up, 3x1 s, `-prof gc`), `ExecutionRegionBenchmark`. Noise: **laptop smoke** (only evidence for the chunk-size choice). One execution of 4 KiB buffers, each allocated, zeroed, written, read, closed:

| Buffers | Owner per buffer | Region, 64 KiB chunks | 256 KiB | 1 MiB |
|---|---|---|---|---|
| 20 | 150–171 µs, 9.4 KB | 10.0 µs | 10.6 µs | 10.1 µs |
| 80 | 608–734 µs, 37.8 KB | 17.0 µs | 16.3 µs | 15.4 µs |

Shared-arena open+close: parked threads 7.0 / 9.5 / 12.7 µs at 1 / 5 / 17 threads; running threads 7.6 µs, 16.8 µs, 3.3 ms ± 8.3 ms (17 threads, oversubscribed). Bookkeeping per buffer: owner 329 ns, 256 B; slice 4.4 ns, 40 B. Sum over 2,048 LE longs: 443.9 ns both.

### 124.8 — execution region AWS gate (2026-11-12/13)
Scope: one c7i.4xlarge-class (`ec2-44-222-197-165`, 16 vCPUs, Xeon 8488C, KVM, kernel 7.0-aws); JDK 25; base `30d5479` vs change interleaved per cell, first tree alternating; LDBC SF0.1/SF1, interpreted; 10-30 s warm-up, 30 runs or 60 s; 1-worker cells on 4 CPUs; native v0.22.1. Pass A: default idle states, calibrations stable (JMH 4,966 -> 4,835 ns). Pass B: C1E/C6 disabled, no calibration (interleaved pairs). Noise: stable (A); interleaved (B).

Pass A (default idle states):

| Cell | Geomean region/base | Faster beyond spread | Slower beyond spread |
|---|---|---|---|
| SF0.1, 1 worker (4 CPUs) | 0.993 | 8 | 8 |
| SF0.1, 4 workers | 0.846 | 11 | 10 |
| SF0.1, 7 workers | 1.064 | 2 | 10 |
| SF1, 1 worker (4 CPUs) | 1.016 | 6 | 1 |
| SF1, 4 workers | 0.846 | 9 | 5 |

Pass B (C1E and C6 disabled):

| Cell | Geomean region/base | Faster beyond spread | Slower beyond spread |
|---|---|---|---|
| SF0.1, 1 worker (4 CPUs) | 0.521 | 29 | 0 |
| SF0.1, 4 workers | 0.329 | 29 | 0 |
| SF0.1, 7 workers | 0.234 | 30 | 0 |
| SF1, 1 worker (4 CPUs) | 0.635 | 28 | 0 |
| SF1, 4 workers | 0.419 | 28 | 0 |

Pass A JMH `full`: 1 worker q03 -39 %, q09 -63 %, q17 -8.5 %, q20 -4.4 %, q01 +20 %, q08 +8.6 %, q26 +24.5 %; 4 workers q01 -61 %, q08 -71 %, q09 -60 %, q26 -62 %, q17 -15 %, q20 -15 %, q03 -4 %. Pass A load SF0.1 exec/s: 1 client 120 -> 131, 4 clients 160 -> 537, 16 clients 133 -> 543.
Pass B JMH `full`: 1 worker q01 -30.5 %, q03 -75.2 %, q08 -66.2 %, q09 -62.5 %, q17 -8.8 %, q20 -1.1 %, q26 -32.1 %; 4 workers q01 -65.5 %, q03 -74.7 %, q08 -78.0 %, q09 -72.6 %, q17 -21.2 %, q20 -23.9 %, q26 -66.2 %. Pass B load: 1 client 160 -> 405, 4 clients 178 -> 594, 16 clients 146 -> 577.

Gap to native, shallow idle states, SF0.1 geomean (native 1-worker cell on one CPU, gate 1-worker cells on four):

| Workers | Base tree | Change with the region |
|---|---|---|
| 1 | 8.4x | 4.4x |
| 4 | 7.7x | 2.5x |
| 7 | 9.9x | 2.3x |

### 124.9 — kernel loop contract AWS gate, typed small (2026-11-13)
Scope: one c7i.4xlarge-class (`ec2-100-54-94-167`, 16 vCPUs); JDK 25; base `5692753` vs change interleaved per cell; C1E/C6 disabled; calibration passed; `types-small`, 202 queries at 1 worker (on 4 CPUs), 92 core queries at 4 workers; interpreted and eager beside native v0.22.1; 1 fork per cell, 2-5 s warm-up, 10 runs. Noise: stable session, single fork (some 2-4.7x single-fork outliers judged JIT fork variance). LDBC (G3) not measured.

Change / base (geomean of warm medians):

| Cell | Interpreted | Eager | Slower beyond spread (int / eager) | Checksums |
|---|---|---|---|---|
| 1 worker, 202 queries | 0.642 (139 faster) | 0.905 (106 faster) | 8 / 16 | all equal |
| 4 workers, 92 core queries | 0.715 (28 faster) | 0.906 (3 faster) | 0 / 9 | all equal |

Gap to native by shape at 1 worker (base -> change):

| Shape | Interpreted | Eager |
|---|---|---|
| filter (67) | 4.05 -> 1.50 | 2.23 -> 1.94 |
| expr (19) | 2.21 -> 1.08 | 0.72 -> 0.70 |
| scan (27) | 2.22 -> 1.88 | 2.17 -> 1.73 |
| topk (22) | 3.56 -> 3.19 | 3.56 -> 3.24 |
| agg (19) | 3.95 -> 3.84 | 3.92 -> 3.88 |
| group (20) | 2.47 -> 2.44 | 2.46 -> 2.40 |
| extend (4) | 9.75 -> 9.51 | 8.95 -> 9.14 |
| distinct (19) | 0.62 -> 0.61 | 0.62 -> 0.61 |
| all (202) | 2.77 -> 1.78 | 2.03 -> 1.84 |

At 4 workers (core queries): filter 3.61 -> 2.14 interpreted and 2.36 -> 2.05 eager; expr 2.38 -> 1.24 and 0.81 -> 0.77; scan 2.51 -> 1.91 and 2.40 -> 1.90.

### 124.10 — tree ladder, LDBC geomean warm median ms, round 1 / round 2 (2026-11-14)
Scope: AWS c7i.4xlarge (16 vCPU, 30 GiB) instance A, JDK not stated in design, LDBC SF0.1/SF1, interpreted, 1 and 4 workers, trees interleaved, C1E/C6 off, warm; stable by calibration (fact). SF1 round 2 missing.

| Cell | 104.7 | before 124.8 | after 124.8 | HEAD (124.9) |
|---|---|---|---|---|
| SF0.1 1 worker | 1.593 / 1.470 | 1.744 / 1.615 | 1.080 / 1.084 | 1.314 / 1.298 |
| SF0.1 4 workers | 2.830 / 2.810 | 2.772 / 2.761 | 0.876 / 0.874 | 0.891 / 0.883 |
| SF1 1 worker | 3.450 | 3.627 | 2.742 | 3.313 |

Gaps to native (geomean Ladybug4j/native, lbug v0.22.1, same session, fact): LDBC SF0.1 interpreted 7.77 / 4.33 / 2.43 / 2.23 (1/2/4/7 workers), eager 6.59 / 1.62 (1/7); SF1 interpreted 6.50 / 2.97 / 2.89 (1/4/7). Typed core interpreted 1 worker: small 2.77, medium 2.21, large 2.17; large 7 workers 1.68; eager large 1.79. Fan-out ladder 5.99 (interpreted, t1). Temporal medium 0.88. Native t4/t1 2.03, t7/t1 2.47. Extend 610-857 ns per bound node vs native 56-64 ns (t1); 181-245 vs 16-18 ns (t4). Vector API compare-to-bitmask 185 ns vs 705-1,186 ns scalar word loop (JMH grid preset, 2 forks).

### 124.11 — gate: fork spread and LDBC (2026-11-14)
Scope: AWS c7i.4xlarge `ec2-13-221-58-187`, base `277451e` (124.10) vs HEAD, typed `small` 22 `*-filter-10` queries, 1 worker on one CPU, interpreted, 5 single-fork cells per tree (2-5 s warm-up, 10 runs); LDBC SF0.1 2 cells t1 / 1 cell t4 per tree; shallow idle; closing calibration stable.

| Check (design D7) | Base | HEAD | Result |
|---|---|---|---|
| Typed: largest slowest/fastest fork ratio | 19.92 (`i64n-filter-10`) | 1.68 (`u16-filter-10`) | rule (<= 1.3) not met |
| Typed queries above 1.3 | 13 of 22 | 10 of 22 | |
| Recompilation storms on HEAD | - | none | met |
| LDBC SF0.1 geomean HEAD/base, 1 worker (30 queries) | | 0.813 | met (<= 1.0) |
| LDBC SF0.1 geomean HEAD/base, 4 workers (30 queries) | | 0.982 | met (within 3 %) |

| Query | Base forks (ms) | HEAD forks (ms) |
|---|---|---|
| `i64n-filter-10` | 185.6, 9.3, 110.2, 183.3, 150.5 | 7.0, 8.4, 7.3, 7.4, 7.2 |
| `dn-filter-10` | 111.7, 177.8, 182.1, 179.5, 173.8 | 6.4, 6.2, 5.5, 6.1, 6.0 |
| `dt-filter-10` | 37.5, 37.3, 37.0, 36.7, 36.9 | 6.0, 6.7, 6.6, 6.9, 8.9 |
| `ss-filter-10` | 43.5, 72.1, 70.6, 71.7, 43.1 | 38.8, 39.0, 39.5, 39.6, 39.5 |
| `i64-filter-10` | 9.6, 9.0, 8.3, 7.9, 8.6 | 6.9, 7.8, 9.4, 7.6, 7.2 |
| `u16-filter-10` | 7.8, 5.2, 5.2, 4.8, 5.7 | 6.7, 5.1, 8.5, 5.2, 5.6 |

### 124.11 — BitUnpackBenchmark, ns per 4 KiB page (2026-11-14)
Scope: laptop, JMH smoke (1 fork, 3 x 1 s), no frame of reference; laptop label, only evidence for the 8-value part size (kept decision); allocation 0 B/op.

| Width | 3 | 8 | 13 | 17 | 32 | 45 | 64 |
|---|---|---|---|---|---|---|---|
| 32-value routine | 19,540 | 7,362 | 4,063 | 2,600 | 1,965 | 1,153 | 197 |
| 8-value parts | 8,617 | 3,239 | 2,050 | 1,389 | 784 | 664 | 280 |
| with the bulk copy | | | | | 781 | | 115 |

### 124.12 — fan-out fit, ns per bound node (2026-11-14)
Scope: AWS c7i.4xlarge, fan-out ladder (6 buckets, 2^20 edges each, t(d) = a + c * 2^20/d), interpreted, 1 worker, base `t1211` vs HEAD interleaved, native lbug v0.22.1 same session; closing calibration stable; one session.

| Kind | Native | Base | HEAD | HEAD / base |
|---:|---:|---:|---:|---:|
| count | 56.1 | 610.3 | 481.7 | 0.789 |
| sum | 60.8 | 908.0 | 665.1 | 0.732 |
| filter-10 | 64.7 | 900.3 | 609.8 | 0.677 |
| two-hop | 137.4 | 639.4 | 492.5 | 0.770 |

HEAD 4 workers 148-200 ns. LDBC SF0.1 HEAD/base 0.981 t1, 0.986 t4. es-extend rerun 3 forks x 5 runs: HEAD 1,544/1,569/1,600 ms vs base 1,791/1,752/1,788 ms.

### 124.13 — scheduler gate (2026-11-14)
Scope: AWS c7i.4xlarge instance A, LDBC SF0.1 30 queries, base 124.12 tree vs HEAD (M=8, S=50 us), one fork per cell; noisy at t1 (base vs itself 0.99 with single queries 0.25x-3x).

| Cell | HEAD / base |
|---|---:|
| LDBC SF0.1, 1 worker (one CPU), shallow idle states | 1.275 |
| LDBC SF0.1, 4 workers, shallow | 0.843 |
| LDBC SF0.1, 7 workers, shallow | 0.841 |
| 4 workers, default / shallow idle states | base 1.849, HEAD 2.789 |
| HEAD S = 50 us / S = 0, 4 workers, default idle states | 0.987 |
| 4 clients, 1 worker per query, executions per second | 3.08 (279 -> 860) |
| 4 clients, 4 workers per query | 1.25 (742 -> 928) |

| HEAD variant, 1 worker (2 forks, follow-up) | Min of 2 forks / base | Geomean of 2 forks / base |
|---|---:|---:|
| S = 0 | 1.00 | 1.06 |
| S = 50 us | 1.15 | 1.21 |

### 124.14 — ForkJoinPool vs ThreadPoolExecutor (2026-11-14)
Scope: AWS c7i.4xlarge instance A, HEAD only, LDBC SF0.1 30 queries, implementations interleaved per cell, one fork per cell (t1: faster of two forks), 43 min session.

| Cell | ForkJoinPool / executor |
|---|---:|
| 1 worker on one CPU, faster of two forks per query | 1.143 |
| 4 workers, shallow idle states | 1.074 (16 of 30 queries > 5 % slower, 4 faster) |
| 7 workers, shallow | 1.030 (median 1.009) |
| 4 workers, default idle states | 0.908 (14 faster, 12 slower) |
| Load 8 clients, 1 / 4 workers per query (throughput) | 1.019 / 1.000 |
| Load 16 clients, 1 / 4 workers per query (throughput) | 1.019 / 1.020 |

### 124.15 — tree ladder and worker-count regression (2026-11-15)
Scope: AWS c7i.4xlarge (Xeon 8488C) A `ec2-13-221-58-187` and B `ec2-44-200-186-196`; LDBC SF0.1/SF1, typed small, fan-out ladder; interpreted; one round, one fork per cell, interleaved; A not stable (closing calibration 6 % faster; cross-session noisy), B fact before 06:56 UTC.

| Change | SF0.1 1 worker | SF0.1 4 workers | SF1 1 worker |
|---|---:|---:|---:|
| 124.11 / 124.10 | 0.780 | 1.002 | 0.814 |
| 124.12 / 124.11 | 0.967 | 1.000 | 1.116 |
| HEAD (124.13-124.14) / 124.12 | 1.030 | 0.843 | 1.022 |
| **HEAD / 124.10** | **0.777** | **0.844** | **0.928** |

| Cell | Result |
|---|---|
| Typed `small` core, 4 / 7 workers, HEAD / 124.10 (B, fact) | 2.54x / 3.38x slower; per query 4 workers equal 1 worker |
| Fan-out ladder 4 workers, ns per bound node (B) | count 181 -> 273, two-hop 97 -> 239 |
| SF1, 1 client, 4 workers, executions per second (A) | 78 -> 31 |
| HEAD M = 1 / M = 8, typed `small` 4 workers (two forks) | 0.330, 0.341 (83 of 92 queries over 2x faster) |
| HEAD M = 1 / M = 8, typed `small` 7 workers | 0.253 |
| HEAD M = 1 / M = 8, SF1 4 workers | 0.984: q30 0.31, q20 0.53; q22 1.83, q21 1.72 |
| Default idle states, SF0.1 4 workers: HEAD M = 8 / 124.12, M = 1 / 124.12 | 0.994, 0.697 |

Typed gaps by shape (B, t1, Ladybug4j/native, small/medium/large): expressions eager 0.74/0.61/0.55, interpreted 1.18/1.05/0.98; DISTINCT 0.64 (small); scans 2.1-2.3/1.6/1.34; filters 1.4-2.1/1.4-1.5/1.24-1.29; grouping 2.2-2.6; aggregation 3.9 (small); top-k 3.3-3.7 (small); extend 8.0-10.0. Temporal medium 0.73; LSQB short t1 6.22. LDBC per-row fit t = F + R x scale (t1, SF0.1+SF1): per-row 0.9-1.7x native on q05/q08/q11/q12/q26/q30, 3-11x on 12 queries, 40-67x on q09/q17/q20/q29 (geomean 24 queries 4.4); fixed part 0.6-1.5 ms vs native 0.1-0.5 ms. Hypothesis H1: eager LDBC SF0.1 t4 HEAD/124.10 1.044 (best of 2 forks) while interpreted gained 0.844.

### 126 — in-scan predicate gate runs (2026-11-15)
Scope: AWS c7i 16 vCPU instance A, base `93cdc12` vs working tree, LDBC SF1 30 queries + temporal small class A, interpreted, 1-worker cells pool 2 forks (gate-124-13 windows), shallow idle, stable closing calibration.

| Run | Change | LDBC SF1 t1 | LDBC SF1 t4 | q20 t1 / t4 | Class A t4 | Verdict |
|---|---|---:|---:|---:|---:|---|
| 1 | read slots decoded together | 0.982 | 0.987 | 0.675 / 0.651 | (cut) | q20 not halved |
| 2 | stages (D2a) | 0.952 | 0.864 | 0.038 / 0.034 | 1.041 | class A slower |
| 3 | sampling (D2a) | 0.979 | 0.878 | 0.041 / 0.035 | 1.025 | q08 failed in HEAD at t4 |
| 4 | reset of declined read slots | 0.880 | 0.866 | 0.046 / 0.035 | 1.021 | accepted |

Class A t1 (2 forks outside session) 1.007, t4 1.032. Open: a01/a02 1.18-1.23 every run, a06 0.84-0.86; q11 1.10-1.18.

### 127 — one-row lookup gate (2026-11-15)
Scope: AWS instance A, `gate-127`, base `t126` vs HEAD, LDBC SF0.1/SF1, shallow idle; 1-worker cells 2 forks pooled (SF0.1 t1 from a follow-up); per-row cost = (SF1 - SF0.1 median)/0.9.

| Cell | HEAD / base geomean | Results |
|---|---:|---|
| SF1, 1 worker | 0.980 | same |
| SF1, 4 workers | 0.913 | same |
| SF0.1, 4 workers | 0.972 | same |
| SF0.1, 1 worker (follow-up) | 0.991 | same |

| Per-row cost, HEAD / base | 1 worker | 4 workers |
|---|---:|---:|
| q17 | 0.133 (follow-up rounds 0.132, 0.138) | 0.123 |
| q03 | 0.500 (follow-up rounds 0.35, 0.46) | 0.495 |

### 128 — worker count from source work (2026-11-15)
Scope: AWS instance A, `gate-128` 16:43-17:38 UTC, one session; typed `small` core and fan-out ladder vs 124.10 tree (`277451e`) with typed windows; LDBC vs 127 tree; default and shallow idle as labelled; 1-worker cells not run.

| Cell | Queries | HEAD / base |
|---|---:|---:|
| Typed `small` core, 4 workers, HEAD / 124.10 | 92 | 0.991 |
| Typed `small` core, 7 workers, HEAD / 124.10 | 92 | 1.044 |
| Fan-out ladder, 4 workers, HEAD / 124.10 | 24 | 0.957 |
| Fan-out ladder, 7 workers, HEAD / 124.10 | 24 | 0.942 |
| LDBC SF0.1, 4 workers, default idle, HEAD / 127 | 30 | 0.814 |
| LDBC SF1, 4 workers, default idle, HEAD / 127 | 30 | 0.731 |
| LDBC SF1, 4 workers, shallow idle, HEAD / 127 | 30 | 0.977 |
| W = 64 k / 16 k, LDBC SF0.1, default idle | 30 | 1.082 |
| W = 64 k / 16 k, LDBC SF1, shallow idle | 30 | 0.992 |

### 129 — per-bound-node extend attribution and gate (2026-11-15)
Scope: attribution on AWS instance A, fan-out db, one CPU (taskset), native `PROFILE` warm third run vs Ladybug4j async-profiler (JFR on); gate run 2 base `t128` vs HEAD, t1 (LDBC t1 2 forks), shallow idle.

| Query | Native wall (`PROFILE`) | Ladybug4j (profiler, JFR on) |
|---|---:|---:|
| d0001-count | 193 ms | 636 ms |
| d0001-sum | 205 ms | 850 ms |
| d0001-filter-10 | 170 ms | 605 ms |
| d0001-two-hop | 801 ms | 2346 ms |
| d1024-count | 2.4 ms | 20.9 ms |
| d1024-sum | 6.6 ms | 29.1 ms |
| d1024-filter-10 | 3.9 ms | 39.4 ms |
| d1024-two-hop | 492 ms | 1730 ms |

Degree-1 cost shares (d0001-count; filter-10 in brackets): getNextTuple double clock read 24.6 %; inline deadline check 16.3 %; packed-slice re-validation 9.6 %; OperatorProfile.add 4.4 %; requireOpenScope 3.1 % (3.4 %); pin/unpin CAS 1.8 % (6.1 %). Clock reads 40.9 % at degree 1, 4.2 % at degree 1024.

| Per bound node, 1 worker | Run 1 HEAD / base | Run 2 HEAD / base | Run 2 HEAD / native |
|---|---:|---:|---:|
| d0001-count | 0.443 | 0.398 | 4.28 |
| d0001-sum | 0.539 | 0.537 | 6.19 |
| d0001-filter-10 | 0.759 | 0.757 | 6.60 |
| d0001-two-hop | 0.738 | 0.711 | 2.98 |
| d0004 count / sum / filter-10 / two-hop | 0.50 / 0.63 / 0.75 / 0.76 | 0.46 / 0.60 / 0.76 / 0.73 | 4.4 / 5.8 / 7.0 / 2.7 |
| d0016 count / sum / filter-10 / two-hop | 0.58 / 0.71 / 0.76 / 0.77 | 0.57 / 0.65 / 0.78 / 0.80 | 4.4 / 4.2 / 7.6 / 3.0 |

| Cell, run 2 | HEAD / base |
|---|---:|
| Fan-out ladder, 1 worker | 0.752 |
| Fan-out ladder, 4 workers | 0.834 |
| Typed extend shapes, 1 worker | 0.772 |
| LDBC SF0.1, 1 worker (2 forks) | 0.933 |
| LDBC SF0.1, 4 workers | 0.986 |
| LDBC SF1, 4 workers (run 1; run 2's HEAD cell skipped) | 0.943 |

### 129.2 — extend pins across bound batches (2026-11-15)
Scope: AWS instance A, `gate-129-2`, base `t129` vs HEAD; follow-up LDBC SF0.1 t1 3 forks x 2 rounds, shallow idle; t1 LDBC noisy (outliers move between rounds).

| Cell | HEAD / base |
|---|---:|
| Fan-out ladder, 1 worker | 0.970 |
| Fan-out ladder, 4 workers | 0.933 |
| Typed extend shapes, 1 worker | 0.908 |
| LDBC SF0.1, 1 worker: gate / follow-up rounds 1 and 2 | 1.054 / 0.932 / 1.021 |
| LDBC SF0.1, 4 workers | 1.002 |
| LDBC SF1, 4 workers (follow-up) | 0.985 |

### 129.3 — secondary ART index scans (2026-11-16)
Scope: AWS instance A, `gate-129-3`, base `t1292` vs HEAD, LDBC SF0.1/SF1, SF1 t1 2 forks; SF0.1 t1 HEAD cell skipped by the kit; one session.

| Cell | Queries | HEAD / base |
|---|---:|---:|
| LDBC SF1, 1 worker (2 forks) | 30 | 0.610 |
| LDBC SF1, 4 workers | 30 | 0.722 |
| LDBC SF0.1, 4 workers | 30 | 0.623 |

| Workers | q01 | q02 | q04 | q07 | q09 | q10 | q12 | q13 | q16 | q18 | q21 | q23 | q24 | q25 | q26 | q27 | q28 | q29 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 1 | 0.55 | 0.93 | 0.45 | 0.66 | 0.31 | 0.46 | 1.12 | 1.38 | 0.48 | 0.55 | 0.88 | 0.16 | 0.30 | 0.30 | 0.23 | 0.20 | 0.82 | 0.53 |
| 4 | 0.44 | 0.73 | 0.56 | 0.54 | 0.41 | 0.33 | 1.12 | 0.86 | 0.78 | 0.73 | 0.95 | 0.36 | 0.26 | 0.46 | 0.45 | 0.73 | 0.76 | 0.52 |

### 130 — per-execution heap inventory by site (2026-11-16)
Scope: AWS instance A (c7i), JDK 25, async-profiler 4.6 `alloc`, 400 warm executions per query, all 30 LDBC queries, SF0.1 t1 / SF1 t1 / SF1 t4, interpreted, shares of allocated bytes (not absolute); noise: stable (shares).

| Site | SF0.1, 1 worker | SF1, 1 worker | SF1, 4 workers | Scales with |
|---|---:|---:|---:|---|
| `SemiMask.create`, a heap `long[]` | 3.1 % | 13.6 % | 12.1 % | data |
| `Column`, `Column$Segment`, `Codecs$IntegerBitpacking`, `Column.openSegments` (`byte[]`, lists), `Column$Pairing` | about 1 % | about 25 % | about 23 % | data (chunked groups scanned) |
| `OperatorProfile.<init>` and `QueryProfile.<init>` | 9.4 % | 5.1 % | 5.6 % | plan x workers |
| `HeapScratch.ensure` (`int[]`, `long[]`; scan position and row scratch) | 9.7 % | 6.7 % | 7.4 % | per execution |
| `AggregateEntries.<init>` | 4.9 % | 2.0 % | 1.8 % | plan |
| `RelTableScanState.<init>`, `PagePins.<init>` | 5.2 % | 2.4 % | 2.5 % | per execution |
| `HashJoinProbe$FlatKeyState.<init>` | 2.4 % | 1.2 % | 2.8 % | plan x workers |
| `MemoryOwner`, `BufferLease`, segment objects | 3.6 % | 2.0 % | 2.9 % | buffers |
| Page-sized `byte[]`: `PageFile.acquireReadSnapshot`, `StreamingTask.validateEndOfStream`, `ResultCollector` header scratch, `IndexReadContext` page | 5.7 % | 2 % | 2 % | per execution |
| `GeneratedKernels.kernels` | 10.0 % | 4.8 % | 4.4 % | once per JVM (static init in the first execution) |

### 131 — fixed-cost step inventory per execution (2026-11-16)
Scope: AWS instance A (c7i), async-profiler 4.6 cpu+wall 200 µs, one CPU, LDBC SF0.1, t1, interpreted, 20,000 executions per query after 30 s delay, planning samples excluded; shares of execution samples; q03 ≈43 µs CPU/execution; noise: stable (shares), pre-135.5.1 runner.

| Step | q03 | q01 | q08 | q09 |
|---|---:|---:|---:|---:|
| Operator work (`getNextTuple` inclusive, sinks) | about 15 % | 25 % + build 7 % | 28 % + build 22 % | 23 % + build 15 % |
| Worker state: operator local states, vectors, layouts (`StreamingTask$Worker.create`) | 33 % | 17 % | 5 % | 9 % |
| Region chunk zero-fill (`ExecutionRegion.drawChunk`, `fill`) | 9.5 % | 9.7 % | 8.0 % | 9.3 % |
| Fingerprint checks: snapshot acquisition, collector, end of stream | 12.8 % + end | 7.0 % | 6.1 % | 7.0 % |
| End of production: collector check, governor and region close | 11.0 % | 6.0 % | 5.7 % | 7.0 % |
| Selection buffer of a flat single value per execution (`SelectionVector.allocateOwned`) | 6.8 % | | 1.1 % | |
| Hand-off to the scheduler and the result wait | 5.6 % + | 2.0 % | 1.4 % | 2.1 % |

### 132.2 — per-fork medians of sorting queries after the C1 fix (2026-11-16)
Scope: AWS c7i, LDBC SF0.1, t1, four forks in two rounds, interpreted, pre-135.5.1 warm-up rule (spread only); per-fork medians in ms; noise: noisy (bimodal forks).

| Query | 132 tree | This change |
|---|---|---|
| q11 | 15.5-49.6 (spread 3.2) | 12.4-47.8 (3.9) |
| q17 | 5.8-7.2 (1.2) | 3.2-13.6 (4.3) |
| q19 | 9.7-27.8, 3 of 8 slow (2.9) | 7.6-21.1, 1 of 8 slow (2.8) |

### 134 — codegen modes vs interpreted, same windows (2026-11-16)
Scope: AWS c7i, 133 tree, all modes in one runner invocation per cell, rows equal; geomean mode/interpreted; typed medium and LDBC SF1 not run (database missing); pre-135.5.1 runner; noise: noisy (per-JVM slow modes).

| Cell | Eager medians / minimums / best fork | Adaptive medians / minimums / best fork |
|---|---|---|
| Typed `small` core, 1 worker, 2 forks (92 queries) | 0.927 / 0.924 / 0.930 | 1.023 / 0.926 / 0.942 |
| LDBC SF0.1, 1 worker, 2 forks | 1.038 / 1.066 / 1.102 | 1.013 / 1.016 / 1.070 |
| LDBC SF0.1, 4 workers | 1.049 / 1.001 / 1.049 | 0.993 / 0.999 / 0.993 |

Typed small by shape: eager 0.34–0.84 on expression queries (`dec18-expr` 0.34, `u64-expr` 0.47, `i32-expr` 0.52), 1.15–1.75 on scan and single-filter shapes.

### 135 — fourth checkpoint thesis table, Ladybug4j / native (2026-11-16..17)
Scope: three AWS c7i.4xlarge (16 vCPU, us-east-1), shallow idle (C1E, C6 off), native lbug v0.22.1 interleaved on the same host and session, warm medians, geometric means; 1-worker cells with 10–30 s warm-up (pre-135.5.1: one-worker ratios inflated, see "Where the time goes" 1); host B drift +7.5–8 %, typed large ±8 %; noise: stable for ratios at ≥4 workers, noisy at 1 worker.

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

Typed large core per shape, t1, interpreted / eager: `expr` 1.02 / 0.65, `scan` 1.28 / 1.40, `filter-10` 1.91 / 2.18, `group` 2.20 / 2.38, `extend` 6.18 / 6.60; temporal expressions (`dt`, `ts`, `tsns`) 2.6–3.3. Native pathologies: `u64-expr` 34 s native vs 0.57 s eager; `i128-expr` 62 s vs 1.5 s; `dec18-expr` eager 0.51→0.17. Fit `t_l4j = a + b·t_native` (SF0.1→SF1, t1): median a ≈0 ms, median b 3.2 (typed 1.8–2.8, extend 5.6). Ten worst LDBC queries with 60–90 s warm-up: 4.17→2.44 (SF0.1), 4.69→3.16 (SF1). `perf stat` LDBC t1: 2.4–2.7x native cycles, 1.9–2.1x instructions, IPC 1.6–1.9 vs 2.0–2.4, 1.33 M context switches vs ~3,000. Cold LDBC SF0.1 t1 (open / prepare / first exec / total ms): native 77 / 39 / 1.2 / 119; Ladybug4j 300 / 755 / 719 / 1,782; with AOT cache 204 / 493 / 292 / 990. C1-only 2.37x slower. Temporal large (11 queries both finished): 5.37 geomean; native grows 1.4–2.6x medium→large, Ladybug4j 8.6–9.9x. Typed large memory: 4 GiB 1.49x slower than 8 GiB at t7. Kernel JMH smoke vs scalar: vector ID hash 4.1x (1 table) / 2.4x (3 tables); compare-to-bitmask 3.8–6.4x; ASCII EQUALS 1.2–3.1x; ASCII CONTAINS 3.6–4.8x at 128 B, 1.1–1.2x at 32 B, 1.5x slower at 8 B; nullable `add` with 10 % nulls 8x slower than null-free (17 vs 2.1 µs). String facts: ASCII LDBC SF1 98.8 %; filtered-column repetition Tag.name 1.0x, Organisation.name 1.05x, Forum.title 1.3x, content 1–3x, firstName 7.5x.

### 135.1 — extend per bound node and gate of windowed extend (2026-11-17)
Scope: AWS c7i, t1, shallow idle, long warm-up, native lbug v0.22.1 same session, interpreted, geomeans, checksums equal; base = tree with steps 1 and 4; noise: stable (two rounds on fan-out).

| Unit (AWS, 1 worker, warm medians) | Native | Ladybug4j interpreted (before) |
|---|---|---|
| Typed `extend`, per bound node | 74 ns | about 420 ns (`es-extend` 1,440 ns) |
| Fan-out ladder, per bound node | 58-67 ns | 229-356 ns |

| Cell | head / base | head / native | base / native |
|---|---|---|---|
| typed `medium` `extend` (4 queries) | 0.225 | 1.38 | 6.1 |
| typed `large` `extend` (4 queries) | 0.219 | 1.39 | 6.1 |
| `es-extend` medium / large | 0.12 / 0.13 | 1.04 / 1.10 | 8.6 / 8.4 |
| fan-out ladder, round 1 / round 2 | 0.649 / 0.675 | 2.30 | 3.6 |
| fan-out ladder, four workers | 0.644 | - | - |
| typed `medium` core (90 queries) | 0.942 (non-extend rows 0.89-1.23, geomean about 1.0) | - | - |
| LDBC SF0.1, one / four workers | 0.977 / 0.976 | - | - |
| LDBC SF1, one worker | 0.971 | - | - |

Instructions (after, measured executions only): `d0001-count` native 664 per bound node (IPC 3.47), Ladybug4j 2,119 (IPC 5.09), 3.2x; `d1024-count` per edge native 26 (IPC 4.52), Ladybug4j 59 (IPC 4.31), 2.3x. Fan-out head/native: d0001 count 2.12, sum 2.25, filter 1.36, two-hop 2.46; d0016 2.02–2.95; d0256/d1024 count 2.5–2.6, sum 1.3–1.6, filter-10 4.0–4.3.

### 135.2 — extend predicate attribution and gates incl. the reverted generated kernel (2026-11-18)
Scope: AWS c7i, t1, shallow idle, long warm-up, one fork per cell (attribution: profiled-fork medians because three timing forks were in slow states), native lbug v0.22.1 same session; pre-135.5.1 runner; noise: noisy (single forks).

| Query | Interpreted | Eager | Native | Interpreted / native |
|---|---|---|---|---|
| `a01` 1 % window, amount threshold | 527 ms | 465 ms | 262 ms | 2.0 |
| `a02` 10 % window, count | 483 ms | 469 ms | 308 ms | 1.6 |
| `a03` 50 % window, sum by currency | 1,293 ms | 1,142 ms | 3,010 ms | 0.43 |
| `a06` window, CASE score | 1,474 ms | 970 ms | 2,367 ms | 0.62 |
| fan-out `d0016-filter-10` | 31.8 ms | 32.8 ms | 10.6 ms | 3.0 |
| fan-out `d1024-filter-10` | 12.8 ms | 13.8 ms | 3.1 ms | 4.1 |
| typed `ets-extend` | 1,114 ms | 1,108 ms | 734 ms | 1.5 |

Steps 1–2 (interpreted; base = 135.1 tree):

| Cell | s1 / base | head / base |
|---|---|---|
| fan-out (12 queries), round 1 / round 2 | 0.950 / 0.919 | 0.907 / 0.936 |
| fan-out `filter-10`, `d0016` / `d0256` / `d1024` (two rounds) | 0.88-0.90 / 0.68-0.79 / 0.72-0.81 | 0.76-0.78 / 0.77-0.79 / 0.75-0.79 |
| typed `extend` (4 queries) | 0.969 | 0.851 |
| temporal medium (6 queries, 2 forks) | 0.886 | 0.798 |
| temporal `a02` 10 % window | 0.64 | 0.52 |
| LDBC SF0.1 / SF1 (30 queries) | - | 0.965 / 0.981 |

Step 3, generated extend predicate kernel (eager; reverted):

| Cell | s12 / base (eager) | head / s12 (eager) |
|---|---|---|
| fan-out (12 queries) | 0.898 | 0.999 |
| typed `extend` (4 queries) | 0.803 | 0.958 |
| temporal medium (6 queries, 2 forks) | 0.823 | 1.048 |
| temporal `a01` / `a02`, minimums | - | 1.09 / 1.12 (446 against 485 ms, 257 against 289 ms) |
| LDBC SF0.1 | - | 0.981 |

### 135.2.1 — relationship column decode: run lengths and gate (2026-11-18)
Scope: run-length probe on laptop (temporal-small 1,003,650 edges, fan-out, types-small); gate on three AWS c7i.4xlarge, one cell family per host, t1, shallow idle, long warm-up, interleaved, two rounds, interpreted unless noted, checksums equal; noise: stable (two rounds).

| Query | Column | Runs | Values | Values per run | Runs of one value |
|---|---|---|---|---|---|
| `a01` | `amount` (stage 1) | 5,094 | 9,032,850 | 1,773 | 0 |
| `a01` | `ts` (stage 2, at stage-1 survivors) | 2,246,580 | 4,851,387 | 2.2 | 1,040,994 |
| `a02` | `ts` | 4,528 | 8,029,200 | 1,773 | 0 |
| `d1024-filter-10` | `weight` | 13,312 | 27,262,976 | 2,048 | 0 |
| `ew-extend` | neighbour IDs, per list | 9,000,000 | 36,000,000 | 4 | 0 |
| `d0016-filter-10` | neighbour IDs, per list | 655,360 | 10,485,760 | 16 | 0 |
| `a01` | neighbour IDs, per list | 775,540 | 10,036,500 | 12.9 | 249,520 |

| Cell | s1 / base | s12 / base | head / base |
|---|---|---|---|
| temporal medium, 6 queries, round 1 (2 forks) / round 2 | 0.926 / 0.932 | 0.821 / 0.828 | 0.776 / 0.785 |
| temporal `a01` 1 % window (447 ms base) | 0.67 / 0.70 | 0.57 / 0.59 | 0.48 / 0.51 |
| temporal `a02` 10 % window (255 ms base) | 1.01 / 1.04 | 0.82 / 0.82 | 0.75 / 0.75 |
| temporal `a03` / `a06` | 0.90 / 0.97-0.99 | 0.86-0.87 / 0.94-0.95 | 0.85 / 0.91 |
| temporal medium, eager mode, 6 queries | - | - | 0.763 (`a01` 0.49) |
| typed `extend` (4 queries), round 1 / round 2 | 0.967 / 1.060 | 0.546 / 0.570 | 0.521 / 0.552 |
| fan-out (12 queries), round 1 / round 2 | 0.966 / 1.000 | 0.779 / 0.812 | 0.767 / 0.811 |
| fan-out degree 1 and 16 (`count`, `sum`, `filter-10`) | 0.94-1.09 | 0.51-0.78 | 0.46-0.80 |
| fan-out degree 256 and 1,024 | 0.92-1.09 (`d1024-count` round 1 0.58) | 0.95-1.01 | 0.94-0.98 |
| LDBC SF0.1 / SF1 (30 queries) | - | - | 0.965 / 1.002 |

Against native (not same session): a01 214 vs 262 ms, a02 191 vs 308 ms, ets-extend ~460 vs 734 ms.

### 135.3 — hash grouping gate, native ratio and instructions per input row (2026-11-18)
Scope: three AWS c7i.4xlarge, interpreted, typed medium (10 M rows) and large (50 M rows), t1 (and t7 on medium), two rounds interleaved, base HEAD 6bd8b34b, native lbug v0.22.1 on host C; instructions on host A over measured executions only; noise: stable (two rounds, second host agrees 0.582/0.597).

| Query | `medium` 1 worker, step 1 | steps 1-2 | `large` 1 worker, step 1 | steps 1-2 | `medium` 7 workers, steps 1-2 |
|---|---|---|---|---|---|
| `b-group` count | 0.61 / 0.55 | 0.49 / 0.55 | 0.55 / 0.58 | 0.55 / 0.47 | 0.48 |
| `i64-group` sum | 0.59 / 0.58 | 0.53 / 0.59 | 0.54 / 0.61 | 0.58 / 0.56 | 0.52 |
| `u8-group` max | 0.67 / 0.67 | 0.54 / 0.54 | 0.66 / 0.59 | 0.48 / 0.54 | 0.48 |
| `u32-group` max | 0.71 / 0.67 | 0.56 / 0.54 | 0.63 / 0.67 | 0.53 / 0.56 | 0.48 |
| `i128-group` sum | 0.75 / 0.69 | 0.68 / 0.60 | 0.67 / 0.75 | 0.66 / 0.60 | 0.63 |
| `f-group` min, max | 0.72 / 0.74 | 0.58 / 0.56 | 0.63 / 0.74 | 0.56 / 0.57 | 0.56 |
| `i64n-group` sum, nulls | 0.61 / 0.60 | 0.55 / 0.62 | 0.53 / 0.65 | 0.57 / 0.60 | 0.55 |
| `dt-group` max | 0.62 / 0.62 | 0.55 / 0.55 | 0.67 / 0.67 | 0.49 / 0.53 | 0.48 |
| `ss-group` max string | 0.78 / 0.80 | 0.75 / 0.71 | 0.77 / 0.82 | 0.74 / 0.75 | 0.66 |
| `sl-group` max string | 0.85 / 0.84 | 0.77 / 0.79 | 0.82 / 0.84 | 0.79 / 0.76 | 0.79 |
| Geomean | 0.685 / 0.671 | 0.593 / 0.601 | 0.641 / - | 0.586 / - | 0.556 |

Ladybug4j / native (medium, t1), base → steps 1–2: `b` 2.74→1.42, `i64` 1.64→0.93, `u8` 3.39→1.76, `u32` 3.36→1.57, `i128` 0.69→0.46, `f` 3.23→1.88, `i64n` 1.73→1.05, `dt` 3.43→1.88, `ss` 1.15→0.84, `sl` 1.74→1.32; geomean 2.06→1.21. Native ns per input row: 15 (`b`), 29 (`i64`), 15 (`u8`, `u32`, `dt`), 90 (`i128`), 19 (`f`), 29 (`i64n`), 67 (`ss`), 54 (`sl`).

| Query | Native (IPC) | Base (IPC) | Steps 1-2 (IPC) | Steps 1-2 / native |
|---|---:|---:|---:|---:|
| `b-group` | 219 (4.34) | 593 (4.41) | 423 (5.69) | 1.93 |
| `i64-group` | 299 (3.14) | 689 (4.46) | 516 (5.57) | 1.72 |
| `u8-group` | 210 (4.37) | 747 (4.66) | 487 (5.64) | 2.31 |
| `u32-group` | 211 (4.28) | 759 (4.68) | 434 (5.51) | 2.06 |
| `i128-group` | 690 (2.34) | 858 (4.27) | 681 (4.93) | 0.99 |
| `f-group` | 260 (4.19) | 959 (4.90) | 657 (5.79) | 2.53 |
| `i64n-group` | 298 (3.15) | 701 (4.41) | 525 (5.36) | 1.76 |
| `dt-group` | 218 (4.43) | 781 (4.70) | 521 (5.60) | 2.40 |
| `ss-group` | 495 (2.30) | 1,325 (5.21) | 1,040 (5.87) | 2.10 |
| `sl-group` | 833 (4.83) | 1,403 (4.66) | 1,164 (4.98) | 1.40 |

### 135.4 — point lookups: arena closes and gate (2026-11-18)
Scope: AWS c7i.4xlarge host A, t1, 60–90 s warm-up, two orders, interpreted, native lbug v0.22.1 same host; base HEAD vs fix; checksums equal; noise: stable (two orders).

| Query | SF1 fix/base | SF1 closes | SF0.1 fix/base | Native SF0.1 / SF1 (us) | Fix x native SF1 (base) |
|---|---|---|---|---|---|
| q03 | 0.85, 0.78 | 7 -> 1 | 1.02, 0.99 (miss) | 14.3 / 19.7 | 13.7 (16.1-17.4) |
| q09 | 0.77, 0.74 | 8 -> 1 | 0.78, 0.78 | 55.4 / 73.2 | 4.6 (5.9-6.3) |
| q21 | 0.98, 0.95 | 6 -> 1 | 0.89, 0.89 | 51.2 / 73.9 | 2.7 (2.8) |
| q29 | 0.87, 0.86 | 10 -> 1 | 0.80, 0.81 | 58.8 / 110.0 | 2.6 (3.1) |
| q03h | - | - | 0.83, 1.05 (7 -> 1) | 20.0 / - | - |

LDBC regression (`--warmup-min 10s`): SF0.1 t4 0.769 (minimums 0.763), SF1 t4 0.772 (0.768), SF0.1 t1 1.051 (1.008), SF1 t1 1.004 (1.025). Arena closes per execution fall to 1 for every LDBC query except q11 (17→2) and q30 (47–51→21).

### 135.5 — one result buffer group: gate and setup growth (2026-11-18)
Scope: AWS c7i.4xlarge hosts A/B/C, same session, interpreted, base = HEAD + 135.4; s1/base medians (minimums in brackets); checksums equal; noise: stable for q03, single-fork outliers otherwise.

| Cell | Geomean | Target |
|---|---|---|
| D1 set + `q03h`, SF1, 1 worker, 60-90 s warm-up (host A), two orders | 0.978, 0.967 (0.960, 0.957) | q03 0.44, 0.96 (0.65, 0.80) |
| D1 set + `q03h`, SF0.1, same (host A), two orders | 0.944, 0.898 (0.919, 0.950) | `q03h` 0.63, 0.94 (0.61, 0.74) |
| LDBC SF1, 4 workers (host B), two orders | 1.000, 0.964 (0.979, 0.971) | q03 (0.52, 0.51) |
| LDBC SF0.1, 4 workers (host C), two orders | 0.991, 1.000 (0.989, 1.005) | q03 misses at SF0.1 |
| LDBC SF1, 1 worker, 60-90 s warm-up (host B) | 0.986 (1.004) | q03 0.45 (0.58) |
| LDBC SF0.1, 1 worker, 60-90 s warm-up (host C) | 1.005 (0.998) | - |

Growth SF0.1→SF1 on the step's tree (t1):

| Query | Heap | Owners | Context switches | Morsels | Time | Rows |
|---|---|---|---|---|---|---|
| q03 | 1.39 | 1.77 | 1.46 | 1.00 | 2.19 | 0 -> 1 |
| q09 | 1.26 | 1.18 | 8.12 | 1.00 | 2.54 | 0 -> 1 |
| q13 | 3.16 | 2.40 | 1.76 | 1.00 | 75.2 | 1 -> 1 |
| q19 | 1.30 | 1.01 | 0.92 | 1.00 | 5.25 | 1 -> 1 |
| q21 | 1.12 | 1.42 | 1.64 | 1.00 | 2.00 | 1 -> 1 |
| q29 | 1.43 | 1.91 | 1.11 | 2.50 | 2.11 | 1 -> 1 |
| q30 | 1.36 | 1.47 | 3.95 | 2.20 | 12.2 | 1 -> 1 |

### 135.5.1 — compile quiescence in warm-up (2026-11-18)
Scope: AWS c7i.4xlarge hosts A (q11, q12 adaptive), B (q17), C (q19), SF0.1, t1, 8 forks per variant, OSR on, `--warmup-min 10s --runs 30 --measure-max 60s`, (a) `--warmup-max 30s`, (b)/(c) 90s; HEAD 5ca36531; noise: stable for (b).

| query | variant | fork spread | fastest fork ms | pooled median ms | warm-up s | measured compile ms | measured C2 |
|---|---|---|---|---|---|---|---|
| q11 | (a) HEAD, 1 CPU | 1.69 | 4.14 | 6.26 | 10-11 | - | - |
| q11 | (b) D1, 1 CPU | 1.04 | 2.48 | 2.54 | 30-37 | 2-69 | 2-7 |
| q11 | (c) D1, 2 CPUs | 1.02 | 2.63 | 2.67 | 22-27 | 11-16 | 2-5 |
| q12 | (a) | 1.81 | 1.38 | 1.68 | 10-11 | - | - |
| q12 | (b) | 1.03 | 1.37 | 1.40 | 34-42 | 7-38 | 2-7 |
| q12 | (c) | 1.94 | 1.07 | 1.17 | 18-27 | 0-68 | 2-8 |
| q17 | (a) | 2.43 | 2.26 | 2.67 | 10-12 | - | - |
| q17 | (b) | 1.05 | 1.84 | 1.87 | 40-48 | 0-20 | 1-7 |
| q17 | (c) | 1.04 | 1.94 | 1.97 | 23-27 | 6-51 | 0-6 |
| q19 | (a) | 1.97 | 2.12 | 2.27 | 10-11 | - | - |
| q19 | (b) | 1.36 | 1.77 | 1.86 | 35-45 | 0-13 | 0-6 |
| q19 | (c) | 1.10 | 1.87 | 1.92 | 13-36 | 0-112 | 0-6 |

## Part 3

### 135.10 — native re-baseline under current runner rules (2026-11-19)
Scope: AWS c7i.4xlarge x3, JDK not stated, LDBC SF0.1/SF1 + typed medium + temporal medium + fan-out, workers 1 (pinned one CPU) and 4, LDBC t1 2 forks / t4 1 fork / typed, temporal, fan-out 1 fork, interpreted vs native interleaved, native version not stated, warm medians (MEASURE windows), stable (one session; "change 135" column is cross-session context).

| cell | workers | now | change 135 (context) | worst now |
|---|---:|---:|---:|---|
| LDBC SF0.1 | 1 | 1.47 | 3.03 | q03 2.95, q20 2.39, q09 2.38 |
| LDBC SF0.1 | 4 | 0.73 | 1.00 | q03 4.34, q09 2.92, q01 2.10 |
| LDBC SF1 | 1 | 1.66 | 2.81 | q03 5.50, q09 5.09, q19 4.73 |
| LDBC SF1 | 4 | 1.08 | 1.46 | q19 5.90, q03 5.17, q09 4.65 |
| fan-out ladder | 1 | 1.77 | 4.12 | d1024-filter-10 3.10, d0256-filter-10 2.86 |
| temporal `medium` | 1 | 0.43 | 0.64 | b01_relay_pair_ctl 1.63, a06_risk_score_case_ctl 1.25 |
| typed `medium` (62 queries) | 1 | 1.60 | 2.30 (core only) | u8-agg 7.98, d-topk 7.22, dt-agg 6.74 |

Source: openspec/changes/archive/2026-11-19-135-10-rebaseline-native-gap/design.md:97-105

| shape | queries | now | change 135 core | worst |
|---|---:|---:|---:|---|
| top-k | 9 | 2.87 | - | d 7.22, ts 4.26, dec18 4.24, i64 4.19 |
| aggregation (no grouping) | 8 | 2.69 | - | u8 7.98, dt 6.74, ts 5.65, d 3.32 |
| filter-10 | 9 | 2.26 | 2.34 | u8 4.34, i32 3.27, dt 3.13 |
| expressions | 7 | 1.84 | 1.88 | dt 3.32, ts 3.02 |
| scan | 9 | 1.58 | 1.72 | dt 2.59, u8 2.39, i32 2.34 |
| grouping | 8 | 1.32 | 2.25 | dt 1.85, d 1.82, ts 1.80 |
| extend | 4 | 0.63 | 6.22 | es 0.71 |
| distinct | 8 | 0.57 | - | ss 1.11, u8 1.04 |

Source: openspec/changes/archive/2026-11-19-135-10-rebaseline-native-gap/design.md:109-118

### 135.10 — scope recommendation for change 136 (2026-11-19)
Scope: AWS c7i.4xlarge, JDK not stated, typed medium (ratios) + LDBC SF1 profiles from change 135 (before 135.1-135.9), workers 1, 1 profiled fork per query, interpreted, native version not stated, warm, profile shares from async-profiler (stable session, LDBC shares older).

| operation | typed ratio | own loops | LDBC | rule | recommendation |
|---|---:|---:|---|---|---|
| top-k comparison and heap | 2.87 | 36-83 % | under 15 % | holds | keep |
| aggregate state update | 2.69 | 56-83 % | under 15 % | holds | keep, after F1 |
| grouping key hashing and probe | 1.32 | 16-44 % | under 15 % | fails | drop |
| distinct | 0.57 | 44-67 % | - | fails | drop |
| hash-join probe loops | - | - | probe not in top frames | fails | drop |

Source: openspec/changes/archive/2026-11-19-135-10-rebaseline-native-gap/design.md:175-181

### 135.11 — AWS gate, per-batch aggregate and gather loops (2026-11-19)
Scope: AWS c7i.4xlarge x3, JDK not stated, typed medium + LDBC SF0.1/SF1, workers 1 and 4, forks per 135.10 kit, interpreted vs native interleaved, native version not stated, warm medians (steady-state windows), stable but "before" is another session (context, not same-session pair).

| cell | workers | before | after |
|---|---:|---:|---:|
| typed `medium` aggregation (8 queries) | 1 | 2.69 | **1.13** |
| typed `medium`, all 62 queries | 1 | 1.60 | 1.37 |
| LDBC SF0.1 | 1 / 4 | 1.47 / 0.73 | 1.44 / 0.72 |
| LDBC SF1 | 1 / 4 | 1.66 / 1.08 | 1.62 / 1.04 |
| q19 at SF1 | 1 / 4 | 4.73 / 5.90 | **2.45** / 2.97 |
| q19 at SF0.1 | 1 / 4 | 1.58 / 1.40 | 1.30 / 1.12 |

Typed aggregation per query, before -> after: `u8` 7.98 -> 2.42; `dt` 6.74 -> 2.18; `ts` 5.65 -> 1.88; `d` 3.32 -> 1.45; `i32` 1.63 -> 0.60; `i64` 1.56 -> 0.61; `sl` 1.29 -> 1.08; `ss` 0.83 -> 0.46.

Source: openspec/changes/archive/2026-11-19-135-11-validate-aggregate-and-gather-loops-per-batch/design.md:110-127

### 135.12 — ASCII string kernel vector-vs-scalar grid (2026-11-19)
Scope: AWS c7i.4xlarge x3 (Xeon Platinum 8488C, shallow idle states, pinned CPU 1, 512-bit species), Temurin 25.0.4.1+1, JMH 1.37 grid preset (-f 2 -wi 3 -w 1s -i 5 -r 1s -prof gc), microbenchmark (no scale/workers), native n/a, warm, stable. Median improvement % over bucket lengths, worst length in parentheses. Policy later removed by change 160.

| Bucket | lengths | ALL null0 | ALL null1 | BITMASK null0 | BITMASK null1 | INDEXED null0 | INDEXED null1 | Decision |
|---|---|---|---|---|---|---|---|---|
| `equals-h0-n1` | 8, 15 | +13 (-9) | +17 (+1) | +27 (+10) | +22 (+5) | +26 (+11) | +22 (+6) | vector |
| `equals-h1-n2` | 16, 20, 32, 40, 63 | +32 (+17) | +35 (+7) | +46 (+17) | +28 (+9) | +41 (-2) | +37 (+10) | vector |
| `equals-h2-n2` | 64, 100, 128 | +44 (+19) | +26 (+12) | +42 (+14) | +30 (+25) | +31 (+19) | +29 (+22) | vector |
| `contains-h0-n1` | 8:3, 15:3, 15:8 | -5 (-49) | -6 (-22) | -11 (-40) | -11 (-18) | -12 (-47) | -10 (-21) | scalar |
| `contains-h1-n1` | 16:3, 32:3, 32:12, 63:3 | +26 (-1) | +26 (+2) | +13 (-3) | +11 (+3) | +17 (-5) | +13 (-1) | vector |
| `contains-h1-n2` | 32:20, 63:20 | +32 (+14) | +31 (+13) | +26 (+7) | +24 (+6) | +25 (+7) | +24 (+6) | vector |
| `contains-h2-n1` | 64:3, 128:3, 128:12 | +77 (+77) | +77 (+74) | +75 (+68) | +73 (+63) | +76 (+74) | +73 (+67) | vector |
| `contains-h2-n2` | 64:20, 128:20, 128:40 | +69 (+69) | +68 (+67) | +74 (+60) | +71 (+57) | +73 (+64) | +71 (+56) | vector |

Allocation: scalar 32.1-33.8 B/op, vector 32.0-32.7 B/op in every cell (per-morsel constant).

Source: openspec/changes/archive/2026-11-19-135-12-remeasure-string-kernel-policy/design.md:79-93

### 135.6.1 — fork spread with 5 s measured window (2026-11-19)
Scope: AWS hosts A and B (c7i.4xlarge per series), JDK not stated, LDBC SF0.1, workers 1 on CPU 2, 8 forks, interpreted (q12 adaptive), Ladybug4j only, warm (--measure-min 5s), stable.

| query | fork spread | pooled median ms | runs | slowShare per fork | longest streak |
|---|---|---|---|---|---|
| q11 | 1.05 | 2.367 | 14971 | 0.03-0.13 | 6-8 |
| q12 (adaptive) | 1.40 | 1.238 | 31845 | 0.00-0.05 | 1-4 |
| q17 | 1.03 | 1.809 | 20303 | 0.03-0.08 | 3-6 |
| q19 | 1.08 | 2.059 | 17192 | 0.02-0.24 | 4-7 |

Source: openspec/changes/archive/2026-11-19-135-6-1-measure-steady-state-over-time/design.md:57-62

### 135.6.1 — slow executions vs JIT compilations (2026-11-19)
Scope: AWS host C, JDK not stated, LDBC SF0.1, workers 1 (one CPU), single recorded forks with JFR, interpreted, Ladybug4j only, warm, stable (observer: JFR recording).

| fork | slow executions | slow overlapping a compilation | fast overlapping a compilation | slow / fast duration |
|---|---|---|---|---|
| q11 f1 | 10.5 % | 99.6 % | 4.9 % | 5.59 / 2.59 ms |
| q17 f1 | 5.2 % | 96.0 % | 8.9 % | 4.26 / 1.83 ms |

Source: openspec/changes/archive/2026-11-19-135-6-1-measure-steady-state-over-time/design.md:74-77

### 135.6 — D3 gate, steady medians after loop restructuring (2026-11-19)
Scope: AWS c7i.4xlarge host A, JDK not stated, LDBC SF0.1, workers 1 on CPU 2, 8 forks per tree, interpreted (q12 adaptive), Ladybug4j base vs change, warm (warmup 10-60 s, 30 runs; steady median = 2nd half warm-up + measured), stable.

| query | base spread | change spread | base pooled | change pooled | change / base |
|---|---|---|---|---|---|
| q11 | 1.04 | 1.07 | 2.648 | 2.681 | 1.01 |
| q12 | 1.27 | 1.04 | 1.410 | 1.433 | 1.02 |
| q17 | 1.04 | 1.08 | 1.884 | 1.874 | 0.99 |
| q19 | 1.05 | 1.07 | 2.149 | 2.182 | 1.02 |
| q10 | 3.42 | 3.32 | 0.242 | 0.310 | (bimodal) |
| q14 | 1.25 | 1.50 | 0.158 | 0.169 | 1.07 |
| q16 | 1.10 | 1.44 | 0.140 | 0.149 | 1.06 |
| q21 | 1.11 | 1.05 | 0.122 | 0.121 | 0.99 |

Source: openspec/changes/archive/2026-11-19-135-6-stabilize-jit-steady-states/design.md:139-148

### 135.7 — corrected temporal medium vs large, one worker (2026-11-19)
Scope: AWS host C of change 135's session, JDK not stated, temporal medium and large, workers 1, forks not stated, interpreted vs native (native times from the t1 cell's console log), native version not stated, warm medians in ms, stable (old warm-up rule of change 135).

| query | native `medium` | Ladybug4j `medium` | native `large` | Ladybug4j `large` | native growth | Ladybug4j growth | ratio `medium` | ratio `large` |
|---|---|---|---|---|---|---|---|---|
| a01_window_sum_1pct | 279 | 1193 | 2798 | 11057 | 10.0 | 9.3 | 4.27 | 3.95 |
| a01_window_sum_1pct_ctl | 3171 | 1319 | 33478 | 12416 | 10.6 | 9.4 | 0.42 | 0.37 |
| a02_window_count_10pct | 322 | 873 | 3532 | 8160 | 11.0 | 9.4 | 2.71 | 2.31 |
| a02_window_count_10pct_ctl | 215 | 430 | 2245 | 4140 | 10.4 | 9.6 | 2.00 | 1.84 |
| a03_window_sum_50pct | 3314 | 2400 | 33351 | 23806 | 10.1 | 9.9 | 0.72 | 0.71 |
| a03_window_sum_50pct_ctl | 5709 | 2325 | 56101 | 22088 | 9.8 | 9.5 | 0.41 | 0.39 |
| a05_velocity_7d_ctl | 234 | 414 | 2156 | 4114 | 9.2 | 9.9 | 1.77 | 1.91 |
| a06_risk_score_case | 2645 | 3216 | 27906 | 29066 | 10.6 | 9.0 | 1.22 | 1.04 |
| a06_risk_score_case_ctl | 2297 | 4739 | 21603 | 43722 | 9.4 | 9.2 | 2.06 | 2.02 |
| b01_relay_pair_ctl | 2897 | 4390 | 28178 | 37555 | 9.7 | 8.6 | 1.52 | 1.33 |
| c03_paths_k2_endpoints_ctl | 142 | 38 | 593 | 162 | 4.2 | 4.2 | 0.27 | 0.27 |

Geomean at `large` over these 11: 1.09 vs native t1; 7.24 vs native t7.

Source: openspec/changes/archive/2026-11-19-135-7-investigate-temporal-large-scaling/design.md:27-44

### 135.8 — D5 gate, scan predicate stage order (2026-11-19)
Scope: AWS (one session per host), JDK not stated, temporal medium a-family + LDBC SF0.1/SF1 + fan-out, workers 1 on CPU 2, forks not stated (LDBC SF0.1 single-fork sequential cells), interpreted base/s1/s3, native only for a01 (283.6 ms), warm (--measure-min 5s, steady medians), stable except LDBC SF0.1 (session drift noted).

| cell | s1 / base | s3 / base | notes |
|---|---|---|---|
| temporal `medium` `a`-family, round 1 (base, s1, s3) | 0.987 | 0.945 | `a01` 0.994 / 0.757 |
| temporal `medium` `a`-family, round 2 (s3, s1, base) | 0.996 | 0.964 | `a01` 0.996 / 0.754 |
| LDBC SF0.1 (base, s1, s3) | 0.908 | 0.941 | sequential cells, see below |
| LDBC SF1 (s3, base) | - | 0.955 | q07 0.67, q11 0.82, q26 0.90; none above 1.1 |
| fan-out (base, s3) | - | 0.984 | |

Source: openspec/changes/archive/2026-11-19-135-8-order-scan-predicates-by-selectivity/design.md:190-196

### 135.9 — what a warm q03h execution builds (2026-11-19)
Scope: laptop, JDK not stated, LDBC SF0.1 q03h, workers 1, local async-profiler cpu at 100 us plus temporary per-operator probe, interpreted, no native, warm (median 0.087-0.102 ms), laptop.

| part of the build | share of worker time | owners per execution | kind |
|---|---|---|---|
| zeroing fresh vector buffers (`ValueVector.allocateAll` to `unsafe_setmemory`) | about 9.8 % | - | retainable (vectors) |
| vector allocation bookkeeping (owners, `MemoryScope.register`, leases, layouts) | about 3 % | 25 (1 result-set chunk group, 3 + 1 + 2 + 11 + 1 + 7 by operator) | retainable (vectors) |
| storage scan states (`NodeTable.scan`, `RelTable.scan`, `PagePins`, index read context) | about 4.5 % | - | per execution (pins and snapshot state must not be retained, D2) |
| expression evaluators (`ExpressionEvaluators.build`) | about 1.9 % | - | retainable (no native memory) |
| other object construction (local states, `StreamingState`, profile, worker context) | the rest, about 15 % | - | rebuildable cheaply, or retained with the state |

Source: openspec/changes/archive/2026-11-19-135-9-retain-worker-state-across-executions/design.md:94-100

### 135.9 — D4 gate second run, retained chunks (2026-11-19)
Scope: AWS host A (3 forks per query and tree) and single forks on B/C, JDK not stated, LDBC SF0.1/SF1 and attribution set, workers 1, interpreted base (after 135.8) vs change, no native, warm (135.8.1 runner: 3 s quiet span, warm-up min 20 s, steady medians), stable.

| cell | change / base | notes |
|---|---|---|
| attribution set SF0.1, round 1 (base first) | 0.932 | q03 0.784, q03h 0.687, q09 0.999, q30 1.114 |
| attribution set SF0.1, round 2 (change first) | 0.879 | q03 0.731, q03h 0.666, q09 0.933 |
| attribution set SF1 | 0.959 | q03 0.588, q09 0.977, q19 1.333 (fork state, below) |
| LDBC SF0.1, one fork | 0.991 | q03 0.797 |
| LDBC SF1, one fork | 0.987 | q03 0.630, q08 0.771, q21 1.117 (q21 0.96-0.98 in the attribution sets), every other query within 0.9-1.1 |

Source: openspec/changes/archive/2026-11-19-135-9-retain-worker-state-across-executions/design.md:194-200

### 135.13 — typed medium ratio to native per shape after top-k/aggregate loop cuts (2026-11-20)
Scope: AWS c7i.4xlarge host C, JDK not stated, typed medium (62 queries), workers 1, forks not stated (135.10 kit), interpreted vs native, native version not stated, warm (steady-state windows), noisy cross-session (135.11 column another session; drift up to ~9 %).

| shape | 135.11 | run 1 | run 2 |
|---|---|---|---|
| top-k | 2.73 | 1.50 | **1.34** |
| aggregation | 1.13 | 1.00 | 1.01 |
| grouping | 1.23 | 1.21 | 1.20 |
| distinct | 0.58 | 0.54 | 0.58 |
| scan / filter-10 / expr / extend | 1.47 / 2.08 / 1.73 / 0.63 | 1.37 / 2.26 / 1.84 / 0.60 | 1.34 / 2.20 / 1.81 / 0.61 |
| all 62 | 1.37 | - | **1.21** |

Source: openspec/changes/archive/2026-11-20-135-13-cut-hash-aggregate-and-top-k-loop-instructions/design.md:114-121

### 135.13 — instructions per input row vs native (2026-11-20)
Scope: AWS host A, JDK not stated, typed medium, workers 1 on CPU 2, instructions.py (perf counters), interpreted HEAD 573f116b vs change, native version not stated, warm, stable (counter-based; d-topk re-measured with branch-free normalization).

| query | native | HEAD | change | IPC HEAD / change |
|---|---|---|---|---|
| `d-topk` | 16.3 | 182.0 | 48.9 | 3.42 / 4.17 |
| `dt-topk` | 24.4 | 122.1 | 53.3 | 5.36 / 4.98 |
| `i64-topk` | 34.0 | 205.6 | 59.6 | 5.80 / 5.12 |
| `i32-topk` | 27.1 | 119.9 | 53.6 | 5.46 / 5.04 |
| `u8-agg` | 24.2 | 79.2 | 59.9 | 5.20 / 4.73 |
| `dt-agg` | 31.5 | 93.1 | 77.7 | 5.20 / 4.71 |
| `d-group` | 260.9 | 567.5 | 427.1 | 5.65 / 4.91 |
| `ts-group` | 224.5 | 519.8 | 468.2 | 5.71 / 5.50 |
| `u8-group` | 210.3 | 444.8 | 437.9 | 5.69 / 5.61 |
| `u8-distinct` | 147.9 | 162.8 | 152.8 | 4.67 / 4.71 |

Source: openspec/changes/archive/2026-11-20-135-13-cut-hash-aggregate-and-top-k-loop-instructions/design.md:141-152

### 135.14 — integer MIN/MAX batch extreme, typed medium aggregation (2026-11-20)
Scope: AWS c7i.4xlarge host C, JDK not stated, typed medium (62 queries), workers 1, forks not stated (135.10 kit), interpreted vs native, native version not stated, warm (steady-state windows), noisy cross-session (135.13 column another session on the same host).

| query | 135.13 | 135.14 |
|---|---|---|
| `u8-agg` | 2.26 | **1.61** |
| `dt-agg` | 1.94 | **1.12** |
| `ts-agg` | 1.50 | **1.29** |
| `i32-agg` | 0.48 | 0.32 |
| `i64-agg` | 0.51 | 0.47 |
| `d-agg` (floating, unchanged path) | 1.22 | 1.21 |
| aggregation geomean | 1.01 | **0.81** |
| all 62 queries | 1.21 | 1.14 |

Source: openspec/changes/archive/2026-11-20-135-14-reduce-integer-min-max-over-contiguous-batches/design.md:44-53

### 135.24 — full `check` wall time with serial allocation tests (2026-11-20)
Scope: AWS c7i.4xlarge instance A (16 vCPU), JDK not stated, clean tree, no build cache, `./gradlew check --no-daemon --continue --no-build-cache --profile`, back to back on one host, one run per tree, stable (laptop 19 min runs declared non-evidence).

| Tree | Wall time | `main:test` | Sum of `allocationTest` | Failures |
|---|---|---|---|---|
| HEAD (`git archive HEAD`) | 16 m 37 s | 826 s | — | `checkDatasetManifest` (pre-existing LSQB pin); `pythonTest` (the host's Python environment); `HashJoinPartitionTest`, `KernelJitStabilityTest` (load) |
| change, allocation tests after every module's `test` | 28 m 5 s | 850 s | 654 s | `checkDatasetManifest`; `pythonTest` (host environment) |
| change, allocation tests after their own module's `test` (kept) | 17 m 26 s | 827 s | 647 s | `checkDatasetManifest`; `pythonTest` (host environment) |

Source: openspec/changes/archive/2026-11-20-135-24-spec-and-test-hygiene/design.md:317-335

### 135.18 — same-host A/B of operand reads in loops (2026-11-21)
Scope: AWS c7i.4xlarge, JDK not stated, typed `medium` cells, 1 worker pinned to one CPU, 2 forks per run, order HEAD/change/change/HEAD, interpreted, 20-60 s warm-up, 5-60 s measured window, native not in this table, warm, stable (HEAD fork spread 198-263 ms on group cells).

| Query | Change / HEAD |
|---|---|
| `es-extend` | 0.880 |
| `ex-extend` | 0.966 |
| `d-group` | 0.992 |
| `i32-group` | 1.016 |
| `ew-extend` | 1.024 |
| `u8-group` | 1.028 |
| `i64-group` | 1.033 |
| geometric mean | 0.990 |

Source: openspec/changes/archive/2026-11-21-135-18-read-kernel-operands-outside-definitions/design.md:115-133

### 135.19 — hot-method splits, first round (2026-11-21)
Scope: AWS c7i.4xlarge, JDK not stated, one host, before/change/change/before, JMH `smoke` preset with GC profiler (median of runs); LSQB q9 interpreted at 1 and 4 workers, two forks; scale not stated; smoke.

| Case | Change / before |
|---|---|
| `FloatingMinMaxBenchmark.offerBatch` `perRow`, `DOUBLE`/`FLOAT` x `MIN`/`MAX` | 0.75-0.79 (geo 0.768) |
| `OneEntryMinMaxBenchmark` `MAX` `INT32`/`INT64`/`DOUBLE`, `MIN` `DOUBLE` | 0.76-0.89 |
| `OneEntryMinMaxBenchmark` `MIN` `INT32` / `INT64` | 1.199 / 1.171 |
| LSQB `lsqb-q9` (`CountAntiEdgeChain`), interpreted, 1 and 4 workers, two forks | 0.513 at both (250 to 128 ms; identical checksums) |

Second round after the MIN fix: `OneEntryMinMaxBenchmark` geo 0.808; third round `NestedCompareBenchmark` INT64 0.74, DOUBLE 0.77, INT32 1.04.
Source: openspec/changes/archive/2026-11-21-135-19-budget-hot-method-size/design.md:60-86

### 135.20 — arena census before regions, LDBC SF0.1 (2026-11-21)
Scope: laptop, JDK not stated, LDBC SF0.1 30-query set, interpreted, Java `QueryResult` drain with reused prepared statement, counts deterministic and identical at 1 and 4 workers, native n/a, laptop (counts, not timings).

Shared-arena closes per execution:

| query | rows | execution region | region growth | client result | total |
|---|---|---|---|---|---|
| q01-q07, q09, q10 | 0 | 1 | 0 | 0 | 1 |
| q08, q12-q16, q18, q20 | 1 | 1 | 0 | 2 | 3 |
| q11 | 1 | 1 | 1 | 1 | 3 |
| q17, q19 | 1 | 1 | 0 | 1 | 2 |
| q21-q29 | 1 | 1 | 0 | 3 | 4 |
| q30 | 1 | 1 | 20 | 3 | 24 |

Export path (ClientSession, Arrow C stream drain, fresh prepare per execution), closes per execution:

| query | workers | batches | rows | result owner | result grown | total |
|---|---|---|---|---|---|---|
| q19 | 1, 4 | 1 | 1 | 1 | 0 | 2 |
| q20 | 1, 4 | 1 | 1 | 2 | 0 | 3 |
| 1 000 rows, 2 columns | 1, 4 | 1 | 1 000 | 1 | 1 | 3 |
| 100 000 rows, ID and string | 1 | 7 | 100 000 | 31 | 16 | 48 |
| 100 000 rows, ID and string | 4 | 8.15 | 100 000 | 24.75 | 64 | 89.75 |
| 100 000 rows, one INT64 | 1 | 7 | 100 000 | 14 | 6 | 21 |
| 100 000 rows, one INT64 | 4 | 8.05 | 100 000 | 16.1 | 23.9 | 41 |

After the change: 1 `CLIENT_RESULTS` close and 0 owner arenas per execution for both a one-row lookup and the 100,000-row export.
Source: openspec/changes/archive/2026-11-21-135-20-group-buffer-lifetimes-into-regions/design.md:11-54, 96-100

### 135.20 — execution high-water cost of growth in the region (2026-11-21)
Scope: laptop, JDK not stated, LDBC SF0.1, `--memory-budget 8g`, 20 runs, interpreted, 1 and 4 workers, A = without, B = with the growth rule, native n/a, laptop.

| query | workers | execution closes A -> B | closed-but-unreleased high-water A -> B | `EXECUTION` high-water A -> B |
|---|---|---|---|---|
| q30 | 1 | 21 -> 1 | 11.1 -> 27.4 MB | 19.9 -> 28.6 MB (+43 %) |
| q30 | 4 | 21 -> 1 | 12.9 -> 29.1 MB | 22.3 -> 30.7 MB (+38 %) |
| q11 | 1, 4 | 2 -> 1 | 1.61 -> 1.75 MB | unchanged (2.1 / 4.2 MB) |
| others | 1, 4 | 1 -> 1 | unchanged | unchanged |

Source: openspec/changes/archive/2026-11-21-135-20-group-buffer-lifetimes-into-regions/design.md:152-167

### 135.20 — region gate, deep idle on and off (2026-11-21)
Scope: AWS c7i.4xlarge, JDK not stated, LDBC 30-query set SF0.1 and SF1, 1 and 4 workers, interpreted, order before/change/change/before on one host, first table one fork per run (10-30 s warm-up, 3-20 s window) with deep idle states ENABLED (noisy: C6 exit ~190 us); second table SF1 4 workers, two forks per run, C1E/C6 disabled (stable); native in session but not in these tables.

| Cells | Change / before (geometric mean) |
|---|---|
| SF0.1, 1 worker | 0.983 |
| SF0.1, 4 workers | 0.829 |
| SF1, 1 worker | 0.903 (q09 341 to 235 us, q03 about 116-293 to 82 us) |
| SF1, 4 workers | 0.946 |

(First run with idle states on: q29 SF0.1 t1 +15 % before the 4 KiB first chunk; q09 SF1 t4 2.3x, 550 to 1,250 us; three-tree isolation 603 / 1,278 / 588 us.)

| Query | Before | Change | Per-owner results | Change / before |
|---|---|---|---|---|
| q03 | 91 us | 92 us | 92 us | 1.011 |
| q09 | 280 us | 205 us | 281 us | 0.732 |
| q29 | 246 us | 224 us | 245 us | 0.911 |
| q11, q19, q20 | | | | 0.985-1.003 |

Source: openspec/changes/archive/2026-11-21-135-20-group-buffer-lifetimes-into-regions/design.md:194-231

### 135.16 — generated extend predicate kernel, first gate (2026-11-22)
Scope: AWS c7i.4xlarge, JDK not stated, temporal medium, typed extend (depth ladder ed1-ed8, about 10 % kept), fan-out; 1 worker pinned, C1E/C6 disabled, interpreted and eager in one runner invocation per cell, two forks, native in the same session (v0.22.1), warm, stable. Ratio eager / interpreted, before the D4 cuts.

| Cells | Geo | Notable |
|---|---|---|
| temporal medium (16) | 0.87 | a01 1.094, a02 1.241, a06 0.642, a08 0.831 |
| typed extend (8) | 0.90 | ed1 0.854, ed4 0.756, ed8 0.750 |
| fan-out (24) | 1.03 | d0004-filter-10 1.769, d0016-filter-10 1.209 |

Attribution: frame binding 0.13-0.26 us per window (at most 1.7 % of the extend); stage call at most 0.035 us per window; generated filter cost 1.1 ns/row at 2.5 % kept vs 4.5 ns at about 45 %. Re-gate after cuts (same rules): temporal medium 0.822 (a06 0.611, a06_ctl 0.443, a08_ctl 0.666), typed extend 0.914, fan-out 0.986; LDBC SF0.1/SF1 change/before 0.99-1.05, 0.98-1.03 over fast-state forks.
Source: openspec/changes/archive/2026-11-22-135-16-investigate-extend-kernel-binding-cost/design.md:29-71

### 135.21 — fused decode in extend predicates (2026-11-22)
Scope: AWS c7i.4xlarge, JDK not stated, 1 worker pinned, C1E/C6 disabled, two forks per run, levels off/L1/L2/L2/L1/off (temporal large one run per level), off interpreted+eager in one invocation, L1/L2 eager, native not in table, warm, checksums equal; temporal large noisy (single run).

| Cells | L1 / eager | L2 / eager | Eager / interpreted |
|---|---|---|---|
| temporal medium (17, incl. AML a09/a10) | 1.005 | 1.077 | 0.792 |
| temporal large (17, one run per level) | 0.983 | 1.008 | 0.817 |
| typed extend (8, incl. depth ladder) | 1.035 | 1.143 | 0.907 |
| fan-out `filter-10` (6) | 1.075 | 1.294 | 0.951 |

L2 worst: 2.05 on `d1024-filter-10`, 1.33 on `ed8-extend`. `a10_aml_case_score` eager 0.285 of interpreted. JMH perfasm inconclusive.
Source: openspec/changes/archive/2026-11-22-135-21-spike-fused-decode-in-extend/design.md:21-40

### 135.22 — compile cost, backend, vector flavors and trigger policies (2026-11-22)
Scope: AWS c7i.4xlarge, JDK 25 (hidden-class naming), 1 worker pinned, C1E/C6 disabled, one runner invocation per configuration with two forks, one round; typed `large` ran six of nine configurations; LDBC SF1 carries about +-10 % from two-state forks (noisy); native not in table; compile cost measured cold.

Compile cost (typed medium, one region per query, cold): Janino 120-170 ms per region, ClassFile 13-20 ms; C2 of the generated class 50-140 ms either backend; break-even 25,000-100,000 batches (`d-expr` 32,600, `ed4-extend` 25,400, `dt-expr` 101,000); negative gain for nullable `DOUBLE +`, `d-filter-10`, `dec18-expr`.

| Cells | Eager / interpreted | ClassFile / eager | Vector / eager | Adaptive (batches, time 200 ms, cost) / interpreted |
|---|---|---|---|---|
| temporal medium (20) | 0.799 | 0.996 | 0.989 | 0.800, 0.800, 0.796 |
| typed medium (25) | 0.965 | 1.013 | 0.957 | 0.982, 0.983, 0.990 |
| typed large (25) | 0.953 | 1.024 | 0.919 | 0.942, 0.939, 0.945 |
| LDBC SF1 (30) | 1.143 | 0.976 | 0.965 | 1.245, 1.088, 1.191 |

Typed large first execution vs interpreted: 1.102 (batch constant), 1.034 (measured time). JMH `CompileCostBenchmark` grid (9 shapes x nulls 0/10 x ALL/BITMASK-50, vs interpreter): Janino 0.868, ClassFile 0.877, Janino + vector flavors 0.651; compares 0.66, nullable INT64 + 0.44, scalar generated DOUBLE + 1.55, its vector flavor 1.02.
Source: openspec/changes/archive/2026-11-22-135-22-spike-compile-cost-and-tiering/design.md:22-49

### 135.23 — execution vector capacity sweep (2026-11-22)
Scope: AWS c7i.4xlarge, JDK not stated, interpreted, 1 worker pinned (4 workers at 2,048 and 16,384 for LDBC), two forks per run, C1E/C6 disabled, native v0.22.1 in the same session, one run per capacity in order 2,048, 16,384, 1,024, 4,096, 8,192; warm; checksums equal; stable but single run per capacity. Geomean time vs 2,048 (heap allocated per execution in brackets).

| Cells | 1,024 | 4,096 | 8,192 | 16,384 |
|---|---|---|---|---|
| LDBC SF1, 15 heavier queries, 1 worker | 0.857 (0.95) | 1.250 (1.10) | 1.378 (1.29) | 1.714 (1.57) |
| LDBC SF1, 4 workers | | | | 1.791 (1.64) |
| LDBC SF0.1, 30 queries, 1 worker | 0.935 (0.94) | 1.141 (1.08) | 1.394 (1.24) | 1.796 (1.50) |
| LDBC SF0.1, 4 workers | | | | 1.806 (1.49) |
| typed medium core, 20 cells | 1.057 (1.19) | 0.972 (0.90) | 0.968 (0.95) | 0.957 (1.16) |
| temporal medium, 20 queries | 1.051 (0.86) | 1.011 (1.25) | 1.024 (1.76) | 1.038 (2.71) |
| fan-out, 24 queries | 0.978 (0.94) | | | 0.947 (1.82) |

Peak RSS moved at most 5 %. At 2,048 vs native: LDBC SF1 1.78, SF0.1 1.73 at 1 worker (1.03 and 0.74 at 4), typed 1.03, temporal 0.52, fan-out 1.89. Worst LDBC cells at 16,384 3-4.8x (q17, q19, q10); at 1,024 q11 0.51, q21 0.49.
Source: openspec/changes/archive/2026-11-23-135-23-spike-execution-vector-capacity/design.md:51-75

### 144 — native v0.22.1 vs Spark 4.0.1 INTERVAL behaviour probe (2026-11-23)
Scope: host not stated, JDK not stated, scale n/a (probe queries), workers n/a, forks n/a, mode n/a, native v0.22.1 released CLI and Spark 4.0.1, warm/cold n/a, noise n/a (functional facts).

| Question | Native `v0.22.1` | Spark 4.0.1 |
|---|---|---|
| `1 month = 30 days` | false, and `<` is true in both directions (`interval_t.cpp:30-44`) | year-month and day-time do not compare; calendar intervals are not comparable |
| `29 days 24 hours` vs `1 month` | `<` true: `normalizeIntervalEntries` (`interval_t.cpp:340`) never carries days into months | not comparable |
| `1 month`, `30 days`, `720 hours` in DISTINCT / GROUP BY | 3 groups (field-wise) | `count(DISTINCT)` over `1 month`, `30 days` is 2; `24 hours` and `1 day` are one value within day-time |
| `ORDER BY`, `MIN`, `MAX` | follow the contradictory order | not supported on calendar intervals; day-time orders by duration |
| `INTERVAL * 2` | binder error | supported |
| `INTERVAL / 2` | cascade; `1 month 1 day / 2 = 15 days 12:00:00` | calendar `(1 month 1 day) / 2` prints `12 hours`, so its cascade differs |
| `/ -1`, negative dividend | wrong (`3 days / -1 = 00:00:00`; `-1 month / 3` wraps) because the divisor is `uint64_t` (`interval_t.cpp:71`) | correct on day-time |
| `/ 0` | process crash, SIGFPE (rc 136) | `INTERVAL_DIVIDED_BY_ZERO` |
| `micros` overflow in `+` | crash, SIGSEGV (rc 139) | `INTERVAL_ARITHMETIC_OVERFLOW` |
| `days` overflow in `+` | wraps to `-2147483648 days` | error |
| `DATE + INTERVAL` | clamps to the month end; micros truncate to days | clamps; a sub-day interval yields a `TIMESTAMP` |
| Day count overflow | wraps to a BC date | not established: the probe's error came from the Python client's `datetime` |
| Arrow format | `tDu`, which cannot hold months and days | calendar maps to `Interval(MONTH_DAY_NANO)`, day-time to `Duration(MICROSECOND)` |
| Storage | value-bearing segments uncompressed only; an empty nested child chunk is `CONSTANT` with zero values and zero pages (`column_chunk_data.cpp:360`, `column_chunk_metadata.cpp:62`); placeholder statistics 0 and `UINT64_MAX` (`column_chunk_metadata.cpp:60`, `:92`; `compression.cpp:1323`) | n/a |
| Primary key | rejected: `Invalid primary key column type INTERVAL` | n/a |

Source: openspec/changes/archive/2026-11-23-144-add-interval-type/design.md:96-112

### 145.1 — bound-side owned extend predicates, change / HEAD and vs native (2026-11-24)
Scope: AWS 2x c7i.4xlarge, JDK not stated, temporal medium, 1 worker pinned, 2 forks per round, rounds HEAD/change/change/HEAD (HEAD `9229e160`), interpreted and eager, native v0.22.1 once, warm, C1E/C6 disabled; noise: same HEAD jar drifted 3.7-5.9 % between rounds on b01/b02 (stable within that drift).

| Query | Interpreted | Eager | Eager / native (HEAD -> change) |
|---|---|---|---|
| a05_velocity_7d | 0.973 | **0.880** | 0.85 -> 0.74 |
| a05_velocity_7d_ctl | 0.974 | 1.003 | 1.17 -> 1.18 |
| b01_relay_pair | 1.041 | 1.053 | 0.84 -> 0.88 |
| b01_relay_pair_ctl | 1.050 | 1.073 | 0.84 -> 0.91 |
| b02_fan_in_window | 1.036 | 1.015 | 1.79 -> 1.82 |
| b02_fan_in_window_ctl | 1.011 | 1.024 | 1.05 -> 1.07 |

Source: openspec/changes/archive/2026-11-24-145-1-add-relation-predicates-to-extends/design.md:173-193

### 149 — temporal adjacency gate, session 1 medium, T = 0.5, divisor 8 (2026-11-26)
Scope: AWS c7i.4xlarge hosts A (a01-a04) and B (a05-a08), JDK not stated, temporal medium (10M edges), 1 worker on one CPU, 2 forks per round, rounds off/auto/auto/off, interpreted and eager, native v0.22.1 once same host and session, warm, C1E/C6 disabled; stable (off-round drift median 1 %, max 5 %; a06 control interpreted 15 % labelled noisy).

| Query | `auto`/`off` interpreted | `auto`/`off` eager | `auto`/native |
|---|---|---|---|
| a01 (2 days, about 0.5 % of edges) | 0.775 | 0.796 | 0.42–0.44 |
| a02 (18 days, about 10 %) | **1.168** | **1.211** | 0.63–0.64 |
| a03 (50 %) | 1.023 | 1.026 | 0.30–0.33 |
| a04 | 0.997 | 1.013 | 0.23–0.25 |
| a05 | 0.998 | 0.993 | 0.74–1.10 |
| a06 (31 days) | 1.024 | 1.020 | 0.27–0.46 |
| a07 (2 days) | 0.712 | 0.799 | 0.37–0.41 |
| a08 (31 days) | 1.025 | 1.031 | 0.42–0.52 |
| controls | 0.977–1.014 | 0.993–1.008 | — |

Source: openspec/changes/archive/2026-11-26-149-add-rebuilt-temporal-adjacency/design.md:284-314

### 149 — temporal adjacency gate, session 1 large (2026-11-26)
Scope: AWS c7i.4xlarge host C, JDK not stated, temporal large (100M edges), 1 worker on one CPU, 2 forks per round, interpreted and eager, native v0.22.1, warm, C1E/C6 disabled; stable (same noise rule).

| Query | `auto`/`off` interpreted | `auto`/`off` eager | `auto`/native |
|---|---|---|---|
| a01 | 0.769 | 0.694 | 0.38–0.40 |
| a07 | 0.718 | 0.797 | 0.35–0.38 |
| controls | 0.993–1.001 | 0.997–1.002 | — |

Source: openspec/changes/archive/2026-11-26-149-add-rebuilt-temporal-adjacency/design.md:316-322

### 149 — temporal adjacency confirmation, session 2, T = 1/32, divisor 32 (2026-11-26)
Scope: AWS c7i.4xlarge host A only, JDK not stated, temporal medium, 1 worker on one CPU, 2 forks per round, interpreted and eager, native v0.22.1, warm, C1E/C6 disabled; stable.

| Query | `auto`/`off` interpreted | `auto`/`off` eager | `auto`/native |
|---|---|---|---|
| a01 | 0.782 | 0.838 | 0.42–0.45 |
| a02 | 1.018 | 0.992 | 0.52–0.55 |
| a06 | 1.010 | 1.004 | 0.27–0.45 |
| a07 | 0.800 | 0.835 | 0.39–0.43 |
| a08 | 1.008 | 1.005 | 0.40–0.51 |
| controls | 1.003–1.013 | 0.992–1.008 | — |

Source: openspec/changes/archive/2026-11-26-149-add-rebuilt-temporal-adjacency/design.md:330-340

### 149 — temporal adjacency first-use build cost (2026-11-26)
Scope: AWS c7i.4xlarge, JDK not stated, temporal medium and large, 1 worker, forks not stated, cold first execution (build in line), native n/a; noise not stated.

| Scale | Cold first execution, a01/a07 | Structure (`DERIVED` high water) | Peak RSS | Break-even |
|---|---|---|---|---|
| medium (10M edges) | +1.1–1.8 s | 169 MB | 448 → 634 MB | about 40 warm executions |
| large (100M edges) | +12.5–12.9 s | 1.69 GB, about 17 B per edge | 1.86 → 3.55 GB | about 40 warm executions |

Source: openspec/changes/archive/2026-11-26-149-add-rebuilt-temporal-adjacency/design.md:342-347

### 151.1 — compile time per region, Janino vs ClassFile (2026-11-26)
Scope: AWS 3x c7i.4xlarge (one workload each), JDK not stated, LDBC SF1 / temporal medium A+B / types medium core, 1 worker on one CPU, eager, cold `compileNanos` per cache miss, jars Janino `7ab36e50…` and ClassFile `b66d56d1…`, C1E/C6 disabled; stable.

| Cell set | Janino | ClassFile | Speed-up, median (min) |
|---|---|---|---|
| LDBC SF1 (25 compiled queries) | 66–153 ms | 0.5–4.1 ms | 75× (32×) |
| temporal medium A and B (22) | 42–243 ms | 0.5–4.8 ms | 83× (37×) |
| types medium core (52) | — | — | 76× (29×) |

Source: openspec/changes/archive/2026-11-26-151-1-switch-stages-to-classfile-backend/design.md:204-213

### 151.1 — steady state eager, ClassFile / Janino (2026-11-26)
Scope: AWS 3x c7i.4xlarge, JDK not stated, LDBC SF1 / temporal medium A+B / types medium core, 1 worker on one CPU, eager, rounds Janino/ClassFile/ClassFile/Janino, 2 forks per round (types 1 fork), native n/a, warm; LDBC and temporal stable, types noisy (same-backend drift median 4 %, p90 12 %, max 19 %; single-fork floor 0.94-1.13).

| Cell set | Geometric mean | Range | Notes |
|---|---|---|---|
| LDBC SF1 (30) | 0.947 | 0.571–2.155 | q05 0.57, q11 0.66, q20 0.73 faster |
| temporal medium A and B (24) | 1.005 | 0.994–1.030 | all within 5 % |
| types medium core (96) | 1.003 | 0.912–1.133 | 52 generated: 1.005; 44 without generated regions: 1.001 |

Source: openspec/changes/archive/2026-11-26-151-1-switch-stages-to-classfile-backend/design.md:215-230

### 151.1 — LDBC SF1 q12 fork-state rerun (2026-11-26)
Scope: AWS c7i.4xlarge, JDK not stated, LDBC SF1 q12, 1 worker on one CPU, 4 forks per backend in 2 rounds, eager and interpreted, warm; noisy (bimodal fork states 6.5-7 ms vs 13-17 ms, decides nothing).

| Mode | Janino fork medians (ms) | ClassFile fork medians (ms) |
|---|---|---|
| eager | 11.3, 6.7, 7.0, 15.8 / 6.7, 6.9, 7.0, 13.4 | 16.5, 15.6, 7.2, 15.3 / 15.3, 6.7, 15.6, 16.8 |
| interpreted | 6.8, 13.7, 6.5, 17.7 / 6.6, 6.9, 8.8, 6.6 | 7.2, 7.4, 6.8, 6.6 / 6.5, 6.7, 6.6, 6.5 |

Source: openspec/changes/archive/2026-11-26-151-1-switch-stages-to-classfile-backend/design.md:232-248

### 150.0 — Interpreter-only native image spike vs JVM (2026-11-26)
Scope: AWS host A c7i.4xlarge, C1E/C6 disabled; GraalVM CE 25.0.2+10.1 image vs JVM (JDK not stated); LDBC SF0.1 and SF1; workers not stated; one driver run per configuration, twice each; interpreted; native n/a; cold open/prepare/first execution plus warm medians of 50 runs; scratch `Arena.ofAuto` hack; noise smoke.

| Measure | Image SF0.1 | JVM SF0.1 | Image SF1 | JVM SF1 |
|---|---|---|---|---|
| `Database.open` | 8.7 | 252 | 15.3–15.6 | 270 |
| q01 first prepare | 40.6 | 315 | 59.0–59.5 | 325–352 |
| q01 first execution | 27.5 | 73.3 | 21.8–21.9 | 77.7–81.9 |
| q01 warm median | 1.26 | 2.37 | 3.03 | 3.27–3.34 |
| q02 warm median | 2.06 | 3.66 | 15.3 | 8.3–11.5 |
| q09 warm median | 1.31 | 1.22 | 4.06–4.31 | 1.62–1.65 |
| q20 warm median | 6.76 | 2.86 | 74.5–75.3 | 2.54–2.76 |
| q25 warm median | 0.84 | 0.69 | 4.43–4.50 | 1.14–1.52 |
| process wall time, 6 queries × 51 runs | 0.92 s | 2.12 s | 6.07–6.11 s | 2.71–2.76 s |
| peak RSS | 170 MB | 252 MB | 448–459 MB | 320–345 MB |

Times in ms unless stated. Reading: open 17–29× faster, first prepare 5–8×, first execution 3×; warm slower on every scan-heavy SF1 query (q02 1.8×, q09 2.5×, q25 4×, q20 27× not attributed).
Source: openspec/changes/archive/2026-11-27-150-0-plan-measurement-campaign/design.md:217-267

### 150.0 — Q3/Q5 warm Ladybug4j vs native (2026-11-27)
Scope: AWS 2026-11-26 14:19Z to 2026-11-27 18:11Z; hosts A/B/C c7i.4xlarge, D r7i.4xlarge (SF10), all Xeon 8488C, C1E/C6 disabled; JDK not stated (Temurin); LDBC SF1/SF10, temporal medium, fan-out, LSQB SF1; workers 1/4/8/16; 2 forks per round (phase plan); interpreted (eager in parentheses); native v0.22.1 same session, execute-only timing; warm; noise: A, C, D stable, B noisy, most single cells noisy, so geomeans over sets. Ratio = Ladybug4j / native.

| Workload | 1 worker | 4 workers | 8 workers | 16 workers |
|---|---|---|---|---|
| LDBC SF1, 30 queries | 1.55 (1.53) | 1.00 (1.00) | 0.86 (0.86) | 0.67 (0.67) |
| LDBC SF10 (D), 30 | 1.34 (1.33) | 1.10 (1.12) | 0.96 (0.97) | — |
| temporal medium class A, 30 incl. a11–a15 | 0.41 (0.32) | 0.46 (0.38) | 0.48 (0.40) | — |
| temporal medium class B, 4 | 1.48 (1.09) | 1.55 (1.13) | 1.26 (0.91) | — |
| fan-out ladder, 24 | 1.67 (1.67) | — | 1.60 (1.59) | — |
| LSQB SF1, 2 (q2, q4; the long queries dropped by the plan) | 2.0 (2.0) | — | 2.8 (2.7) | — |

Slowest everywhere: q03 (4–6×), q09 (3.3–3.8×), q17 and q19 (about 3–4×), SF1 and SF10, every worker count. Best configuration (chosen per query, confirmed on fresh forks): LDBC SF1 0.90, fan-out 1.59, LSQB 2.75; most LDBC choices interpreted with capacity 1,024 at 1–4 workers, or eager at 8–16.
Source: openspec/changes/archive/2026-11-27-150-0-plan-measurement-campaign/design.md:375-419

### 150.0 — Temporal large (100M edges), eager vs native (2026-11-27)
Scope: AWS host C c7i.4xlarge, C1E/C6 disabled; JDK not stated; temporal large; workers 1 and 8; forks not stated; eager; native v0.22.1 same session; warm; raw results (report omits this dataset); noise not stated (host C stable).

| Queries | 1 worker | 8 workers |
|---|---|---|
| a01, a07, a15 | 0.34–0.38 | 0.45–0.48 |
| a11 (1 %) | 0.64 | 0.68 |
| a12–a14 (0.1 % and below) | 0.91–0.95 | 0.98–1.07 |
| controls | 0.06–0.20 | 0.06–0.20 |

Source: openspec/changes/archive/2026-11-27-150-0-plan-measurement-campaign/design.md:404-413

### 150.0 — Q4 compiled vs interpreted (2026-11-27)
Scope: as Q3/Q5 (AWS hosts A-D, C1E/C6 off, JDK not stated); eager / interpreted geomean per set; same build; no native; warm; noise: B noisy, others stable.

| Workload | Eager / interpreted |
|---|---|
| LDBC SF1 (all worker counts) | 0.99–1.00 |
| LDBC SF10 | 1.00–1.02 |
| LSQB | 0.97–1.00 |
| fan-out | 0.99–1.00 |
| temporal medium class A | 0.78 (1 worker), 0.84 (4 and 8) |
| temporal medium class B | 0.72–0.74 |
| types-medium filters (Q7 crossover, 1 worker) | 1.03 |

Types-medium filters: eager 0.97 at best (50 % string filters), 1.17–1.18 at worst (10 % DOUBLE, TIMESTAMP, DECIMAL(18)). Adaptive within ±0.02 of eager, except temporal B at 1 worker (1.23, late tier-up).
Source: openspec/changes/archive/2026-11-27-150-0-plan-measurement-campaign/design.md:421-438

### 150.0 — Q1 startup and cold start (2026-11-27)
Scope: AWS host A c7i.4xlarge, C1E/C6 off; JDK not stated (JDK 25 AOT cache); LDBC SF1; base 4 workers, default heap, G1, warm page cache; medians over 20 cold processes per query; adaptive/interpreted not split in the table; native v0.22.1; cold; noise stable (host A).

| Configuration | LDBC SF1 spawn-to-exit | Native | Ratio | Dominant phases (ms) |
|---|---|---|---|---|
| base, 4 workers | 1,107 ms | 164 ms | 6.8 | JVM to open 277, open 162, prepare 327, first execution 271 |
| 1 worker | 2,694 ms | 164 ms | 16.4 | prepare 873, first execution 627 (C1/C2 share the CPU) |
| 8 or 16 workers | 1,101–1,109 ms | 164 ms | 6.7–6.8 | as base |
| `-Xmx2g`, `8g`, `16g`, Parallel GC | 1,117–1,120 ms | | 6.8 | no effect |
| ZGC | 1,266 ms | | 7.7 | JVM start +105 |
| CDS off | 1,187 ms | | 7.2 | JVM start +59 |
| `AlwaysPreTouch` (8 GiB) | 1,158 ms | | 7.1 | JVM start +50 |
| JDK AOT cache, trained | 762 ms | | 4.7 | open 114, prepare 222, first execution 115 |
| page cache dropped | 1,968 ms | 1,725 ms | 1.1 | I/O dominates both |

Temporal medium: 8.7× (4,484 vs 514 ms; first execution about 3.3 s); 4.0 s with the AOT cache; 2.3× with a cold page cache. SF0.1 as SF1. Break-even (`--series 200`, 3 forks, 4 workers): temporal medium class A repaid within 200 executions for 19/30 (adaptive) and 17/30 (interpreted), median about 12 executions; LDBC SF1 never for 29/30 (series medians; kit gap).
Source: openspec/changes/archive/2026-11-27-150-0-plan-measurement-campaign/design.md:440-461

### 150.0 — Q8 class C before change 150 (2026-11-27)
Scope: AWS host C c7i.4xlarge, C1E/C6 off; JDK not stated; temporal medium; 1 worker; forks capped at 600 s; mode not stated; native v0.22.1 same session (length 2 takes 91 s); warm; noise stable (host C).

| Form | Ladybug4j / native |
|---|---|
| plain enumeration (controls, lengths 2–4) | 0.20–0.29: Ladybug4j 3.5–5× faster |
| time-respecting `all(...)` existence and count, length 2 | Ladybug4j timeout at 600 s, so at least 6.6× slower |
| same, lengths 3 and 4 | both engines time out |
| endpoint forms (`a.id < 1000`) | 10.1–21.4× slower (5.2–9.2 s against 0.25–0.88 s) |

Temporal large class C (native, 8 workers): length-2 controls 480–488 s; predicate forms time out.
Source: openspec/changes/archive/2026-11-27-150-0-plan-measurement-campaign/design.md:494-507

### 150.0 — Q11 execution vector capacity on LDBC SF1 vs 2,048 (2026-11-27)
Scope: AWS host B c7i.4xlarge, C1E/C6 off; JDK not stated; LDBC SF1; 1 and 4 workers; forks not stated; mode not stated (in-phase 2,048 cell as comparator); no native; warm; noise: noisy (host B). Fan-out sweep dropped.

| Capacity | 1 worker | 4 workers |
|---|---|---|
| 1,024 | 0.94 | 0.95 |
| 4,096 | 1.16 | 1.12 |
| 8,192 | 1.37 | 1.33 |

Per-query oracle picks 1,024 for 45 of 60 cells.
Source: openspec/changes/archive/2026-11-27-150-0-plan-measurement-campaign/design.md:514-522

### 150.0 — Other results Q2, Q6, Q7, Q9, Q10, Q12-Q17 (2026-11-27)
Scope: as above (AWS A-D, Xeon 8488C, C1E/C6 off, JDK not stated, native v0.22.1 same session); per-item scope inline; noise: B noisy, A/C/D stable; single-query figures indicative only.

- Q2 native image (host D, GraalVM CE 25.0.2, no `-H:+VectorAPISupport` since it segfaults in `AsciiVectorKernels.confirmEncoding`, 2 rounds): LDBC SF1 30 queries open 17 vs 308 ms, warm 7.4× slower (geomean); temporal medium class A warm about 41× slower, image run cut at its 87-minute bound while the JVM took 7 minutes.
- Q6 LDBC SF10 (host D): interpreted / native 1.34 (1 worker), 1.10–1.11 (4), 0.96 (8); codegen 1.00–1.02 vs interpreted, except q12 eager 1.27–1.61; database 6.3 GB.
- Q7 Graal as JIT (CE 25.0.2 vs Temurin C2): LDBC SF1 1.25–1.27 (1 and 8 workers, interpreted and adaptive); temporal class A core 1.39.
- Q7 load mode, 8 workers: LDBC SF1 throughput 0.55–0.72 of native (155–344 vs 285–485 executions/s at 1, 4, 16 clients); p50 about 0.6 vs 1.0 ms at 1 client, worst p99 2×. Temporal medium 3.4× native at 1 client; native timed out at 4 and 16 clients.
- Q7 memory pressure: budgets 4 GiB, 1 GiB, 512 MiB on LDBC SF1, 4 workers: 0.99–1.00 (working set fits below 512 MiB).
- Q7 AVX2 vs AVX-512: 1.03 (LDBC SF1), 1.04 (types medium; worst 1.33).
- Q9 compile time per region (ClassFile): median 0.76–0.83 ms on every dataset; cold first batch eager / interpreted 0.96.
- Q10 `codegen.adaptiveBatchThreshold` vs 10,000: 1,000 gives 1.004, 100,000 gives 1.011 (worst 1.45).
- Q12/Q14 async-profiler CPU shares, 1 worker: storage decode temporal class A 33–52 % (a01, a07, a08, a11–a15), 10–17 % (a09, a10); types medium string scans/filters 55–82 %; LDBC SF1 4–58 % (q05 58 %). Temporal adjacency 7–8 % on a01, a07, a15. String kernels 25–29 % on types medium string filters, 16.5 % on LDBC q05, at most 6.5 % elsewhere in LDBC.
- Q13 b01/b02 adaptive / native: b01 0.94–0.98; b02 2.03 at 1 worker.
- Q15/Q16: q03 SF1 1 worker 0.086 vs native 0.020 ms (4.3×), single profiled execution about 13–52 % in `QUERY_PRIMARY_KEY_LOOKUP` vs 8–31 % in `SCAN_REL_TABLE`; q03h 1.1 ms execution, 10 ms prepare; prepare 3.5–17 ms per query (q07 17 ms).
- Q17 q12 fork states (host A, 16 forks per mode): interpreted 6.37–6.86 ms, eager 6.47–6.92 ms, no slow fork; 151.1's 10-of-12 slow eager forks did not reproduce.

Source: openspec/changes/archive/2026-11-27-150-0-plan-measurement-campaign/design.md:463-550

### 150 — Time-respecting rewrite gate, class C (2026-11-28)
Scope: AWS 2026-11-27/28, c7i.4xlarge host C (Ladybug4j) and host B (native, same type, same hour, in parallel), C1E/C6 disabled; JDK not stated; temporal medium (1 M accounts, 10 M transfers); one worker on one CPU, 2 forks per mode, 8 workers one fork; interpreted/eager/adaptive; native v0.22.1; warm medians; forks capped at 600 s; noise not stated. Checksums equal where native finished.

| Query | interpreted | eager | adaptive | 8 workers | native | interpreted / native |
|---|---|---|---|---|---|---|
| c01 k2 exists | 10,597 ms | 10,494 | 10,556 | 11,049 | 95,400 | 0.111 |
| c02 k2 count | 10,500 | 10,428 | 10,562 | 10,931 | 94,503 | 0.111 |
| c03 k2 endpoints | 20.8 | 19.1 | 24.1 | 24.2 | 264.8 | 0.079 |
| c04 k3 exists | 10,673 | 10,718 | 10,588 | 10,759 | timeout | < 0.018 |
| c05 k3 count | 10,695 | 10,588 | 10,715 | 10,970 | timeout | < 0.018 |
| c06 k3 endpoints | 23.4 | 23.0 | 24.2 | 22.3 | 575.9 | 0.041 |
| c07 k4 exists | 10,956 | 10,836 | 11,016 | 10,880 | timeout | < 0.018 |
| c08 k4 count | 11,036 | 10,901 | 10,877 | 10,962 | timeout | < 0.018 |
| c09 k4 endpoints | 23.4 | 23.2 | 29.4 | 42.6 | 990.4 | 0.024 |

Native on host C after its Ladybug4j part: c01 102.0 s, c02 102.5 s (0.103–0.104); c03 291 ms, c06 575 ms, c09 998 ms. Controls: c01_ctl 11.0 s, c04_ctl 22.2 s, c07_ctl 46.5 s (the all-source forms' time is the per-source walk, not the levels).
Source: openspec/changes/archive/2026-11-28-150-add-time-respecting-paths/design.md:197-237

### 150.1 — Gate per mechanism A-D, class C (2026-12-02)
Scope: AWS host C c7i.4xlarge, 2026-12-01 22:01Z to 2026-12-02 00:33Z, C1E/C6 disabled; JDK not stated; temporal medium; one worker, two forks (8 workers column one config); interpreted (kept eager column); native v0.22.1 same session for c01-c03, c06, c09, c04/c05/c07/c08 cited from 150's session; warm medians in ms; forks capped at 600 s; endpoint cells bimodal and noisy. Checksums equal across all seven configurations.

| Query | base | +A | +B | +C | +D | kept eager | kept 8 workers | native |
|---|---|---|---|---|---|---|---|---|
| c01 k2 exists | 9,863 | 3,035 | 3,090 | 3,091 | 3,562 | 3,421 | 3,349 | 92,805 |
| c02 k2 count | 9,800 | 3,053 | 3,012 | 3,025 | 3,504 | 3,427 | 3,252 | 93,686 |
| c03 k2 endpoints | 21.0 | 23.4 | 26.2 | 11.4 | 20.7 | 17.3 | 17.3 | 266.1 |
| c04 k3 exists | 9,973 | 3,207 | 3,083 | 3,161 | 3,445 | 3,205 | 3,295 | > 600 s (150) |
| c05 k3 count | 9,906 | 3,169 | 3,126 | 3,396 | 3,563 | 3,257 | 3,227 | > 600 s (150) |
| c06 k3 endpoints | 20.7 | 11.4 | 11.6 | 15.6 | 13.2 | 13.8 | 13.2 | 525.1 |
| c07 k4 exists | 9,919 | 3,263 | 3,055 | 3,490 | 3,515 | 3,215 | 3,240 | > 600 s (150) |
| c08 k4 count | 9,940 | 3,134 | 3,127 | 3,441 | 3,434 | 3,257 | 3,519 | > 600 s (150) |
| c09 k4 endpoints | 17.8 | 13.9 | 11.7 | 13.2 | 15.7 | 19.1 | 13.1 | 915.2 |

| Mechanism | geomean | worst query | long queries only | verdict |
|---|---|---|---|---|
| A source batches | 0.429 | c03 1.113 | 0.31–0.33 | **kept** |
| B result forms | 0.978 | c03 1.121 | c01 1.018, c04 0.961, c07 0.936 | **loses** |
| C dominance | 0.958 | c06 1.344 | c01 1.000, c04 1.025, c07 1.142 | **loses** |
| D ordered steps | 1.122 | c03 1.820 | 0.998–1.159 | **loses** |

Keep rule (D8): geomean vs previous configuration <= 0.95 over changed queries and no query > 1.05. Verdicts were overridden by the maintainer (B, C on; D opt-in; tasks.md:43); the regime gate is in the separate regime table.
Source: openspec/changes/archive/2026-12-02-150-1-time-respecting-dominance-and-step-kernel/design.md:302-342

### 150.1 — Step-kernel attribution profile (2026-12-01)
Scope: AWS host B c7i.4xlarge, 2026-12-01 22:02–22:07Z; JDK not stated; temporal medium; kept configuration (every mechanism on); interpreted; one worker; one fork per query; async-profiler 4.6 CPU sampling at 1 ms, 60–65 k samples per fork; no native; profiled timings (c02 2.79 s, c05 2.95 s, c08 3.03 s) are not gate numbers; noise smoke.

| Share of samples (inclusive) | c02 | c05 | c08 |
|---|---|---|---|
| relationship predicate (`EdgeStep.refine`) | 1.6 % | 1.6 % | 1.7 % |
| pairwise and window test (`step`, with `pairPasses` and `windowPasses`) | 1.5 % | 1.3 % | 1.5 % |
| relationship scan (`RelTableScanState.next`): decode of the neighbour and property columns | 57.1 % | 58.9 % | 59.7 % |
| level heapsort (`Level.sort` in `merge`) | 17.7 % | 18.3 % | 16.7 % |

Top leaves: `Codecs$IntegerBitpacking.unpack`/`unpackTail` (19–21 %), segment accessors, page pins.
Source: openspec/changes/archive/2026-12-02-150-1-time-respecting-dominance-and-step-kernel/design.md:346-367

### 151 — Temporal thesis report by class (2026-11-28)
Scope: assembled, no new run: AWS c7i.4xlarge, warm, geomeans over query sets, from 150.0 (Q1, Q3/Q5, Q4, Q8), 149's gate (session 2, T = 1/32) and 150's gate; JDK not stated; temporal medium (and large class A); workers 1/4/8; forks per source session; native v0.22.1 same session per source; rewrite before/after is a ratio of ratios across two sessions; single cells mostly noisy.

Class A: window and arithmetic predicates (temporal medium, 30 queries incl. a11–a15)

| | 1 worker | 4 workers | 8 workers |
|---|---|---|---|
| interpreted | 0.41 | 0.46 | 0.48 |
| eager | 0.32 | 0.38 | 0.40 |

Class B: multi-edge predicates (temporal medium, 4 queries)

| | 1 worker | 4 workers | 8 workers |
|---|---|---|---|
| interpreted | 1.48 | 1.55 | 1.26 |
| eager | 1.09 | 1.13 | 0.91 |

Class C: time-respecting paths (temporal medium, 1 worker)

| Form | Before 150 (150.0 Q8) | After 150 (150 gate) |
|---|---|---|
| plain enumeration, the controls, lengths 2–4 | 0.20–0.29 | about the same: c01_ctl 11.0 s against the predicate form's 10.6 s |
| `all(...)` exists and count, length 2 | ≥ 6.6 (Ladybug4j timeout at 600 s) | 0.111 (10.5 s against 95 s) |
| the same, lengths 3 and 4 | both engines time out | < 0.018 (10.6–11.0 s; native > 600 s) |
| endpoint forms (`a.id < 1000`), lengths 2–4 | 10.1–21.4 | 0.024–0.079 (21–23 ms against 265–990 ms) |

Ablation: class A codegen eager/interpreted 0.78 (1 worker), 0.84 (4, 8); temporal adjacency auto/off a01 0.78–0.84, a07 0.80–0.84, others 0.99–1.02; no algorithm. Class B codegen 0.72–0.74; b01 adaptive 0.94–0.98, b02 2.03 at 1 worker. Class C: algorithm >= 54× (length-2 `all(...)`), 230–420× (endpoints); codegen 0.98–1.01; no data structure; eight workers 1.00–1.04 except c09 1.8. Cold: temporal medium first execution 8.7× native (4.5 vs 0.5 s), 4.0 s with AOT cache. LDBC control: SF1 interpreted 1.55/1.00/0.86/0.67 (1/4/8/16), SF10 1.34/1.10/0.96, codegen 0.99–1.02.

Proposed outcome (awaiting the maintainer's acceptance, never accepted):
1. Advantage claimed on temporal graphs at medium and large, AWS c7i.4xlarge, warm: class A 0.32–0.48 of native (codegen earns 16–22 %, eager/interpreted 0.78–0.84; temporal adjacency about 20 % on narrow windows; rest is the interpreted extend with its build-time predicate kernel; very sparse filters at parity); class C 0.02–0.11 of native, orders of magnitude where native times out, whole gain from 150's algorithm.
2. Not claimed: class B (eager 0.91–1.13; b02 about 2.0, belongs to 159); cold start (8.7× native on temporal medium).
3. Kept: code generation on predicate-heavy temporal regions only (neutral 0.97–1.02 on LDBC, LSQB, fan-out); temporal adjacency (`AUTO`, T = 1/32); time-respecting rewrite.
4. Narrowed/follow-up: generated extend-step kernel stays reverted (135.2); 150.1 (multi-source, dominance, ordered step, generated step kernel); cold start via 150.0 follow-up 5 (JDK AOT cache).
5. H3 confirmed at medium (native 95 s at length 2, > 600 s at 3 and 4); H1 consistent with class A on full edge scans; native at parity on very sparse filters.

Source: openspec/changes/archive/2026-11-28-151-measure-temporal-thesis-gate/design.md:46-129

### 151.2 — Measured-time trigger vs batch trigger (2026-11-28)
Scope: AWS 3x c7i.4xlarge in the same hour (A LDBC SF1, B types medium/large core stride 4, C temporal medium A stride 2), C1E/C6 disabled; JDK not stated; one worker on one CPU; 2 forks; adaptive only; no native; head/base geomean of warm fork medians and of the cold process's first execution; LDBC single cells carry ±10 % two-state fork noise; noise stable-ish (geomeans).

| Workload | 200 ms warm | 200 ms first | 50 ms warm | 50 ms first | 500 ms warm | 500 ms first |
|---|---|---|---|---|---|---|
| LDBC SF1 (30) | **0.855** | 1.019 | 0.940 | 1.029 | 0.836 | 1.016 |
| types medium core (24) | 1.001 | 0.957 | 0.993 | 0.980 | 1.008 | 1.001 |
| types large core (24) | 1.002 | **0.906** | 1.003 | 0.931 | 1.003 | 0.915 |
| temporal medium A (15) | 1.000 | 0.978 | 1.000 | 0.993 | 0.991 | 0.986 |

Single LDBC queries 0.44–1.98 between budgets (q03, q11, q12, q27). 500 ms: q11 1.98, ed1-extend 1.16.
Source: openspec/changes/archive/2026-11-28-151-2-tier-regions-by-measured-time/design.md:78-102

### 151.3 — Compare-to-bitmask flavor, end to end (2026-11-28)
Scope: AWS c7i.4xlarge (A LDBC SF1, B types core stride 4, C temporal medium A + JMH), C1E/C6 disabled; JDK not stated; one worker on one CPU; 2 forks; eager; rounds vector, scalar, scalar, vector; no native; warm; drift = scalar round 2 / round 1. JMH: flavor / forced scalar on whole ALL words INT64 0.49–0.54, DATE 0.65–0.66, BITMASK 0.98–1.00 (full table in `docs/not-for-humans/kernel-decisions.md`).

| Workload | Vector / scalar | Best, worst query | Scalar drift (geomean, max) |
|---|---|---|---|
| LDBC SF1 (30) | 0.930 | q03 0.51, q19 1.28 | 0.978, 39 % |
| types medium core (24, stride 4) | 1.015 | ed1-extend 0.89, dn-scan 1.08 | 1.009, 23 % |
| types large core (24, stride 4) | 1.008 | ew-extend 0.94, i32-expr 1.06 | 0.995, 6 % |
| temporal medium A (30) | 0.973 | a12 0.86, a12 control 1.02 | 0.999, 3 % |

Source: openspec/changes/archive/2026-11-28-151-3-add-vector-flavors-to-compiled-stages/design.md:83-111

### 151.4 — Per-pipeline capacity vs fixed 2,048 (2026-11-28)
Scope: AWS c7i.4xlarge (A LDBC SF1 t1, B LDBC SF1 t4, C temporal A stride 2 / types core stride 4 / fan-out stride 2 at t1), C1E/C6 disabled; JDK not stated; 2 forks; interpreted; rounds base, head, head, base with pinned jars; no native; warm; drift = base round 2 / round 1 (LDBC drift large: noisy).

Round 1, the unnarrowed rule (1,024 for every extend and lookup pipeline):

| Workload | Workers | Head / base | Best, worst | Base drift (geomean, max) |
|---|---|---|---|---|
| LDBC SF1 (30) | 1 | 0.926 | q27 0.47, q19 1.27 | 0.924, 108 % |
| LDBC SF1 (30) | 4 | 0.966 | q19 0.68, q27 1.38 | 0.963, 62 % |
| temporal medium A (15) | 1 | **1.061** | a06 1.01, a10 1.14 | 0.997, 2 % |
| types medium core (24) | 1 | 1.005 | i32-expr 0.98, ed1-extend 1.06 | 0.998, 12 % |
| fan-out (12) | 1 | 0.989 | d1024-count 0.75, d0001-filter-10 1.16 | 0.903, 42 % |

Round 2, the narrowed rule (no extend owning rel-property predicates):

| Workload | Workers | Head / base | Best, worst | Base drift (geomean, max) |
|---|---|---|---|---|
| temporal medium A (15) | 1 | 0.997 | a07 0.96, a13 1.04 | 1.000, 14 % |
| LDBC SF1 (30) | 1 | 0.928 | q13 0.42, q27 1.42 | 1.115, 271 % |

SF0.1 and peak RSS not run.
Source: openspec/changes/archive/2026-11-28-151-4-choose-vector-capacity-per-pipeline/design.md:69-106

### 151.5 — Decode share of extend time (2026-11-27 profiles)
Scope: reuse of 150.0 Q12 collapsed stacks: AWS c7i.4xlarge, one worker pinned, C1E/C6 disabled; JDK not stated; temporal medium; one profile per cell (no second run, no counter cross-check); eager with the 135.16 kernel (interpreted in parentheses); async-profiler CPU samples over the measured window; no native; warm; noise smoke. Not covered: 10/50 % selectivity, 6 columns, wide bit-packing, ALP, dictionary strings.

| Query | Extend / measured | Predicate decode | Predicate evaluation | Other decode |
|---|---|---|---|---|
| a01 window 1 % | 83 % | **38.9 %** (37.0) | 9.2 % (14.2) | 19.7 % |
| a07 window decimal fee | 82 % | **38.4 %** (36.0) | 9.9 % (15.8) | 19.6 % |
| a08 window CASE score | 90 % | **57.7 %** (44.1) | 11.6 % (31.4) | 18.2 % |
| a15 AML fee rate 7 d | 92 % | **39.5 %** (34.3) | 15.9 % (26.3) | 13.9 % |
| a11 sparse 1 % | 90 % | 18.4 % (16.4) | 25.3 % (30.9) | 18.9 % |
| a12 sparse 0.1 % | 97 % | 18.8 % (18.1) | 24.2 % (30.9) | 20.2 % |
| a13 sparse 0.01 % | 98 % | 20.5 % (18.8) | 24.7 % (31.3) | 18.7 % |
| a14 sparse two hop 0.1 % | 98 % | 20.1 % (20.3) | 23.4 % (30.0) | 20.5 % |
| a09 AML decimal score | 53 % | 7.5 % (6.8) | 56.1 % (56.4) | 8.9 % |
| a10 AML CASE score | 73 % | 16.6 % (4.1) | 57.5 % (89.2) | 8.2 % |

Codec split of predicate decode: integer bit-packing 57–74 %, uncompressed 20–37 % (a08 65 %), boolean bit-packing 5–7 %.
Source: openspec/changes/archive/2026-11-28-151-5-spike-decode-share-for-fused-decode/design.md:22-63

### 150.1 — Regime gate: result forms + dominance (ABC) and narrowed ordered steps (ABCD) on hub and temporal-medium graphs (2026-12-02)
Scope: AWS, Intel Xeon Platinum 8488C (16 logical CPUs, benchmark pinned to 1 CPU), C1E/C6 disabled; JDK Temurin 25.0.4.1; mode interpreted; threads 1; 2 forks; warm medians (warm-up 1-20 s, 10-20 runs); configurations run sequentially in one session (A 09:40Z, ABC 10:11/10:23Z, ABCD 10:41/11:04Z), not interleaved; no native run; storage v49. Datasets: hub = `hubgraph150-1.py` power-law graph, 300,000 accounts, 5,000,000 transfers, Zipf at both ends, top in/out degree 15,000; temporal medium = the 150 synthetic workload. Filters: `hub25`/`c25` = `r.amount >= 15000.00` (name suggests ~25 % of edges), `sparse1` = `r.amount >= 19800.00` (task 7.5: "1 %"), `none`/`hubnone` = no rel filter; `k3`/`k4` = `*2..3`/`*2..4` with strictly increasing `ts` and a 24-hour window. A = source batches only (`resultForms=false, orderedSteps=false`); ABC = + result forms + dominance; ABCD = + ordered steps (narrowed: list length checked before range lookup). Checksums equal across A/ABC/ABCD in every row. Noise label: stable-ish single session (one ABC fork pair diverges: hubnone_k3_count 9,607 vs 7,435 ms). UNCOMMITTED SCRATCH: this section was cited by the archived 150.1 design ("Regime gate") but never committed; table recomputed from the raw JSON with the session's own `analyze_b.py`.

| query | A ms | ABC/A | ABCD/ABC |
|---|---:|---:|---:|
| hub25_k3_exists | 1768.3 | 0.840 | 0.976 |
| hub25_k3_count | 1532.7 | 0.994 | 0.978 |
| hub25_k3_pairs | 1613.2 | 1.020 | 0.953 |
| hub25_k4_exists | 1557.8 | 0.959 | 0.972 |
| hub25_k4_count | 1554.0 | 1.013 | 0.927 |
| hub25_k4_pairs | 1641.3 | 1.016 | 0.967 |
| hubnone_k3_exists | 7417.0 | 0.928 | 0.922 |
| hubnone_k3_count | 7471.7 | 1.000 | 0.956 |
| hubnone_k3_pairs | 8399.1 | 1.009 | 0.960 |
| hubnone_k4_exists | 7467.3 | 0.896 | 0.951 |
| hubnone_k4_count | 7504.7 | 0.994 | 0.962 |
| hubnone_k4_pairs | 8542.8 | 0.990 | 1.115 |
| c25_k3_exists | 3317.8 | 0.968 | 1.040 |
| c25_k3_count | 3260.9 | 1.007 | 1.028 |
| c25_k3_pairs | 3423.5 | 0.999 | 1.038 |
| c25_k4_exists | 3259.8 | 0.986 | 0.987 |
| c25_k4_count | 3311.0 | 0.986 | 0.983 |
| c25_k4_pairs | 3504.6 | 0.994 | 0.975 |
| sparse1_k3_exists | 423.8 | 0.969 | 1.024 |
| sparse1_k3_count | 420.1 | 0.996 | 1.029 |
| sparse1_k3_pairs | 477.0 | 1.014 | 1.033 |
| sparse1_k4_exists | 429.2 | 0.951 | 1.037 |
| sparse1_k4_count | 430.4 | 0.983 | 1.031 |
| sparse1_k4_pairs | 495.2 | 0.993 | 1.019 |
| none_k3_exists | 11407.1 | 0.937 | 0.897 |
| none_k3_count | 11729.6 | 0.960 | 0.900 |
| none_k3_pairs | 13027.4 | 0.950 | 0.933 |
| none_k4_exists | 11404.1 | 0.937 | 0.894 |
| none_k4_count | 11277.0 | 1.005 | 0.903 |
| none_k4_pairs | 12294.1 | 1.019 | 0.971 |

| group | ABC/A geomean | ABCD/ABC geomean |
|---|---:|---:|
| c25 | 0.990 | 1.008 |
| hub25 | 0.971 | 0.962 |
| hubnone | 0.969 | 0.976 |
| none | 0.967 | 0.916 |
| sparse1 | 0.984 | 1.029 |

Source: the raw JSON of that AWS session, recomputed on 2026-12-11 with the session's own analysis script; the raw files were never committed. Decision taken on it: openspec/changes/archive/2026-12-02-150-1-time-respecting-dominance-and-step-kernel/tasks.md:43 (7.2) and :47 (7.5).

### 136 — Task 1.4 aggregate-step forms, change/HEAD JMH (2026-12-03)
Scope: AWS c7i.4xlarge host C, C1E/C6 off, CPU 2; JDK not stated; JMH `GroupedAggregateBenchmark`; workers not stated (single JMH thread); forks: smoke runs 1-3, grid run 4 two forks; HEAD and change trees alternated twice; native not applicable; warm; noisy/smoke (COUNT_STAR identical code differs up to 13 % within one run).

| run | form | `SUM` (`updateBatch`) | `COUNT_STAR` (`updateBatch`) | `MIN`/`MAX`, `groupOnly` (untouched) |
|---|---|---|---|---|
| 1, smoke | error sink, `takeFailure` per row | 1.10-1.38 | 1.02-1.26 | 0.83-1.30 (fork noise) |
| 2, smoke | error sink, read-only check | 1.11-1.15 | 0.83-1.12 | 0.88-1.16 |
| 3, smoke | overflow-test definitions | 0.83-1.04 | 1.06-1.41 (base spread 1.4) | 0.86-1.05 |
| 4, grid (2 forks), `COUNT_STAR` only | overflow-test definitions | - | 0.98 / 1.13 / 1.15 / 1.03 | `groupOnly` 0.995-1.035 |

Source: openspec/changes/archive/2026-12-08-136-generate-hash-and-aggregate-stages/design.md:160-169

### 136 — First gate, operator stages eager/adaptive vs interpreted (2026-12-04/05)
Scope: AWS c7i.4xlarge hosts A/B/C, C1E/C6 off; JDK not stated; LDBC SF0.1/SF1, typed medium/large, temporal class A medium; 1 worker (LDBC also 4); two forks per cell; modes interpreted/eager/adaptive; native v0.22.1 (host B only, prose); warm medians; stable per host but LDBC compared against a pre-change campaign (superseded by rerun). Ratio >1 = slower than interpreted.

| workload | family | n | eager/interp | adaptive/interp |
|---|---|---|---|---|
| LDBC SF0.1, 1 worker | all | 30 | 1.173 | 1.241 |
| LDBC SF0.1, 4 workers | all | 30 | 1.135 | 1.148 |
| LDBC SF1, 1 worker | all | 30 | 1.173 | 1.055 |
| LDBC SF1, 4 workers | all | 30 | 1.143 | 1.149 |
| typed medium | agg (ungrouped) | 19 | 1.513 | 1.513 |
| typed medium | topk | 22 | 1.179 | 1.225 |
| typed medium | group | 20 | 1.061 | 1.065 |
| typed medium | distinct | 19 | 1.038 | 1.032 |
| typed large | group | 20 | 1.063 | 1.063 |
| temporal class A, medium | class A | 15 | 0.781 | 0.789 |
| temporal class A, medium | controls | 15 | 0.819 | 0.827 |

Against native v0.22.1 (prose, same gate), interpreted/native and eager/native: typed medium agg 0.830 / 1.255, distinct 0.561 / 0.582, group 1.288 / 1.368, topk 1.346 / 1.587; typed large group 1.235 / 1.313.

Source: openspec/changes/archive/2026-12-08-136-generate-hash-and-aggregate-stages/design.md:359-387

### 136 — Gate rerun after profiling, typed medium per family (2026-12-06)
Scope: AWS c7i.4xlarge (same hosts and kit), C1E/C6 off; JDK not stated; typed medium; 1 worker; two forks per cell; eager/adaptive vs interpreted; native not in table; merged warm medians; stable (checksums consistent).

| family | n | eager/interp | adaptive/interp | first gate eager / adaptive |
|---|---|---|---|---|
| agg (ungrouped) | 19 | 0.998 | 1.001 | 1.513 / 1.513 |
| group | 20 | 1.008 | 0.992 | 1.061 / 1.065 |
| distinct | 19 | 1.017 | 1.028 | 1.038 / 1.032 |
| topk | 22 | 1.055 | 1.081 | 1.179 / 1.225 |
| workload | 80 | 1.021 | 1.026 | |

Source: openspec/changes/archive/2026-12-08-136-generate-hash-and-aggregate-stages/design.md:415-423

### 136 — Gate rerun, LDBC this tree vs parent `ade69032` side by side (2026-12-06)
Scope: AWS c7i.4xlarge, C1E/C6 off, trees side by side on separate cores; JDK not stated; LDBC SF0.1 (and SF1 one round), 30 queries; 1 worker; 2 forks per tree per round; interpreted/eager/adaptive; no native; warm medians; noisy (single cells swing up to 2x between forks; q17/q19 bimodal).

| run (SF0.1, 1 worker, side by side) | forks per tree | this tree / parent: interp | eager | adaptive |
|---|---|---|---|---|
| round 1 | 2 | 0.974 | 1.034 | 1.027 |
| round 2 | 2 | 1.011 | 1.084 | 1.056 |
| round 3 | 2 | 0.946 | 1.048 | 1.069 |
| round 4 | 2 | 1.019 | 1.014 | 1.098 |
| pooled (median of 8) | 8 | 1.012 | 1.031 | 1.070 |
| SF1, one round | 2 | 1.029 | 1.087 | 1.061 |

Pooled (prose): parent eager/interp 1.151, adaptive/interp 1.085; this tree 1.173 and 1.147. Variants vs parent: without top-k stage eager 1.075 / adaptive 1.099; without join stages 1.062 / 1.074; no operator stage and no fusion 1.042 / 1.116. Typed large group (20 queries, 2 forks): eager/interp 1.031, adaptive 1.014. Temporal class A medium: class A 0.781 eager / 0.784 adaptive, controls 0.817 / 0.821.

Source: openspec/changes/archive/2026-12-08-136-generate-hash-and-aggregate-stages/design.md:425-451

### 137 — Smoke with spilling off, change/HEAD (2026-12-08)
Scope: AWS c7i.4xlarge, C1E/C6 disabled; JDK not stated; LDBC SF0.1 (30 queries) and typed medium (80 group/agg/distinct/topk queries); 1 worker (one LDBC cell 4 workers); 1-2 forks as listed; interpreted and eager; no native; warm medians, base and change jars interleaved in one session; noisy (q17/q19/q11/q12 multimodal in HEAD; no base-against-base run). Ratio = geometric mean of change/HEAD.

| Workload | Run | Interpreted | Eager |
|---|---|---|---|
| LDBC SF0.1, 30 queries, 1 worker, 2 forks | round 1 | 1.028 | 1.015 |
| | round 2 | 1.071 | 1.041 |
| | third run (three trees) | 1.017 | 1.054 |
| LDBC SF0.1, 4 workers, 1 fork | round 1 | 0.961 | 1.054 |
| typed medium, 80 group/agg/distinct/topk queries, 1 worker, 2 forks | one round | 1.008 | 0.991 |

Early close (D7) in isolation (prose): 1.002 interpreted, 1.013 eager on all 30 queries.

Source: openspec/changes/archive/2026-12-08-137-add-spill-manager-arrow-ipc/design.md:381-407

### 141 — Intersect gate: q30 and LSQB vs base and native (2026-12-09)
Scope: one AWS c7i.4xlarge, C1E/C6 off; JDK not stated; LDBC SF0.1/SF1, LSQB SF1; 1 worker on 1 CPU; 2 forks per cell; two interleaved rounds (values are round 1 / round 2); interpreted and eager; native v0.22.1; warm medians; every checksum equals native; noise label: stable (eager SF0.1 round 1 is a fork outlier).

| cell | base interpreted | change interpreted | base eager | change eager | native |
|---|---|---|---|---|---|
| LDBC q30 SF0.1 | 29.5 / 31.5 ms | 15.4 / 16.7 ms | 32.5 / 34.7 ms | 33.7 / 20.1 ms | 19.2 / 20.5 ms |
| LDBC q30 SF1 | 345 / 382 ms | 222 / 224 ms | 366 / 394 ms | 238 / 238 ms | 350 / 342 ms |
| LSQB SF1 q2 | 2,835 / 2,791 ms | 2,731 / 2,900 ms | 2,916 / 2,798 ms | 2,866 / 2,869 ms | 1,653 / 1,740 ms |
| LSQB SF1 q3 | 4,394 / 4,403 ms | 4,289 / 4,393 ms | 4,442 / 4,398 ms | 4,362 / 4,397 ms | 4,027 / 4,313 ms |
| LSQB SF1 q4 | 248 / 242 ms | 245 / 255 ms | 250 / 248 ms | 251 / 255 ms | 96 / 95 ms |

LSQB q2/q3 plan no intersection in either engine (hash joins only), so their gap to native is execution, not plan.
Source: openspec/changes/archive/2026-12-09-141-add-intersect/design.md:139-162

### 142 — Factorized accumulate gate: q30 (2026-12-09)
Scope: one AWS c7i.4xlarge (host B), C1E/C6 off; JDK not stated; LDBC SF0.1/SF1; 1 worker on 1 CPU; 2 forks per cell; two interleaved rounds of base (141 state) and change (values round 1 / round 2); native v0.22.1 re-run afterwards on the same host, not interleaved; warm medians in ms; same checksum in every cell; noise label: stable for Java cells, native not comparable across sessions.

| q30 | base (141) | change (142) | native v0.22.1 |
|---|---|---|---|
| SF0.1 interpreted | 17.0 / 17.5 | 16.7 / 15.2 | 21.2 / 20.9 |
| SF0.1 eager | 23.7 / 23.3 | 17.2 / 16.9 | |
| SF1 interpreted | 237.8 / 224.4 | 238.6 / 243.5 | 394.0 / 390.0 |
| SF1 eager | 246.8 / 247.5 | 245.8 / 253.3 | |

Source: openspec/changes/archive/2026-12-09-142-add-factorized-accumulate/design.md:202-222

### 156.4 — ASCII word-wise scan and case mapping, JMH (2026-12-10)
Scope: AWS host B, c7i, Intel Xeon Platinum 8488C; OpenJDK 25.0.4.1; JMH `smoke` preset (1 fork, 2 × 1 s warm-up, 3 × 1 s measurement, GC profiler); one op = batch of 2,048 values; `mixed` = one two-byte `é` per 32 characters; baselines are change 156's per-byte loops; µs/op; allocation < 2 B/op everywhere; noise label: smoke.

| Benchmark | content | 8 B | 32 B | 256 B |
|---|---|---|---|---|
| `LOWER` per byte (µs/op) | ascii | 69.4 | 232.5 | 1789.1 |
| `LOWER` word-wise | ascii | 43.3 (1.6×) | 52.1 (4.5×) | 208.1 (8.6×) |
| `LOWER` per byte | mixed | 69.3 | 247.7 | 1743.6 |
| `LOWER` word-wise | mixed | 43.3 (1.6×) | 82.4 (3.0×) | 527.0 (3.3×) |
| ASCII scan per byte | ascii | 11.7 | 23.7 | 101.9 |
| ASCII scan word-wise | ascii | 2.9 (4.1×) | 9.1 (2.6×) | 73.0 (1.4×) |
| ASCII scan per byte | mixed | 11.8 | 24.5 | 23.7 |
| ASCII scan word-wise | mixed | 2.9 (4.1×) | 7.8 (3.1×) | 7.9 (3.0×) |

Source: openspec/changes/archive/2026-12-10-156-4-measure-ascii-word-fast-path/design.md:39-58

## After the reset

### 004 — kernel classes per family, KernelLoopBenchmark (2026-12-13)
Scope: AWS c7i.4xlarge (Xeon Platinum 8488C, 16 vCPU), Linux 7.0 aws, JDK 25.0.4.1, C1E/C6 disabled, JMH pinned to CPUs 4-7, `full` preset (3 forks, 5 x 2 s warm-up, 10 x 2 s), 6 forks per tree per cell (two runs, ABBA), nulls 0; ratio = shipped tree / HEAD of mean per-fork means; * outside 2 se.

| Shape | Sel. | Host A | Host C |
|---|---|---|---|
| add INDEXED | 10 | 1.024* | 1.019* |
| add INDEXED | 95 | 1.008* | 0.997 |
| and INDEXED | 10 | 0.998 | 0.999 |
| and INDEXED | 95 | 1.003* | 1.002 |
| eq-string INDEXED | 10 | 0.994* | 0.992* |
| eq-string INDEXED | 95 | 1.000 | 1.000 |
| id-eq INDEXED | 10 | 1.021* | 1.013* |
| id-eq INDEXED | 95 | 1.013* | 1.001 |
| lt-filter INDEXED | 10 | 1.027* | 1.029* |
| lt-filter INDEXED | 95 | 1.003 | 1.001 |
| geomean without contains | | 1.0090 | 1.0052 |

The rejected `int` form code (one class per overload) against HEAD on the same cells: `id-eq` INDEXED 95 1.089* / 1.097*, `and` INDEXED 95 1.020* / 1.020*, other cells within about 1.5 %. `contains` 95 % is bimodal by fork (about 17 or 35 µs) in every tree. Cold `GeneratedKernels` initialization, fresh JVM, 20 interleaved runs: HEAD 185.6 ms, shipped 94.3 ms (median). Fat jar 12,674,635 -> 10,607,839 B.

### 005 — first matrix session, Ladybug4j / native (2026-12-13/14)
Scope: AWS c7i.4xlarge hosts A, B, C (Xeon 8488C, AVX-512) and r7i.4xlarge R (SF10), C1E/C6 disabled, Temurin 25.0.4.1, tree 7e4c7998, interpreted unless stated, native v0.22.1 same host and session; 4 rounds of one fork per cell; 10 s warm-up + compile quiescence, >= 10 runs and 5 s; ratio of medians of fork medians; fixed-cost group = native below 2 ms. Every listed query returned native's checksum.

| Plan | 1 worker (all / fixed / data) | 4 workers | 8 workers | Noise twin |
|---|---|---|---|---|
| LDBC regression SF1 | 1.35 / 1.41 / 1.14 | 0.98 (adaptive 1.00) | 0.81 / 0.71 / 1.24 | 1.01 (0.97-1.08) |
| LDBC regression SF10 (R) | 1.31 / 1.58 / 1.06, noisy | 1.11 | 0.92 | 0.91 (0.83-1.04) |
| LSQB SF1, nine queries | 1.36 | 1.55 (adaptive 1.62) | 1.68 | 1.00 (0.98-1.02) |
| LDBC-shaped SF1, 15 queries | 1.48 | 1.75 (adaptive 1.82) | 1.81 | 1.01 (1.00-1.05) |
| LDBC-shaped SF10 (R), 13 queries | 2.00 | - | 2.28 | none |

Worst queries: LDBC q03 3.9-5.7, q09 2.8-3.8, q17/q19 1.8-3.3 at every scale and worker count; LSQB q4 2.5-2.7, q8 2.1-2.2, q3 1.07 -> 3.99 and q6 0.47 -> 2.54 from 1 to 8 workers; LDBC-shaped bi04 3.2 -> 19.0 (SF1) and 23.5 at SF10 / 8 workers, ic05 2.9 -> 6.8, ic04 3.4-7.7. LDBC-shaped ic06 exceeds the 26 GB execution pool (native 2.0 s). Ladybug4j wins LDBC q22 (0.05-0.26), q27/q28 (0.17-0.35 at SF1), LDBC-shaped ic01 (0.07-0.08) and bi05 (0.34-0.44).

Switches on LSQB SF1 (same tree, switched / default): `join.vectorIdHash=true` 1.00 (1 worker) / 0.99 (4); vector capacity 1,024 and 4,096 both 1.00; direct join off 1.00-1.01; `scheduler.rowsPerWorker=1` at 4 workers 0.82 (q6 0.40, q3 0.53), 1.27 of native instead of 1.56. `VectorIdHashBenchmark` (full preset, 2,048 rows): 4,707 -> 1,195 ns (one table ID), 4,698 -> 1,764 ns (three).

Attribution (async-profiler, 1 worker, SF1, warm): `RelTableScanState.sortByOffset` insertion sort 28.8 % of q01, 32.7 % of q13; `ChunkedNodeGroup.intersectMask` 14-29 % of q02/q04/q12; `PagePins.pin` 21 % of q05, 51 % of scenario `node-double`; `TableColumnGather.writeFlat` path 30-40 % of LDBC-shaped bi04/ic09; `MemoryMetrics.recordCopy` shared `LongAdder` 6.5-6.8 % of LSQB q2/q8 at 4 workers; q11 and bi04 at 8 workers keep about 1.1-1.35 cores busy.

### 006 — scenario and temporal workloads, Ladybug4j / native (2026-12-14)
Scope as 005's session (hosts A, B, C); scenario `medium` (2M accounts, about 20M transfers); temporal `medium`, classes A and B without controls (17 queries).

| Plan | Workers | interpreted | adaptive | eager | Noise twin |
|---|---|---|---|---|---|
| scenario-edges (22) | 1 / 4 | 0.46 / 0.35 | 0.41 / 0.31 | 0.41 / - | 1.00 (0.93-1.04) |
| scenario-nodes (15) | 1 / 4 | 0.54 / 0.55 | 0.48 / 0.49 | 0.48 / - | 0.98 (0.87-1.01) |
| temporal-medium (17) | 1 / 4 | 0.63 / - | 0.48 / 0.50 | 0.48 / - | 1.00 (0.98-1.12) |

Hub ladder, 1 worker, interpreted, depth 1 / 4 / 16 (native 20 / 47 / 200 ms): 10^-4 0.21 / 0.10 / 0.02, 10^-3 0.28 / 0.14 / 0.04, 10^-2 0.93 / 0.55 / 0.26, 10^-1 2.59 / 2.07 / 0.91 (in-scan predicate order, not code generation). Code generation: `edge-case-sum` 2.76 -> 0.65, `node-case` 1.26 -> 0.49, `edge-deep-int` 0.42 -> 0.30, temporal a10 0.61 -> 0.20. INT128 filter and division 0.02-0.03, DECIMAL 0.12-0.20, late materialization 0.04. Losses: `node-double` 8.6-8.9, `node-bool` 2.8, `edge-group-channel` 2.0-2.2, dense 10 % hub filter at depth 1-4 2.1-2.8, temporal b02 2.1-2.2.

### 007 — popular-benchmark gaps, this tree / base tree / native (2026-12-15)
Scope: AWS c7i.4xlarge (LDBC SF1 split by worker count over two hosts, LSQB SF1) and r7i.4xlarge (LDBC SF10), C1E/C6 disabled, Temurin 25.0.4.1, interpreted, warm, 4 rounds of one fork per cell; base tree 43ca7400 and native v0.22.1 in the same session per host; data group = native at or above 2 ms. Every query returned native's checksum.

| Plan | Workers | This tree (all / data) | Base tree (all / data) | Noise twin |
|---|---|---|---|---|
| LDBC SF1 | 1 | 1.16 / 0.99 | 1.36 / 1.17 | - |
| LDBC SF1 | 4 | 0.81 / 0.60 | 1.05 / 1.11 | 1.02 (0.98-1.06) |
| LDBC SF1 | 8 | 0.66 / 0.73 | 0.81 / 1.22 | - |
| LDBC SF10 | 4 | 0.86 / 0.83 | 1.07 / 1.04 | 1.00 (0.97-1.02) |
| LDBC SF10 | 8 | 0.75 / 0.70 | 0.92 / 0.88 | - |
| LSQB SF1 | 1 / 4 / 8 | 1.33 / 1.26 / 1.23 | 1.35 / 1.56 / 1.69 | 1.03 (1.01-1.07) at 4, unstable |

Per query (this tree, base at 4 / 8 workers): LSQB q3 1.50 / 1.70 (2.84 / 3.97), q6 0.50 / 0.59 (1.29 / 2.49); LDBC SF1 q30 0.51 / 0.54 (1.46 / 2.29), q11 0.93 / 1.07 (2.33 / 2.03), q12 0.48 / 0.48 (0.71 / 0.62), q13 0.93 / 0.87 (1.46 / 1.31). Unchanged: LSQB q4 2.60 / 2.56, q8 2.10 / 2.08, q5 1.64 / 1.50, q7 1.59 / 1.67. Growing with scale (SF1 -> SF10, 4 workers): q07 1.23 -> 1.98, q17 1.44 -> 2.06, q19 1.61 -> 2.44, q27 0.51 -> 1.48. Profiles (1 worker, SF1): bound-batch sort 28.8-32.7 % -> 2.5-4.6 % of q01/q13; q08 alignment checks 23 % -> 0; q17 fills 18.7 % -> 1.2 %; shared copy counter 6.7-8.4 % -> 0.3-1.1 % of LSQB at 4 workers.

### 008 — retained vectors and engine window, 008 tree / 007 tree / native (2026-12-15)
Scope as 007's gate (AWS c7i.4xlarge SF1 split over two hosts, r7i.4xlarge SF10, C1E/C6 off, 4 rounds, interpreted, warm). Fixed-cost group (native < 2 ms); engine window = execute until production ended.

| Scale | Workers | Fixed (008 / 007) | Fixed, engine window | Data (008 / 007) | Noise twin |
|---|---|---|---|---|---|
| SF1 | 1 | 1.19 / 1.19 | 1.03 | 0.98 / 0.98 | - |
| SF1 | 4 | 0.86 / 0.87 | 0.77 | 0.61 / 0.61 | 0.99 (0.97-1.02) |
| SF1 | 8 | 0.64 / 0.64 | 0.56 | 0.74 / 0.75 | - |
| SF10 | 4 | 0.89 / 0.91 | 0.81 | 0.84 / 0.84 | 0.99 (0.92-1.04) |
| SF10 | 8 | 0.79 / 0.79 | 0.71 | 0.70 / 0.69 | - |

Fixed-cost attribution (007 tree, SF1, 1 worker, share of samples): VM-thread handshakes 4.1-25.5 % plus `closeScope0` 0.7-8.8 %, operator setup 5.6-14.6 % (of it vectors 0.7-8.3 %, storage scan state 0.7-2.3 %, objects 2.6-6.9 %), client Arrow import 2.9-33.1 %.

### 009 — word-at-a-time decode, 009 tree / 008 tree / native (2026-12-16)
Scope: AWS c7i.4xlarge (scenario medium on one host, LDBC SF1 on another) and r7i.4xlarge (LDBC SF10), C1E/C6 off, Temurin 25.0.4.1, interpreted, warm, 4 rounds of one fork per cell, noise twin; Ladybug4j / native geomeans. The staged-unpack rule was narrowed after this gate; the recheck covers the queries it touched.

| Plan | Workers | 009 tree | 008 tree | Noise twin |
|---|---|---|---|---|
| Scenario medium, 37 queries | 1 | 0.43 | 0.47 | 0.99 (0.91-1.07) |
| LDBC SF1, all / fixed / data | 4 | 0.80 / 0.85 / 0.54 | 0.81 / 0.86 / 0.54 | 0.99 (0.91-1.02) |
| LDBC SF1, all / fixed / data | 8 | 0.66 / 0.66 / 0.63 | 0.67 / 0.68 / 0.64 | - |
| LDBC SF10, all / fixed / data | 4 | 0.85 / 0.88 / 0.81 | 0.88 / 0.90 / 0.85 | 1.02 (0.99-1.07) |
| LDBC SF10, all / fixed / data | 8 | 0.73 / 0.79 / 0.67 | 0.75 / 0.80 / 0.70 | - |

Recheck after narrowing (one c7i host, 4 rounds, noise 1.00), 009 / 008 tree: `node-double` 0.24, `node-bool` 0.57, hub filter 10 % depth 1 / 4 0.74 / 0.68, 1 % depth 1 / 4 / 16 1.07 / 1.08 / 1.00, 0.1 % depth 4 1.00. LDBC SF10 q17 / q19 at 4 workers 2.12 / 2.07 of native (008 tree 2.08 / 2.76).

Staged bit-unpack, JMH (AWS c7i, 4 forks), staged / block time per run: whole page 0.69 / 0.74 / 0.41 at widths 10 / 21 / 32, 1.02 / 1.00 at 27 / 45, 2.8 at 64; one 32-value chunk 1.14-1.32; 128 values 0.47-1.11.

### 010 — value objects against off-heap layouts, JDK 25 / Valhalla EA 3 / JDK 28 EA (2026-12-16)
Scope: AWS c7i.4xlarge (Xeon Platinum 8488C), C1E/C6 enabled, standalone JMH 1.37, 4 forks, 5 x 1 s warm-up, 5 x 1 s measurement, `-Xms8g -Xmx8g`, GC profiler; errors below 5 %. Join-entry chain walk, ns per 1,024 probes over 4M entries, JDK 28 EA (JDK 25 in brackets):

| Layout | Chain 1 | Chain 4 | Chain 16 |
|---|---|---|---|
| Off-heap struct-of-arrays (today's shape) | 22,653 (24,434) | 46,252 (48,026) | 324,123 (334,542) |
| Off-heap row (hash, key, next) | 14,725 (14,442) | 42,360 (40,133) | 250,054 (237,759) |
| Heap struct-of-arrays | 20,640 (22,273) | 38,925 (41,500) | 267,762 (267,351) |
| Identity records | 20,100 (22,103) | 51,849 (57,282) | 539,770 (543,876) |
| Value records, public nullable array | 20,226 | 52,360 | 538,967 |
| Value records, internal flat array | 13,533 | 34,885 | 263,922 |

Aggregate-entry update, ns per 1,024 updates, 4K / 4M slots: off-heap row 802 / 1,279, heap struct-of-arrays 941 / 2,918, identity 992 / 2,985, value records in a nullable array 6,126 / 6,401 (32 B per update), internal flat array 693 / 1,167. Returned pair: 24 B -> 0 B per call, time 0.89. Vector API at C1: 72 B per vector operation, 14x scalar on every JDK.

### 011 — small-budget spilling, 4 GiB and 1 GiB, spill on / off, region on / off (2026-12-16)
Scope: AWS c7i.4xlarge (Xeon Platinum 8488C), C1E/C6 disabled, 4 workers on CPUs 2-6, interpreted, JVM heap 2 GiB, SF1, one round, one fork per cell, spill directory on a 16 GiB tmpfs (spill I/O at memory speed); warm medians in ms, indicative only. "F" is `LBJ-processor-memory-limit`.

| Query | default | 4 GiB spill | 4 GiB no spill | 1 GiB spill | 1 GiB spill, region off | 1 GiB no spill | native |
|---|---|---|---|---|---|---|---|
| LSQB q3 | 2367 | 4734 | 2400 | 6340 | 6459 | F | 1643 |
| LSQB q7 | 2731 | 3527 | 2826 | F | F | F | 1814 |
| LSQB q8 | 2755 | 3170 | 2707 | F | 3251 | F | 1344 |
| ic05 | 4617 | 8711 | 4751 | 8969 | 8775 | 4714 | 1092 |
| ic06 | F | F | F | F | F | F | 670 |
| ic09 | 5035 | 5139 | 4912 | 5355 | 5317 | F | 1509 |

At 1 GiB with spilling: q3 spilled 1226 MB and read back 2084 MB, ic09 571 / 629 MB, ic05 120 / 119 MB. Spill-on columns predate the amortized grant check; after it (host C, 2 rounds, 4 GiB, spill on / off): q3 3069 / 2202, q7 2938 / 2564, ic01 13.0 / 10.1, ic07 0.9 / 0.4 ms.

### 012 — per-batch cuts and join link rows, LSQB SF1, head / base / noise (2026-12-16)
Scope: AWS c7i.4xlarge (Xeon Platinum 8488C), C1E/C6 disabled, Temurin 25.0.4.1, interpreted, warm, JVM heap 2 GiB, 3 rounds of one fork per cell, base twice in the same session as the noise twin; median of round medians in ms; smoke scale, indicative. Attribution (tree after 011, one round, native same host): q2 1.35 / 1.33, q4 2.60 / 2.53, q5 1.68 / 1.56, q8 2.02 / 1.99 of native at 1 / 4 workers.

| Query | D1-D3 / 011 tree / noise, 1 worker | 4 workers | Link rows / D1-D3 tree / noise, 1 worker | 4 workers |
|---|---|---|---|---|
| q2 | 2419 / 2454 / 2456 | 676 / 671 | 2452 / 2450 / 2427 | 672 / 679 |
| q4 | 247 / 256 / 240 | 69 / 71 | 249 / 243 / 249 | 70 / 70 |
| q5 | 3816 / 3893 / 3943 | 1023 / 1060 | 3836 / 3861 / 3862 | 1021 / 1030 |
| q7 | - | - | 8022 / 8124 / 7909 | 2690 / 2707 |
| q8 | 9165 / 9323 / 9369 | 2666 / 2750 | 9161 / 9271 / 9429 | 2701 / 2715 |

Profiles (async-profiler, 1 worker, share of samples): q4 CSR decode about 40 %, cursor re-arm 9.7 %, one-parent descriptor validation 10.9 %, `checkedView` 4.2 %; q8 `FlatKeyState.hasMatch` 10.0 % self, `HashTable.next` 0.8 % inclusive, `Thread.interrupted` in `checkInline` 6.4 %, region zeroing for `RowBuffer.grow` 5.8 %; at 4 workers the shared copy `LongAdder` 3.8 %.

### 013-1 — recursive-relationship statistics, LDBC-shaped SF1, head / base / native (2026-12-16)
Scope: AWS c7i.4xlarge, C1E/C6 disabled, Temurin 25.0.4.1, interpreted, warm, 3 interleaved rounds of one fork per cell, base = the same tree without the collector change, head noise cell at 1 worker; median of round medians in ms, [min-max of rounds]; smoke scale, indicative.

| Query | Workers | Native | Head | Base | Noise | Head/native | Head/base |
|---|---|---|---|---|---|---|---|
| ic03 | 1 | 234 | 593 [588-600] | no result (not run) | 609 | 2.54 | - |
| ic05 | 1 | 3767 | 8215 [8116-8276] | 10624 [10551-10772] | 8181 | 2.18 | 0.77 |
| ic06 | 1 | 2160 | 4482 [4461-4482] | out of memory (not run) | 4481 | 2.08 | - |
| ic09 | 1 | 5134 | 9368 [9202-10113] | 12738 [12602-12773] | 9419 | 1.82 | 0.74 |
| ic11 | 1 | 12.9 | 13.5 [13-14] | 11.3 [11-11] | 13.4 | 1.05 | 1.19 |
| ic03 | 4 | 134 | 295 | - | - | 2.21 | - |
| ic05 | 4 | 1103 | 2280 | 4837 | - | 2.07 | 0.47 |
| ic06 | 4 | 668 | 1532 | - | - | 2.29 | - |
| ic09 | 4 | 1499 | 2688 | 5036 | - | 1.79 | 0.53 |
| ic11 | 4 | 10.9 | 9.0 | 6.7 | - | 0.82 | 1.34 |

### 013-2 — string gather window, intersection candidates, lookup over filtered inner (2026-12-16)
Scope: AWS host A (c7i), Temurin 25.0.4.1, SF1, warm JVM in jshell (not the matrix runner), interleaved rounds; indicative smoke numbers. Base = the same tree without the change.

String gather window (D3), 3 JVM rounds, medians of the last six of eight runs, ms:

| Query | Workers | Base | Fixed | Fixed/base |
|---|---|---|---|---|
| bi02 | 1 | 204 / 207 / 203 | 164 / 163 / 166 | 0.80 |
| bi02 | 8 | 57 / 54 / 58 | 62 / 49 / 75 | noise |
| bi04 | 1 | 3196 / 3222 / 3141 | 3157 / 3176 / 3337 | noise |

Intersection candidates (D4), LSQB, 2 rounds, last runs in ms (native q2 1.75 s, q3 4.26 / 1.15 s at 1 / 8 workers):

| Query | Plan | 1 worker | 8 workers |
|---|---|---|---|
| q2 | hash joins (cost 26.8M) | 2,436 / 2,550 | 413 / 383 |
| q2 | intersection on person2 (cost 22.1M) | 2,643 / 2,561 | 434 / 425 |
| q3 | hash joins (cost 3.66M) | 4,541 / 4,461 | 2,002 / 2,000 |
| q3 | two intersections (cost 1.60M) | 2,704 / 2,702 | 2,032 / 1,984 |

Lookup join over a filtered inner (D5, not kept), LDBC, 2 rounds of 25 runs, medians of runs 6-25, prototype/base: q01 1.84 / 2.37, q02 1.10 / 1.19, q04 0.53 / 0.89, q06 1.00 / 0.70, q12 1.12 / 1.51, q29 0.84 / 0.59, s-ic03 0.87 / 1.20 at 1 / 8 workers; nine other changed plans within 0.8-1.25.

### 013-3 — aggregate keys by node ID, count extend trees (2026-12-17)
Scope: AWS host C (c7i.4xlarge, C1E/C6 off), Temurin 25.0.4.1, SF1, warm JVM in jshell over the bench jar (not the matrix runner), two interleaved JVM rounds, medians of the last 8 of 12 runs, one session, no native cell; indicative only.

`AggregateKeysByNodeId` (LDBC; bi03 and ic12 do not fire and are the noise check):

| Query | 1 worker off / on ms | ratio | 8 workers off / on ms | ratio |
|---|---|---|---|---|
| q19 | 34.5 / 26.4 | 0.76 | 8.2 / 4.0 | 0.49 |
| bi02 | 164.9 / 94.4 | 0.57 | 35.3 / 35.5 | 1.00 |
| bi04 | 3238 / 2187 | 0.68 | 769 / 523 | 0.68 |
| ic04 | 79.1 / 30.8 | 0.39 | 32.2 / 18.8 | 0.58 |
| bi03 | 15.4 / 15.6 | 1.02 | 6.7 / 5.8 | 0.86 |
| ic12 | 178.4 / 175.4 | 0.98 | 162.2 / 159.9 | 0.99 |

Hand-written ID-only upper bound (host A, rows differ), original to ID-only ms at 1 / 8 workers: bi02 196 to 92 / 44 to 29, bi04 3430 to 1400 / 736 to 200, ic04 88 to 33 / 39 to 17, bi03 21 to 18 / 20 to 13.

`CountExtendTrees` (LSQB; native from the 005 matrix, another session: q4 102 / 15 ms, q7 6558 / 1030 ms):

| Query | 1 worker off / on ms | ratio | 8 workers off / on ms | ratio |
|---|---|---|---|---|
| q4 (4-hop star) | 251 / 82 | 0.33 | 37.3 / 14.8 | 0.40 |
| 3-hop star | 154 / 59 | 0.38 | 22.5 / 11.6 | 0.52 |
| q7 (two optional leaves) | 9172 / 79 | 0.009 | 1631 / 14.1 | 0.009 |
| q1 (not fired) | 220 / 223 | 1.01 | 36.3 / 53.8 | warm-up order effect; alone 52-55 / 52-54 |

### 013-4 — adaptive conjunct order (2026-12-17)
Scope: AWS host C (c7i.4xlarge, C1E/C6 off), Temurin 25.0.4.1, temporal-medium, plain JVM over the bench jar, default (interpreted) codegen mode, warm, 6 runs per query and JVM, median of the last three, medians over three interleaved JVM rounds unless stated, one session, no native cell; indicative only. Result digests equal off and on.

| Query | 1 worker off / on ms | ratio | 8 workers off / on ms | ratio |
|---|---|---|---|---|
| b01 | 6043 / 4000 | 0.66 | 804 / 545 | 0.68 |
| b01 control | 5304 / 4496 | 0.85 | 713 / 622 | 0.87 |
| b01 hand-ordered (window first) | 4130 / 3981 | 0.96 | 563 / 550 | 0.98 |
| b02 (two rounds) | 40092 / 38870 | 0.97 | 5947 / 5805 | 0.98 |
| b02 control (two rounds) | 63016 / 62414 | 0.99 | 8665 / 8537 | 0.99 |
| a05, not fired (two rounds) | 430 / 429 | 1.00 | 62 / 70 | 1.12 (one 79 ms round; same plan) |

Earlier orderings, b01 on/off at 1 / 8 workers: per-conjunct cost over rejection 0.84 / 0.85; pass-fraction seed plus swap trials 0.84 / 0.86, hand-ordered b01 1.21 / 1.24.

### 013-5 — every node table split into morsels per thread (2026-12-17)
Scope: AWS host A (c7i.4xlarge, C1E/C6 off), Temurin 25.0.4.1, LSQB SF1, LDBC SF1 and the scenario set (medium), plain JVM over the bench jar, default codegen mode, warm, 6 runs per query and JVM, median of the last three, medians over two (8 workers LDBC/scenario: three) interleaved JVM rounds, one session, no native cell; indicative only. Row counts equal off and on.

| Cell | queries | geomean on/off | notes |
|---|---|---|---|
| 1 worker, all suites | 75 | 0.993 | outside 0.92-1.08 only queries of 1-24 ms |
| 8 workers, LSQB | 9 | 1.00 | 0.95-1.05 |
| 8 workers, LDBC SF1 and scenario | 84 | 0.946 | `str-regex` 0.67, `node-decimal` 0.69, `hub-project-1e-4` 0.70, `edge-group-city` 0.72, q13 0.74, `node-bool` 0.76, bi05 0.78, bi01 0.78; q27 1.40, q26 1.30, q29 1.22, ic08 1.21 (1-3 ms) |

Forced morsel sizes (scratch tree, 8 workers, ratio to default): 2,048 rows q4 0.90, `node-bool` 0.73, q12 1.40; 16,384 rows q05 0.59, LSQB q6 4.22, bi04 4.58.

### 037 — generated and owned node-scan predicates (2026-12-17)
Scope: AWS host C (c7i.4xlarge, C1E/C6 off), Temurin 25.0.4.1, `scenario-medium`, bench jar, warm, three interleaved rounds of ten runs per jar (013-5 jar first), medians of the round medians, 15 queries (scenario node and string queries, controls `edge-aml-math`, `hub-sparse-1e-1-d01`, `node-case`, probes `u1`, `u3`, `u4`), one session, no noise cell, no native cell; indicative only. Ratio 037/013-5.

| mode, workers | geomean | notable |
|---|---|---|
| eager, 1 | 0.86 | node-decimal 0.58, node-double 0.68, node-deep-int 0.72, str-prefix-unique 0.80, node-bool 0.83, u4 0.85; node-case 1.09 |
| eager, 8 | 0.86 | str-prefix-unique 0.55, str-eq-utf8 0.60, str-contains-unique 0.75, node-int128-filter 0.76; node-bool 1.09 |
| interpreted, 1 | 1.01 | node-bool 0.90, node-deep-int 0.91; u1 1.17, u4 1.43 (sequence-dependent) |
| interpreted, 8 | 1.04 | node-deep-int 0.86; u1 1.49, u4 1.39 (sequence-dependent) |

Own-all prototype vs kernels-only tree, eager: 0.96 / 0.88 at 1 / 8 workers, u1 1.21-1.25, u4 1.02-1.07.

### 038 — dictionary evaluation of string scan predicates (2026-12-17)
Scope: as 037 (host C, `scenario-medium`, three interleaved rounds of ten runs, one session); ratio 038/037.

| mode, workers | `str-eq-utf8` | `str-prefix-unique` | `str-contains-unique` | others |
|---|---|---|---|---|
| eager, 1 | 0.38 | 0.99 | 0.99 | 1.00-1.08 |
| eager, 8 | 0.49 | 1.06 | 1.02 | 0.98-1.09 |
| interpreted, 1 | 0.39 | 1.00 | 0.99 | 0.98-1.00 |
| interpreted, 8 | 0.40 | 0.97 | 0.90 | 0.90-1.02 |

Without the segment-metadata decline the nearly unique columns took 1.04-1.50.

### 039 — radix level sort in time-respecting steps (2026-12-17)
Scope: AWS host C (c7i.4xlarge, C1E/C6 off), Temurin 25.0.4.1, temporal medium, 1 worker, interpreted, two rounds; ratio 039/038.

| queries | ratio |
|---|---|
| c01, c02, c04, c05, c07, c08 (path queries, about 3.8 s) | 0.79-0.80 |
| c03, c06, c09 (endpoint queries, about 46 ms) | 0.88-1.05 (noise) |

Profile of the 038 path queries: decode 37 %, decode headers 14 %, level heapsort 19 %, edge predicate 5 %.

### 040 — accumulated tables spill (2026-12-17)
Scope: AWS host C, `attribution-040` (LSQB SF1, LDBC-shaped SF1), 4 workers, interpreted, `-Xmx2g`, one round per tree; exec = execution high water, closed = closed-but-unreleased region bytes.

| cell | q7 039 | q7 040 | q8 039 | q8 040 |
|---|---|---|---|---|
| 4 GiB spill | 2.95 s, exec 2034 MB, closed 1714 MB | 3.25 s, exec 1329 MB, closed 4 MB | 2.91 s, closed 1268 MB | 3.09 s, closed 8 MB |
| 1 GiB spill | fails | 3.46 s, 369 MB spilled | fails | 3.15 s, 187 MB spilled |
| 1 GiB spill, no region | fails | 3.50 s | 2.94 s | 3.13 s |
| default / 4 GiB no spill | 2.57 s | 2.54-2.56 s | 2.64 s | 2.59-2.60 s |

LDBC-shaped ic01, ic05, ic06, ic07, ic09: same outcomes on both trees (ic09 fails only at 1 GiB without spilling), ic06 at most 295 MB in every cell.

### 041 — execution region cap counts handed-out bytes (2026-12-17)
Scope: AWS host C (c7i.4xlarge, C1E and C6 disabled), `attribution-040` (LSQB SF1, LDBC-shaped SF1), 4 workers, interpreted, `-Xmx2g`, one round per tree, 040 tree then 041 tree the same day; closed = closed-but-unreleased region bytes.

| cell | query | closed | execution high water | peak RSS | arena closes / execution | median |
|---|---|---|---|---|---|---|
| 4 GiB, spilling off | LSQB q7 | 1,991 -> 1,024 MB | 2,453 -> 1,876 MB | 3,020 -> 2,535 MB | 1,279 -> 1,636 | 2,560 -> 2,731 ms |
| 4 GiB, spilling off | LSQB q8 | 1,620 -> 1,024 MB | 1,741 -> 1,757 MB | 2,134 -> 2,140 MB | 33 -> 615 | 2,604 -> 2,668 ms |
| 1 GiB, spilling off | LDBC ic05 | 270 -> 256 MB | 860 -> 861 MB | | 487 -> 592 | 2,195 -> 2,144 ms |
| default | LSQB q7 | 2,464 -> 2,464 MB | 2,566 -> 2,566 MB | | 99 -> 99 | 2,536 -> 2,694 ms |

Spilling on: closed bytes 4-52 MB on both trees, arena closes equal within one per execution (q7 4 GiB 8,304 -> 8,287). Every checksum equal.

### 042 — one arena per run of spillable state, measured and removed (2026-12-17)
Scope: AWS host C (c7i.4xlarge, C1E and C6 disabled), `attribution-040`, 4 workers, interpreted, `-Xmx2g`, one round, 041 tree then the 042 prototype the same day; every checksum equal.

| cell | query | arena closes / execution | median | spilling off (042) |
|---|---|---|---|---|
| 4 GiB spill | LSQB q7 | 8,287 -> 6,172 | 3,291 -> 3,391 ms | 2,756 ms |
| 4 GiB spill | LSQB q8 | 4,364 -> 3,341 | 3,204 -> 3,208 ms | 2,705 ms |
| 4 GiB spill | LDBC ic05 | 4,014 -> 2,942 | 2,252 -> 2,263 ms | 2,156 ms |
| 4 GiB spill | LDBC ic09 | 2,762 -> 1,683 | 2,597 -> 2,493 ms | 2,605 ms |
| 4 GiB spill | LDBC ic01 | 196 -> 197 | 14.4 -> 14.6 ms | 11.1 ms |
| 4 GiB spill | LDBC ic07 | 34 -> 34 | 0.9 -> 1.0 ms | 0.4 ms |
| 1 GiB spill | LSQB q7 | 16,457 -> 13,326 | 3,583 -> 3,509 ms | fails |

Price of an arena close: LDBC ic01, 4 GiB spill without the region 538 closes and 23.7 ms against 196 and 14.4 ms with it, about 27 us per close.

### 043 — validated-view cache and opt-in batched flat probe matches (2026-12-18)
Scope: AWS c7i.4xlarge, C1E and C6 disabled, SF1, interpreted, warm, median of rounds. LSQB: host B, 4 rounds interleaved, head (043, default rules) against base (042 tree) and native, head noise twin at 1 worker 1.004; CPUs 2-3 / 2-6 / 0-15.

| workers | head / base | head / native | base / native | q4 head / native |
|---|---|---|---|---|
| 1 | 0.991 | 1.250 | 1.261 | 253.4 / 96.5 ms |
| 4 | 0.983 | 1.218 | 1.239 | 67.0 / 26.4 ms |
| 8 | 0.995 | 1.213 | 1.219 | 34.7 / 13.8 ms |

`BatchFlatMatches` off -> on, host C, LDBC-shaped SF1, 2 rounds, no noise cell, equal checksums:

| query | 1 worker | 4 workers |
|---|---|---|
| ic05 | 7,842 -> 2,458 ms | 2,102 -> 723 ms |
| ic06 | 4,267 -> 1,658 ms | 1,380 -> 573 ms |
| ic09 | 9,391 -> 5,021 ms | 2,521 -> 1,474 ms |
| ic04 | 66.2 -> 42.5 ms | 33.9 -> 25.8 ms |
| ic02 | 23.6 -> 27.8 ms | 9.99 -> 11.5 ms |
| geomean of 17 | 0.837 | 0.850 |

LDBC SF1 regression set (host A, same setup, 30 queries): geomean 0.997 / 1.003 at 1 / 4 workers.

### 044 — distinct recursive walks, opt-in (2026-12-18)
Scope: AWS host A (c7i.4xlarge, C1E and C6 disabled), LDBC-shaped SF1, recursive queries, warm, 2 interleaved rounds of the 043+044 tree, median of rounds in ms; native one round; equal checksums in every cell. batch = `BatchFlatMatches`, walks = `DistinctRecursiveWalks`, both = both rules.

| query | native t1 | batch t1 | walks t1 | both t1 | native t4 | batch t4 | both t4 |
|---|---|---|---|---|---|---|---|
| ic01 | 320.8 | 27.9 | 8.4 | 8.3 | 134.1 | 10.3 | 3.7 |
| ic03 | 203.1 | 162.1 | 529.7 | 161.9 | 108.8 | 145.4 | 141.1 |
| ic05 | 3,385 | 2,450 | 1,497 | 634.0 | 982.6 | 708.4 | 196.8 |
| ic06 | 1,896 | 1,597 | 1,630 | 755.5 | 571.7 | 505.2 | 275.0 |
| ic09 | 4,658 | 5,074 | 8,825 | 5,052 | 1,378 | 1,421 | 1,443 |
| ic11 | 11.4 | 11.8 | 8.0 | 7.9 | 9.9 | 7.9 | 6.1 |

both / batch geomean over the 8 recursive queries: 0.65 at 1 worker, 0.67 at 4 workers.

### 045 — expanding pipelines count a 128th of the rows per worker; small sources split (2026-12-18)
Scope: AWS c7i.4xlarge, C1E and C6 disabled, warm, interpreted; LSQB SF1 on host C, 4 interleaved rounds; LDBC SF1 regression set on host A, 2 interleaved rounds; median of rounds in ms; base = the 043+044 tree in the same session; noise = a head twin cell.

| query | base t4 | head t4 | native t4 | base t8 | head t8 | native t8 |
|---|---|---|---|---|---|---|
| LSQB q3 | 1,893.0 | 717.9 | 1,529.4 | 1,799.2 | 426.8 | 1,100.0 |
| LSQB q6 | 121.7 | 120.9 | 257.1 | 70.5 | 47.6 | 133.3 |

LSQB geomean head/base 0.895 (t4) / 0.815 (t8), head/native 1.080 / 0.981, noise 0.995. LDBC SF1 regression set head/base 0.984 / 0.990 (noise 1.049; q30 0.827 at t8). First version (slices under sampled scan predicates): LDBC q06 wrong rows at t8 (6 of 100,000 executions) and q06/q15/q22 1.4-2.0x slower at t8; counting a semi mask's offsets as exact work: LDBC q04 1.40x at t4 (4 workers -> 1).

### 046 — lookup join over a filtered inner (prototype, not kept); semi-masked scan jumps (2026-12-18)
Scope: AWS c7i.4xlarge host A, C1E and C6 disabled, LDBC SF1, warm (8 s warm-up, 8 s measured, median per run), 2 interleaved rounds, ms; base = the 045 tree.

| query | t1 base | t1 lookup | t8 base | t8 lookup | real probes |
|---|---|---|---|---|---|
| q04 | 0.247 | 0.098 | 0.204 | 0.114 | 28 |
| q29 | 0.166 | 0.109 | 0.213 | 0.114 | 17 |
| q25 | 0.251 | 0.220 | 0.290 | 0.230 | 99 |
| q08 | 0.425 | 0.767 | 0.420 | 0.386 | 732 |
| q02 | 0.430 | 2.264 | 0.369 | 2.375 | 2,364 |
| q12 | 3.828 | 5.435 | 1.173 | 5.791 | 3,229 |
| s-ic03 | 535.6 | 445.6 | 228.5 | 261.4 | 280,824 |

Kept jump, matrix, 2 interleaved rounds, head/045 geomean: LDBC SF1 regression set (host A) 0.995 / 0.983 at 1 / 8 workers, noise 0.978; LSQB SF1 (host C) 1.005 / 1.002, noise 0.991, head/native 1.251 / 0.977.

### 047 — aggregate keys withheld from join order (2026-12-19)
Scope: AWS c7i.4xlarge host A, C1E and C6 disabled, LDBC SNB SF1, warm, interpreted, 2 interleaved rounds, medians of per-fork medians in ms; 1 worker on CPUs 2,3, 8 workers on 0-15. Head = 047 with `AggregateKeysByNodeId`; base = the 046 tree with the rule; off = 047 without the rule. Noise twin geomean 1.00.

| query | workers | native | off | base | head | head/base |
|---|---|---|---|---|---|---|
| bi04 | 1 | 1,464 | 3,229 | 2,138 | 1,530 | 0.72 |
| bi04 | 8 | 235 | 632 | 420 | 222 | 0.53 |
| bi02 | 1 | 77.0 | 156 | 84.0 | 83.8 | 1.00 |
| bi02 | 8 | 14.3 | 26.8 | 18.0 | 17.9 | 1.00 |
| ic04 | 1 | 28.5 | 70.8 | 20.9 | 20.8 | 0.99 |
| ic04 | 8 | 13.8 | 29.3 | 15.8 | 15.9 | 1.00 |
| q19 | 1 | 2.16 | 2.54 | 2.29 | 2.32 | 1.01 |
| q19 | 8 | 2.17 | 1.73 | 1.48 | 1.49 | 1.01 |

### 048 — direct relationship count (2026-12-19)
Scope: AWS c7i.4xlarge host B, C1E and C6 disabled, LSQB SF1, warm, interpreted, 2 forks (10 s warm-up, at least 5 s of runs); 1 worker on CPUs 2,3, 8 workers on 0-15; median ms per fork.

| query | 048 t1 | 048 t8 | native |
|---|---|---|---|
| `(:Tag)<-[:Message_hasTag_Tag]-(m:Message)` count | 0.136 / 0.136 | 0.145 / 0.148 | 0.012-0.013 |
| `(:Person)-[:Person_knows_Person]->(:Person)` count | 0.117 / 0.129 | 0.138 / 0.139 | 0.009 |
| floor `RETURN 1` | 0.050 | 0.053 | |
| node count `MATCH (t:Tag) RETURN count(*)` | 0.071 | 0.073 | |

### 049 — small key domains skip hashing (2026-12-19)
Scope: AWS c7i.4xlarge host C, C1E and C6 disabled, warm, interpreted, 4 interleaved rounds, medians of per-fork medians in ms; 1 worker on CPUs 2,3, 8 workers on 0-15; base = the 048 tree; noise twin 0.99 (LDBC shapes) / 1.01 (scenario).

| query | native t1 | base t1 | head t1 | native t8 | base t8 | head t8 |
|---|---|---|---|---|---|---|
| edge-group-channel (`INT8`, 4 groups) | 822 | 1,732 | 1,341 | 156 | 245 | 187 |
| edge-group-city | 478 | 616 | 606 | 61.6 | 84.8 | 86.2 |
| edge-deep-int | 1,486 | 584 | 584 | 191 | 141 | 141 |
| bi04 | 1,504 | 3,290 | 3,221 | 243 | 672 | 708 |
| bi05 | 142 | 56.6 | 56.9 | 30.5 | 9.37 | 9.37 |

A/B per key (same host, two rounds, head/base at 1 / 8 workers): 2 groups 0.82 / 0.82, 16 groups 0.84 / 0.82, 64 groups 0.85 / 0.81, 256 groups 0.84 / 0.85, with nulls 0.81 / 0.77, under a selection 0.80 / 0.85.

### 050 — unique keys by multiplicity, opt-in (2026-12-19)
Scope: AWS c7i.4xlarge host B, C1E and C6 disabled, LDBC SNB SF1 and shape queries, warm, interpreted, 4 interleaved rounds, medians of per-fork medians in ms; 1 worker on CPUs 2,3, 8 workers on 0-15; on and off in one tree.

| query | native t1 | off t1 | on t1 | native t8 | off t8 | on t8 |
|---|---|---|---|---|---|---|
| bi04 | 1,320 | 2,446 | 965 | 224 | 542 | 242 |
| bi06 | 630 | 759 | 783 | 101 | 108 | 113 |
| q12 | 9.25 | 3.79 | 3.33 | 2.31 | 1.20 | 1.11 |
| q02 | 0.493 | 0.511 | 0.564 | 0.321 | 0.390 | 0.410 |
| q16 | 0.195 | 0.323 | 0.345 | 0.319 | 0.312 | 0.324 |

### 051 — hub lists split across workers (2026-12-20)
Scope: AWS c7i.4xlarge host A, C1E and C6 disabled, scenario-medium, warm, interpreted, 4 interleaved rounds, medians of per-fork medians in ms; 1 worker on CPUs 2,3, 4 and 8 workers on 0-15; base = the 050 tree; noise 1.00. Earlier designs: per-worker replicas of whole ranges (q19 2.00 against 1.61 ms on host R), replicas by stored-row share (d01 20.1 against 38.9 ms at 8 workers, unchanged at 4).

| query | base t4 | head t4 | native t8 | base t8 | head t8 |
|---|---|---|---|---|---|
| hub-sparse-1e-1-d01 | 38.2 | 11.3 | 19.1 | 38.4 | 6.13 |
| hub-sparse-1e-1-d04 | 65.8 | 17.7 | 45.9 | 64.6 | 8.95 |
| hub-sparse-1e-1-d16 | 152 | 39.8 | 204 | 153 | 20.8 |
| hub-topk | 303 | 199 | 427 | 227 | 112 |
| hub-sparse-1e-3-d04 | 2.92 | 2.93 | 43.5 | 2.92 | 2.93 |

No-harm at 8 workers, host C, 2 rounds, head/base geomean: LDBC SF1 regression set 1.001, LSQB SF1 1.000.

### 052 — band pre-filter under a filter chain (2026-12-20)
Scope: AWS c7i.4xlarge host C, C1E and C6 disabled, temporal-medium and scenario-medium, warm, interpreted, 4 interleaved rounds, medians of per-fork medians in ms; 1 worker on CPUs 2,3, 8 workers on 0-15; base = the 051 tree with default rules and with `AdaptiveConjunctOrder` (aco); noise 1.00.

| query | native t1 | head t1 | base t1 | base aco t1 | native t8 | head t8 | base t8 | base aco t8 |
|---|---|---|---|---|---|---|---|---|
| b01_relay_pair | 3,278 | 1,511 | 5,138 | 3,450 | 468 | 219 | 684 | 478 |
| b02_fan_in_window | 16,094 | 28,734 | 33,765 | 32,512 | 5,759 | 4,484 | 5,212 | 5,075 |
| b01_relay_pair_ctl | 2,532 | 4,436 | 4,448 | 3,607 | 356 | 598 | 602 | 504 |

The other controls (b02 and a14 pairs, aml-relay, edge-case-sum, hub-project-1e-4) are 0.99-1.02 of base.

### 053 — flat-key probes load chain heads per flatten run (2026-12-20)
Scope: AWS c7i.4xlarge, host B (LSQB SF1) and host A (LDBC SF1), C1E and C6 disabled, warm, interpreted, 4 interleaved rounds, medians of per-fork medians in ms; 1 worker on CPUs 2,3, 8 workers on 0-15; base = the 052 tree; noise 1.00 (LSQB), 0.99 (LDBC), 1.02 (LDBC-shaped).

| query | native t1 | head t1 | base t1 | native t8 | head t8 | base t8 |
|---|---|---|---|---|---|---|
| LSQB q5 | 2,503 | 3,722 | 4,129 | 341 | 472 | 517 |
| LSQB q8 | 4,773 | 9,196 | 9,551 | 740 | 1,426 | 1,471 |
| LSQB q7 | 6,287 | 8,272 | 8,497 | 978 | 1,519 | 1,531 |
| LSQB q2 | 1,735 | 2,443 | 2,439 | 275 | 385 | 389 |

LDBC SF1 regression set and the LDBC-shaped bi03, bi04, bi06: head/base 1.00 at both worker counts.

### 054 — region framing per batch (2026-12-20)
Scope: AWS r7i.4xlarge host R, C1E and C6 disabled, LSQB SF1 and scenario-medium, warm, eager, 4 interleaved rounds, medians of per-fork medians in ms; 1 worker on CPUs 2,3, 8 workers on 0-15; base = the 053 tree; noise 1.00 (LSQB), 1.01 (scenario).

| query | head t1 | base t1 | head t8 | base t8 |
|---|---|---|---|---|
| LSQB q6 | 385 | 411 | 55.3 | 59.7 |
| LSQB q5 | 3,493 | 3,543 | 440 | 443 |

LSQB geomean head/base 0.99 at both worker counts; scenario (10 queries) 1.00.

### 056 — every node table split into morsels per thread, 8 workers (2026-12-20)
Scope: AWS c7i.4xlarge host A (LDBC SF1, LDBC-shaped SF1, LSQB SF1) and r7i.4xlarge host R (scenario-medium), C1E and C6 disabled, warm, interpreted, 8 workers on 0-15, 4 interleaved rounds, the 054 tree, `scheduler.splitEveryNodeTable` off / on / on as noise twin; geomean ratio to native in the same session

| suite | off | on | on, noise |
|---|---|---|---|
| LDBC SF1 (30) | 0.64 | 0.64 | 0.65 |
| LDBC-shaped SF1 (18) | 1.03 | 1.02 | 1.02 |
| LSQB SF1 (9) | 0.96 | 0.96 | 0.96 |
| scenario-medium (37) | 0.27 | 0.26 | 0.26 |

On against off beyond 4 % with the twin agreeing: ic02 0.93; scenario `edge-aml-math` 0.87, hub filters 0.85-0.94. No loss beyond the noise band.

### 057 — constant divisors through their reciprocal (2026-12-20)
Scope: AWS c7i.4xlarge, C1E and C6 disabled, scenario-medium, warm, 4 interleaved rounds, medians of per-fork medians in ms, head / base (the 054 tree); interpreted from host B, eager from host A after the per-method read of the reciprocal; 1 worker on CPUs 2,3, 8 workers on 0-15

| query | interpreted t1 | eager t1 | interpreted t8 | eager t8 |
|---|---|---|---|---|
| node-deep-int | 38.6 / 47.4 | 25.6 / 32.3 | 4.92 / 6.42 | 3.63 / 4.46 |
| edge-deep-int | 482 / 569 | 342 / 395 | 67.8 / 77.4 | 52.0 / 62.2 |
| node-project | 9.34 / 12.45 | 6.69 / 9.03 | 1.65 / 2.04 | 1.28 / 1.57 |
| node-case | 86.5 / 85.4 | 28.0 / 30.9 | 11.13 / 11.24 | 3.91 / 4.27 |
| edge-case-sum | 4,772 / 4,763 | 1,225 / 1,247 | 655 / 652 | 175 / 178 |

JMH `ConstantDivisorBenchmark` (smoke, host B, 2,048 values): divide `INT64` 6.0 to 1.4-1.8 us, modulo `INT64` 6.0 to 2.2 us, modulo `INT32` 3.6 to 2.2 us, 0 B/op.

### 058 — span gap per batch density (2026-12-20)
Scope: AWS c7i.4xlarge host C, C1E and C6 disabled, scenario-medium, warm, 4 interleaved rounds, medians of per-fork medians in ms, head / base (the 057 tree, gap 64 always); 1 worker on CPUs 2,3 with an interpreted noise twin (0.98-1.01), 8 workers on 0-15 without one

| query | interpreted t1 | eager t1 | interpreted t8 |
|---|---|---|---|
| hub-sparse-1e-2-d01 | 13.24 / 14.26 | 12.99 / 14.07 | 10.07 / 10.97 |
| hub-sparse-1e-2-d04 | 17.84 / 21.42 | 17.36 / 21.15 | 14.67 / 18.34 |
| hub-sparse-1e-2-d16 | 29.08 / 35.25 | 28.24 / 34.11 | 26.49 / 33.27 |
| hub-sparse-1e-3-d16 | 7.46 / 7.71 | 7.05 / 7.24 | 4.43 / 4.55 |
| hub-sparse-1e-1-d04 (gap 64 both) | 56.93 / 57.28 | 47.15 / 47.15 | 8.18 / 7.81 |
| hub-sparse-1e-1-d16 (gap 64 both) | 130 / 131 | 102 / 102 | 17.96 / 17.68 |

### 060 — owned node-scan predicates by estimated pass fraction (2026-12-20)
Scope: AWS c7i.4xlarge host B, C1E and C6 disabled, scenario-medium (`score` uniform over 0.000..0.999, three projected INT64 sums) and LDBC SF1, warm, 4 interleaved rounds, medians of per-fork medians in ms, owned / sampled from one scratch build (threshold forced to 1.1 and 0); 1 worker on CPUs 2,3 with a sampled noise twin (0.99-1.04), 8 workers on 0-15

| query (kept) | eager t1 | interpreted t1 | eager t8 | interpreted t8 |
|---|---|---|---|---|
| node-pass-90 (90 %) | 35.49 / 27.85 | 34.68 / 26.86 | 4.72 / 3.74 | 4.68 / 3.63 |
| node-pass-50 (50 %) | 24.66 / 26.52 | 25.38 / 27.23 | 3.47 / 3.53 | 3.45 / 3.56 |
| node-pass-25 (25 %) | 19.87 / 20.62 | 20.75 / 21.31 | 2.70 / 2.90 | 2.88 / 2.99 |
| node-pass-10 (10 %) | 19.96 / 20.12 | 20.40 / 20.76 | 2.77 / 2.84 | 2.82 / 2.65 |
| node-pass-01 (1 %) | 11.98 / 12.19 | 13.56 / 13.58 | 1.77 / 1.82 | 1.90 / 1.94 |
| LDBC SF1 q08 | 0.548 / 0.570 | 0.569 / 0.580 | 0.487 / 0.499 | 0.498 / 0.496 |

### 061 — zone maps over floating and 128-bit statistics (2026-12-22)
Scope: AWS c7i.4xlarge host C, C1E and C6 disabled, scenario-medium with the load-order columns `seen`, `seq`, `level`, warm, 4 interleaved rounds, medians of per-fork medians in ms, head (061 with the covered-segment check) / base (the tree before 061), one session; 1 worker on CPUs 2,3, 8 workers on the rest; noise twin 0.99-1.02.

| query | eager t1 | interpreted t1 | interpreted t8 |
|---|---|---|---|
| node-zone-int128-1e-3 | 2.26 / 10.50 | 2.30 / 11.36 | 0.49 / 1.92 |
| node-zone-decimal-1e-3 | 6.35 / 11.47 | 6.61 / 12.06 | 0.99 / 1.75 |
| node-zone-double-1e-3 | 3.58 / 6.22 | 4.10 / 7.26 | 0.70 / 1.59 |
| node-zone-double-5e-1 | 9.81 / 9.67 | 10.37 / 10.35 | 1.66 / 1.66 |
| node-pass-01 | 9.97 / 9.87 | 10.72 / 10.58 | 1.65 / 1.67 |

With a per-batch walk over every segment (first gate, same host and plan): node-zone-double-5e-1 1.13-1.15 and node-pass-01 1.04-1.07 of base.

### 062 — dictionary evaluation of string predicates that may raise (2026-12-22)
Scope: AWS c7i.4xlarge host C, C1E and C6 disabled, scenario-medium, warm, 4 interleaved rounds, medians of per-fork medians in ms, head / base (the tree before 062), one session; 1 worker on CPUs 2,3, 8 workers on the rest; native 144 ms (t1) and 19.11 ms (t8).

| query | eager t1 | interpreted t1 | interpreted t8 |
|---|---|---|---|
| str-lower-utf8 | 18.31 / 193.70 | 19.28 / 194.75 | 2.70 / 25.67 |
| str-eq-utf8 | 16.65 / 17.44 | 17.71 / 17.81 | 2.51 / 2.43 |

Other string controls and node-bool 0.99-1.02; noise twin 0.99-1.08.

### 063 — time-respecting CSR decode fast path (2026-12-22)
Scope: AWS c7i.4xlarge host C, C1E and C6 disabled, temporal `medium`, interpreted, 1 worker on CPUs 2,3, warm, 4 interleaved rounds, medians of per-fork medians in ms, head (063 with 068 rule off, 069 and 070's later-reverted prefix skip) / base (the tree before 063), one session; noise twin 0.99-1.01.

| query | head / base | control (enumerate, then filter) |
|---|---|---|
| c02_paths_k2_count | 1,938 / 2,027 | 7,331 / 8,828 |
| c03_paths_k2_endpoints | 27.1 / 27.1 | 38.7 / 40.2 |
| c04_paths_k3_exists | 1,951 / 2,013 | 14,753 / 17,042 |
| c05_paths_k3_count | 1,989 / 2,085 | 14,525 / 16,882 |

### 065 — seal floor of a spillable consumer (2026-12-22)
Scope: laptop i5-1335U, one session, in-memory storage of `AccumulateSpillQueriesTest` (200,000 `P` nodes), `MATCH (a:P) OPTIONAL MATCH (a)-[:K]->(b:P) WHERE b.grp < 500 RETURN a.id, a.name, a.flag, b.id`, 3 workers, interpreted, before: 3 runs per limit, after: 5 runs per limit; indicative.

| limit | before: time, resets | after: time, resets, spilled / read back MB |
|---|---|---|
| 24 MiB | fails at pipeline start | fails at pipeline start |
| 28 MiB | (not run) | 0.42-1.01 s, 33-36, 40-43 / 69-88 |
| 32 MiB | 0.40-0.66 s with 36-40, and one run 201 s with 170,639 | 0.29-0.34 s, 14-34, 28-36 / 45-57 |
| 36 MiB | (not run) | 0.25-0.30 s, 10-14 |
| 40 MiB | 0.26 s, 31-33 | 0.24-0.26 s, 10-13 |

### 066/067 — spilling on and off at 4 and 1 GiB (2026-12-22)
Scope: AWS r7i.4xlarge host R, C1E and C6 disabled, SF1, interpreted, 4 workers on CPUs 2-6, 2 rounds, medians of per-fork medians in ms, one session, the working tree with 061-065, 069 and the later-reverted mechanisms of 068 and 070; nothing spilled except ic09 at 1 GiB with spilling on.

| query | default | 4 GiB off | 4 GiB on | 1 GiB off | 1 GiB on |
|---|---|---|---|---|---|
| lsqb-q7 | | 2,583 | 3,159 | | |
| lsqb-q8 | | 2,386 | 2,841 | | |
| ic01-friends-by-name | 10.6 | 10.6 | 13.4 | 10.6 | 13.3 |
| ic06-fof-tag-cooccurrence | 1,255 | 1,233 | 1,283 | 1,257 | 1,291 |
| ic07-recent-likers | 0.44 | 0.43 | 0.89 | 0.43 | 0.89 |
| ic09-fof-recent-comments | 2,144 | 2,212 | 2,228 | fails | 2,775 (600 MB spilled) |

### 069 — shared CSR group segments (2026-12-22)
Scope: AWS r7i.4xlarge host R (`fanout`) and c7i.4xlarge hosts A (LSQB SF1) and B (LDBC SF1), C1E and C6 disabled, interpreted, warm, 4 interleaved rounds, medians of per-fork medians in ms, head (063, 068 rule off, 069, 070's later-reverted prefix skip) / base (the tree before 063), one session per host; noise twins 0.99-1.01 (`fanout`), 0.99 (LDBC), 1.00 (LSQB).

| query | t1 | t4 |
|---|---|---|
| fanout d0001-two-hop | 1,070 / 1,444 | 338 / 452 |
| fanout d0016-two-hop | 687 / 935 | 303 / 396 |
| fanout d1024-two-hop | 450 / 473 | 323 / 343 |
| fanout d0001-count | 83.8 / 83.5 | 22.6 / 23.1 |
| LDBC SF1 30 queries, geomean ratio | 0.97 | 0.99 |
| LSQB SF1 q4, ratio to native (t1 / t8) | 2.59 (base 2.58) | 2.46 (base 2.44) |

### 070 — LSQB SF1 with 063, 068 (rule off), 069 and the prefix skip (2026-12-22)
Scope: AWS c7i.4xlarge host A, C1E and C6 disabled, LSQB SF1, interpreted, warm, 4 interleaved rounds, medians of per-fork medians, head / base (the tree before 063) and head / native, one session; 1 worker on CPUs 2,3, 8 workers on the rest; noise twin 0.99-1.01.

| query | head / base t1 | head / base t8 | head / native t1 | head / native t8 |
|---|---|---|---|---|
| q1 | 1.00 | 1.01 | 1.28 | 0.31 |
| q2 | 1.00 | 1.00 | 1.38 | 1.39 |
| q3 | 1.01 | 1.01 | 0.58 | 0.39 |
| q4 | 0.99 | 1.01 | 2.59 | 2.46 |
| q5 | 1.00 | 0.99 | 1.46 | 1.34 |
| q6 | 1.00 | 1.00 | 0.44 | 0.36 |
| q7 | 1.00 | 1.01 | 1.33 | 1.58 |
| q8 | 1.00 | 1.00 | 1.87 | 1.88 |
| q9 | 1.00 | 0.99 | 1.21 | 1.22 |

### 071 — weighted recursive walks, LDBC-shaped SF1 (2026-12-22)
Scope: AWS c7i.4xlarge, Xeon 8488C, C1E and C6 disabled, warm, 4 interleaved rounds, medians of per-fork medians in ms, one session per host; host B 1 worker (noise twin 0.99, 0.93-1.01), host C 4 workers.

| query | 1w off | 1w on | on/off | on/native | 4w off | 4w on | on/off | on/native |
|---|---|---|---|---|---|---|---|---|
| ic03 | 587 | 377 | 0.64 | 1.65 | 184 | 119 | 0.65 | 0.93 |
| ic05 | 7972 | 7767 | 0.97 | 2.10 | 2201 | 2180 | 0.99 | 2.02 |
| ic06 | 4373 | 1829 | 0.42 | 0.86 | 1499 | 695 | 0.46 | 1.08 |
| ic09 | 9559 | 8390 | 0.88 (noisy) | 1.65 | 2492 | 2495 | 1.00 | 1.69 |

### 072 — small-build queries, page-count cache (2026-12-22)
Scope: AWS c7i.4xlarge host C, Xeon 8488C, C1E and C6 disabled, LDBC SF1 regression, interpreted, warm, 4 interleaved rounds, medians of per-fork medians, head (page-count cache) / base, noise twin at 1 worker 0.98-1.02.

| query | native ms | head ms (1w) | head/base 1w | head/base 8w |
|---|---|---|---|---|
| q04 | 0.168 | 0.244 | 0.98 | 1.00 |
| q06 | 0.431 | 0.493 | 1.02 | 0.99 |
| q25 | 0.262 | 0.311 | 0.98 | 1.02 |
| q29 | 0.103 | 0.207 | 0.98 | 1.01 |
| q02 | 0.531 | 0.631 | 1.07 (spread 1.17) | 1.00 |
| q12 | 10.10 | 3.50 | 0.99 | 0.97 |
| q16 | 0.210 | 0.372 | 0.99 | 1.00 |
| q18 | 0.720 | 0.804 | 1.02 | 1.01 |

### 073 — integer key windows (2026-12-22)
Scope: AWS c7i.4xlarge, Xeon 8488C, C1E and C6 disabled, warm, 4 interleaved rounds, medians of per-fork medians, one session per host; host B 1 worker (noise twin 0.98-1.03), host C 8 workers; head / base (git HEAD without 071-080).

| query | key | 1 worker | 8 workers |
|---|---|---|---|
| LDBC-shaped SF1 bi01 | `INT32` in a window | 0.73 (55.8 to 40.7 ms) | 0.82 (6.93 to 5.70 ms) |
| temporal-medium a01, a03, a08 (+ controls) | `INT64` wider than a window | 1.00-1.01 | 0.98-1.07 (spread up to 1.12) |
| scenario-medium edge-group-channel / city | `INT8` / `STRING` | 1.01 / 1.00 | 1.01 / 1.00 |
| types-medium nine payload types | `INT8` | 0.95-1.02 | 0.98-1.04 |

### 075 — degree counts, LDBC-shaped SF1 (2026-12-22)
Scope: AWS c7i.4xlarge, Xeon 8488C, C1E and C6 disabled, warm, 4 interleaved rounds, medians of per-fork medians in ms, one session per host; host A, 1 and 4 workers, noise twin 1.00 (0.99-1.01).

| query | 1w off | 1w on | on/off | on/native | 4w off | 4w on | on/off | on/native |
|---|---|---|---|---|---|---|---|---|
| bi03 | 11.59 | 4.85 | 0.42 | 1.21 | 5.15 | 2.70 | 0.52 | 1.50 |
| bi02, bi05, bi06, ic04, ic07 | | | 0.99-1.01 | | | | 0.99-1.01 | |

### 077 — LSQB SF1 q5 with and without its end-inequality filter (2026-12-22)
Scope: AWS c7i.4xlarge, Xeon 8488C, C1E and C6 disabled, warm, 4 interleaved rounds, medians of per-fork medians in ms, one session per host; host C.

| query | eager 1w | interpreted 1w | eager 8w | interpreted 8w |
|---|---|---|---|---|
| q5 | 3,986 | 3,768 | 511 | 481 |
| q5 without the filter (`COUNT_EXTEND_CHAIN`) | 218 | 222 | 52.4 | 52.5 |

### 079 — top-k boundary flatten (2026-12-22)
Scope: AWS c7i.4xlarge, Xeon 8488C, C1E and C6 disabled, warm, 4 interleaved rounds, medians of per-fork medians in ms, one session per host; host A (gate, noise twin 0.99, 0.96-1.00) and host C (bound), LDBC-shaped SF1 and scenario-medium, 1 and 4 workers.

| query | workers | native | off | boundary | on/off | on/native | boundary + weighted walks |
|---|---|---|---|---|---|---|---|
| ic09 | 1 | 4972 | 8985 | 608 | 0.07 | 0.12 | 754 |
| ic09 | 4 | 1475 | 2378 | 383 | 0.16 | 0.26 | 401 |
| ic02 | 1 | 15.10 | 22.19 | 13.98 | 0.63 | 0.93 | 13.87 |
| ic02 | 4 | 5.36 | 9.95 | 9.95 | 1.00 | 1.86 | 10.04 |
| ic08 | 1 | 0.511 | 0.845 | 0.850 | 1.01 | 1.66 | 0.842 |
| hub-topk | 1 | 1523 | 808 | 380 | 0.47 | 0.25 | |
| hub-topk | 4 | 579 | 199 | 108 | 0.54 | 0.19 | |

Bound (host C): ic09 with `c.creationDate >=` its final 20th key as a predicate: 21.3 ms (1 worker), 7.7 ms (4 workers).

### 080 — per-operator cost units, LDBC and LSQB SF1 (2026-12-22)
Scope: AWS c7i.4xlarge host B, Xeon 8488C, C1E and C6 disabled, 1 worker, interpreted, warm, one profiled run per query after 1-2 runs, 57 queries; self time per unit, instances with at least 1 ms self time.

| operator and unit | instances | median ns | p90/p10 |
|---|---|---|---|
| probe per probe row | 33 | 624 | 367 |
| probe per output row | 33 | 210 | 46 |
| probe per (probe + output rows + bytes copied / 8) | 33 | 41 | 9 |
| probe per batch | 33 | 423 | 4 |
| build per build row | 29 | 401 | 50 |
| build per join-table byte | 29 | 2.5 | 12 |
| extension per input + output row | 53 | 31 | 105 |
| extension per batch | 53 | 605 | 31 |

Query-time prediction (summed self time): native weights with one scale median miss 3.30x (18/55 within 2x); per-type row constants leave-one-out 3.34x (16/55); queries of 20 ms or more 2.33x and 2.00x (10 and 11 of 22).

### 078 — fixed-width nested writes, scenario-medium (2026-12-22)
Scope: AWS c7i.4xlarge host C, Xeon 8488C, C1E and C6 disabled, warm, 4 interleaved rounds, medians of per-fork medians in ms, head / base (both writers at git HEAD), noise twin 0.99-1.00.

| query | native | eager head | eager base | interpreted head | interpreted base | 8w head/base |
|---|---|---|---|---|---|---|
| fuse-struct-output | 18.2 | 57.2 | 115 | 57.2 | 117 | 0.49 |
| fuse-list-output | 52.2 | 68.3 | 137 | 69.4 | 139 | 0.51 |
| fuse-string-output | 227 | 222 | 220 | 222 | 223 | 1.00 |
| fuse-repeated-call | 42.0 | 41.9 | 41.8 | 30.4 | 29.9 | 0.99 |
| fuse-partial-regex | 102 | 288 | 289 | 291 | 290 | 1.00 |

### 074 — counting a relationship table from CSR list lengths (2026-12-22)
Scope: AWS c7i (Xeon 8488C), C1E and C6 disabled, warm, 4 rounds, LSQB and LDBC SF1, interpreted, 1 worker (cpus 2-3) and 8 workers (cpus 2-9); base = tree before 074, same session; noise cell 0.98-1.02. Medians in ms.

| query | native t1 | base t1 | head t1 | head/base t1 | head/base t8 | head/native t8 |
|---|---|---|---|---|---|---|
| lsqb Comment replyOf Message | 2.21 | 12.37 | 1.72 | 0.14 | 0.22 | 0.18 |
| ldbc replyOfPost | 0.512 | 3.91 | 1.00 | 0.26 | 0.42 | 0.56 |
| lsqb knows | 0.010 | 0.121 | 0.089 | 0.74 | 0.94 | 13.41 |
| lsqb Message hasTag Tag | 0.013 | 0.145 | 0.100 | 0.69 | 0.94 | 11.17 |
| ldbc postHasTag | 0.013 | 0.145 | 0.097 | 0.67 | 0.93 | 11.26 |
| floor `RETURN 1` | 0.005 | 0.054 | 0.054 | 1.00 | 0.96-1.01 | 11.6-11.7 |

### 101 — weighted walks and top-k boundaries on by default (2026-12-23)
Scope: AWS c7i host B (Xeon 8488C), C1E and C6 disabled, warm, 4 rounds, LDBC-shaped SF1 (plan-changed queries + ic04) and scenario medium (hub-topk + hub-sparse), interpreted, 1 worker (cpus 2-3) and 8 (cpus 2-9); noise 0.98-1.01. Medians in ms.

| query | native t1 | off t1 | on t1 | on/off t1 | native t8 | off t8 | on t8 | on/off t8 |
|---|---|---|---|---|---|---|---|---|
| ic01 | 368 | 31.00 | 14.15 | 0.46 | 155 | 8.81 | 5.28 | 0.60 |
| ic02 | 15.28 | 22.82 | 14.22 | 0.62 | 4.06 | 7.63 | 7.65 | 1.00 |
| ic03 | 231 | 587 | 376 | 0.64 | 124 | 114.8 | 75.1 | 0.65 |
| ic05 | 3,681 | 8,004 | 7,689 | 0.96 | 595 | 1,166 | 1,157 | 0.99 |
| ic06 | 2,120 | 4,369 | 1,808 | 0.41 | 424 | 966.5 | 339.8 | 0.35 |
| ic09 | 5,039 | 8,902 | 611 | 0.07 | 901 | 1,360 | 350 | 0.26 |
| ic11 | 12.60 | 13.44 | 9.26 | 0.69 | 10.99 | 5.69 | 5.20 | 0.91 |
| hub-topk | 1,562 | 847 | 397 | 0.47 | 432 | 113.6 | 67.6 | 0.60 |

### 102-116 — series head against the 101 tree (2026-12-24)
Scope: AWS c7i.4xlarge (Xeon 8488C), C1E and C6 disabled, Temurin 25, interpreted, warm, two rounds per head cell, one round per same-host base cell; head = 102, 103, 104, 106, 108, 110, 111 (opt-in, off), 115 and 116 applied (105 and 107 not kept). Base = the 101 tree. Hosts of the class differ (temporal c02/c05 on host C 6-10 % slower than on host A for the same tree, LSQB within 1-2 %), so every ratio below is same host. Noise twins of the head 0.99-1.01 (geomean), single queries 0.93-1.05. Per-change cells are in each change's design.

| LSQB SF1 | q1 | q2 | q3 | q4 | q5 | q6 | q7 | q8 | q9 | geomean |
|---|---|---|---|---|---|---|---|---|---|---|
| head / base, 1 worker | 1.01 | 0.89 | 0.99 | 0.80 | 0.85 | 0.81 | 0.97 | 0.97 | 0.96 | 0.91 |
| head / base, 8 workers | 1.01 | 0.93 | 0.85 | 0.80 | 0.26 | 0.44 | 0.99 | 1.00 | 0.88 | 0.74 |
| head / native, 8 workers | 0.30 | 1.29 | 0.32 | 1.88 | 0.21 | 0.02 | 1.44 | 1.93 | 0.20 | 0.43 |

LDBC SF1 regression (30 queries), head / base on host B: geomean 0.957 at 1 worker and 0.979 at 8, single queries 0.76-1.06 (q15 0.76 and q22 0.78 at 1 worker; q01 1.06 at 8 workers, a 0.2 ms query). Temporal medium c02/c05 at 1 worker, head / base on host C: 0.98, 1.02, controls 1.04 and 1.04; a same-session attribution with each change's switch off (102, 103, 104, 105, 106, 108, 110, 116) moved no query beyond the head noise twin (0.93-1.04), so no change of the series is charged with a temporal cost. LDBC-shaped SF1 head / native at 8 workers: bi04 0.74, ic05 0.42, ic09 0.08, ic13 0.58.

### 117 — bidirectional shortest search (2026-12-24)
Scope: AWS c7i.4xlarge host A, C1E/C6 off, interpreted, warm, head session `head-117-131` two rounds against base `base-117-131` same host; LDBC-shaped SF1 ic13, two rounds, one fork per round.

| workers | bidirectional | one-sided (switch) | ratio |
|---|---|---|---|
| 1 | 0.27 ms | 2.41 ms | 0.11 |
| 8 | 0.29 ms | 2.43 ms | 0.12 |

List entries per execution (exact): 21,518 one-sided, 330 bidirectional.

### 316 — heap share of the process memory limit (2026-12-27)
Scope: maintainer laptop, dev container, JDK 25 G1, Python package, LSQB SF1 native v49 (`sf1.lbdb`), interpreted, default rules, one run per query after one open, heap peaks after a forced GC per query; a correctness probe, not a benchmark. Queries LSQB q1, q2, q4, q5, q6, q7 and an ORDER BY ... LIMIT 100,000 over `Message`.

| Process limit | Heap (-Xmx) | Data budget | Old gen peak | Eden peak | Execution high water |
|---|---|---|---|---|---|
| 1 GiB | 256 MiB | 640 MiB | 11-22 MiB | 4-90 MiB | 66-632 MiB (q6 denied) |
| 4 GiB | 1 GiB | 2,944 MiB | 7-22 MiB | 5-170 MiB | 66-1,650 MiB |

The split (a quarter within 256 MiB..8 GiB) was kept: the run covers neither code generation, nor many connections, nor large string results, nor the TUI. Re-open with a run that covers those at the target scales.

### 323 — plan cache by query text, repeated query text (2026-12-27)
Scope: maintainer laptop, dev container, Python package (`execute` with the query text every call, as the benchmark harness does), FinBench SF0.1, 12 workers, interpreted, default rules, one session, 60 warm-up + 40 measured executions cycling the five official bindings, CPU frequency not pinned; smoke, laptop, proportions only. "Before" is the same setup earlier the same day, after change 378, without the cache. Times in ms (prepare / total).

| Query | Before | With the plan cache |
|---|---|---|
| tcr1 | 14.0 / 35.2 | 0.32 / 17.2 |
| tcr2 | 18.5 / 35.7 | 0.27 / 15.3 |
| tcr3 | 6.4 / 20.0 | 0.22 / 13.6 |
| tcr5 | 12.3 / 27.8 | 0.21 / 13.7 |
| tcr8 | 17.8 / 45.1 | 0.21 / 23.4 |
| tsr1 | n/a / 1.85 | 0.05 / 0.72 |

A hit costs the text lookup and one statistics collection. The run phase is unchanged (drafts 398-401). Re-open with the AWS matrix (`aws-all-main` setup) for absolute numbers.

### 398 — path values read in parts (2026-12-28)
Scope: the 323 setup (maintainer laptop, Python package, FinBench SF0.1, 12 workers, interpreted, default rules, 60 warm-up + 40 measured executions, one session, CPU frequency not pinned); smoke, proportions only. Total ms per execution; all runs return the same rows.

| Query | After 323 | After 398 |
|---|---|---|
| tcr1 | 17.2 | 12.0 |
| tcr2 | 15.3 | 6.6 |
| tcr3 | 13.6 | 1.5 |
| tcr5 | 13.7 | 5.3 |
| tcr8 | 23.4 | 6.5 |
| tsr1 | 0.72 | 0.75 |

Left in tcr1: the SIGN_IN build scanning every account (draft 400) and the windowed TRANSFER relationship build (draft 401 avoids tracking). Re-open with the AWS matrix.

### 400/401 — FinBench after probe-to-build over recursive probes and the TRAIL/WITH time-respecting rewrite (2026-12-28)
Scope: the 398 setup (laptop, Python package, FinBench SF0.1, 12 workers, interpreted, default rules, 60 warm-up + 40 measured executions, one session, CPU frequency not pinned, about 4 GHz seen); smoke, proportions only, no HEAD-vs-HEAD cell. Total ms; same row counts.

| Query | After 398 | After 401 |
|---|---|---|
| tcr1 | 12.0 | 10.3 |
| tcr2 | 6.6 | 4.9 |
| tcr3 | 1.5 | 2.1 |
| tcr5 | 5.3 | 6.9 |
| tcr8 | 6.5 | 6.6 |

400 changes no FinBench plan (see draft 405). 401 applies to tcr1 and tcr2 only, so the tcr3 and tcr5 differences are session noise. What remains in tcr1 and tcr2 is the build that scans every account (draft 405). Re-open with the AWS matrix.

### 402 — warm prepare time (2026-12-28)
Scope: maintainer laptop, dev container, JDK 25, `Connection.prepare` in a loop with the plan cache off (PrepLoop: 5 s warm-up, then 8 s per suite cycling its queries), default rules, the ladybug4j-benchmark SF0.1 databases (LDBC harness queries, LSQB, FinBench, SNB Interactive and BI with parameters inlined; bi15/19/20 do not parse), one fork per jar, CPU frequency not pinned and throttled (0.6-0.9 GHz seen), so proportions only. Base is the tree before 402; same session, the base jar, the 402 jar and the 402 jar again (noise cell). Geomean prepare ms per suite:

| Suite | Queries | Before 402 | After 402 | Ratio | Noise cell (402 vs 402) | Range |
|---|---|---|---|---|---|---|
| LDBC (harness) | 30 | 1.38 | 1.05 | 0.77 | 0.95 | 0.49 (q07) - 0.93 |
| LSQB | 9 | 6.50 | 3.79 | 0.58 | 1.00 | 0.47 - 0.69 |
| FinBench | 18 | 3.19 | 1.89 | 0.59 | 1.04 | 0.31 - 0.83 |
| SNB Interactive | 21 | 4.89 | 2.62 | 0.54 | 1.07 | 0.23 - 0.81 |
| SNB BI | 17 | 18.46 | 8.80 | 0.48 | 0.91 | 0.26 - 0.73 |

Largest single prepares after 402 (ms, earlier session of the same day): bi17 111 (from 174), bi3 54, bi10 40, bi14 27, lsqb q3 23, q1 19, ic1 7.5 (from 19), tcr9 3.0 (from 7.1). JMH `PrepareBenchmark` smoke (one fork, 3 iterations, GC profiler, laptop): allocation per prepare q07 12.5 MB (24.2 before), q10 3.0 MB (5.0), q17 1.1 MB, q24 1.0 MB, q28 2.9 MB; times 7.0/2.4/1.4/1.3/3.0 ms with wide error bars. `GreedyJoinOrderBound` against the 402 default, the same setup, 10 s per suite: bi10 0.46, bi14 0.67, ic12 0.72, ic4 0.75, bi7 0.75, lsqb q4 0.84, q1 0.88, against bi16 1.14, bi18 1.15, lsqb q3 1.14, q2 1.23, the rest within 0.93-1.07; candidates built on graphs of 7+ variables 0.66x. Re-open with the AWS matrix for absolute numbers and for cold processes (draft 406).

### 405 — uncapped correlated domains (2026-12-28)
Scope: maintainer laptop, dev container, JDK 25, SF0.1 databases of the benchmark project, 12 workers, warm, plan cache off; one JVM with three databases (rule off, off again as the noise cell, rule on), 11 interleaved rounds of 3 executions (prepare plus run) per query after 6 warm-up executions each; median of the round means in ms. CPU frequency varied during the session, so only same-round ratios count. Queries are the 23 corpus queries whose plan the rule changes, plus FinBench tcr1/tcr2 variants with wider windows and busier seeds that return rows (the official first bindings return none). Rows are equal with and without the rule on all 103 plannable corpus queries and the variants.

| Query | Off | Noise | On | On/off |
|---|---|---|---|---|
| tcr1 | 20.524 | 0.919 | 11.100 | 0.541 |
| tcr2 | 11.761 | 1.004 | 12.927 | 1.099 |
| tcr4 | 14.896 | 1.204 | 14.970 | 1.005 |
| tcr6 | 5.898 | 1.130 | 6.599 | 1.119 |
| tcr1_4817444226402879453 | 10.489 | 1.088 | 10.387 | 0.990 |
| tcr1_4865013497466979764 | 7.631 | 1.015 | 7.416 | 0.972 |
| tcr1u | 13.657 | 1.010 | 12.902 | 0.945 |
| tcr1w | 8.387 | 1.077 | 7.188 | 0.857 |
| tcr2b | 7.982 | 1.011 | 9.553 | 1.197 |
| tcr2w | 11.293 | 0.950 | 11.367 | 1.007 |
| q7 | 143.977 | 1.011 | 163.949 | 1.139 |
| ic1 | 43.881 | 0.923 | 45.820 | 1.044 |
| ic3 | 435.154 | 0.989 | 621.146 | 1.427 |
| ic5 | 1190.968 | 1.007 | 2631.360 | 2.209 |
| ic6 | 337.985 | 1.012 | 156.831 | 0.464 |
| ic7 | 920.769 | 0.999 | 880.956 | 0.957 |
| ic9 | 63.669 | 1.017 | 56.344 | 0.885 |
| ic10 | 53.617 | 0.972 | 56.481 | 1.053 |
| ic14 | 134.883 | 0.978 | 102.183 | 0.758 |
| is2 | 576.052 | 0.998 | 311.635 | 0.541 |
| bi2 | 16.638 | 1.044 | 8.453 | 0.508 |
| bi4 | 727.131 | 0.969 | 697.808 | 0.960 |
| bi5 | 39.357 | 0.983 | 22.477 | 0.571 |
| bi6 | 29.704 | 1.021 | 16.449 | 0.554 |
| bi8 | 45.922 | 0.913 | 42.790 | 0.932 |
| bi11 | 29.428 | 0.994 | 29.440 | 1.000 |
| bi13 | 74.014 | 1.045 | 82.878 | 1.120 |
| bi14 | 137.797 | 0.980 | 72.134 | 0.523 |
| bi16 | 25.798 | 0.994 | 15.984 | 0.620 |

Geomeans: SNB (18 queries) 0.822, noise 0.990; FinBench (10) 0.954, noise 1.038; LSQB q7 1.139. Re-open on AWS at SF1 and above before any default change.

### 322 — closed-intersect multipliers, LSQB SF1 (2026-12-28)
Scope: maintainer laptop, dev container, JDK 25, LSQB SF1 database, 1 worker, warm, plan cache off, mean of 2 runs per pass, two passes. The host was under heavy outside load: the same cell differed between passes by up to 4.45x, so only lsqb-q3, whose plan the fix changes, is read; the rest needs the AWS gate.

| lsqb-q3 rule set | pass 1 ms | pass 2 ms |
|---|---|---|
| default | 1,931 | 1,892 |
| closure | 1,177 | 1,176 |
| moments | 3,548 | 2,820 |
| moments + closure | 997 | 965 |
| bb | 1,960 | 1,943 |
| bb + closure | 1,314 | 1,219 |

Before the fix, `moments + closure` / `moments` was 1.22 on the laptop and 1.24 on AWS.

### 408 — path-property build masks, FinBench and SNB SF0.1 (2026-12-28)
Scope: maintainer laptop, dev container, JDK 25, SF0.1 databases, 12 workers, warm, plan cache off, outside load average 14-17. One JVM with three databases: unmasked, unmasked again (the noise cell), and masked, switched by a temporary property. 15 and 21 interleaved rounds of 5 executions (prepare plus run); median of the round means. Ratios are masked / unmasked.

| Query | Pass 1 | Noise | Pass 2 | Noise |
|---|---|---|---|---|
| tcr8 | 0.777 | 1.007 | 0.730 | 0.999 |
| tcr8b | 0.881 | 1.004 | 0.796 | 0.957 |
| tcr8w | 0.997 | 0.993 | 1.145 | 1.160 |
| tcr5 | 0.850 | 1.094 | 0.928 | 0.871 |
| ic14 | 0.847 | 0.849 | | |

### 416-420 — SNB, FinBench and custom/boolean after SIP, value-join, key-dependency, limit and constant-folding changes (2026-12-28)
Scope: maintainer laptop, dev container, JDK 25, SF0.1 databases, 16 workers, warm, `time.py` (3-4 rounds of 3-5 passes over 5 bindings, minimum), HEAD 73fa78d2 against the tree with 416-420, two interleaved passes, same session; not an AWS gate. Rows identical everywhere. custom/boolean: single-JVM runs of 30 rounds of 10 queries, last three rounds, one mode per JVM.

| Query | HEAD ms | 416-420 ms | Change | Native (AWS) ms |
|---|---|---|---|---|
| ic3 | 491-511 | 91-103 | 416 | 51.8 |
| is2 | 504-528 | 4.9-19.2 | 419 | 12.8 |
| ic7 | 778-793 | 76-79 | 417 | 36.5 |
| ic14 | 127-137 | 45-46 | 417 | |
| bi4 | 697-736 | 662-669 | 417 | |
| bi8 | 27.5 | 27.7-28.0 | 417 (one build group) | |
| ic5 | 1,684-1,714 | 1,623-1,647 | 418 | |
| b3 eager | 9.1-9.9 | 5.6-5.8 | 420 | |
| b7 eager | 31.3-32.5 | 19.2-20.4 | 420 | |
| b9 eager | 43.5-48.6 | 19.0-19.4 | 420 | |

Within noise: ic1, ic10, ic12, is7, tcr1/2/8/11, bi2/3/9/11/13, b1, b5 (interpreted and eager).

### 426 — null tests and predicate-only columns, SNB SF0.1 scans (2026-12-28)
Scope: maintainer laptop, dev container, JDK 25, SNB SF0.1, 16 workers, warm (40 runs), best of 7, one JVM per side, same session; the tree with 416-420 against the tree with 426; not an AWS gate. `count(*)` over the predicate.

| Predicate | before ms | after ms |
|---|---|---|
| `MATCH (m:Post:Comment)`, none | 2.5 | 2.3 |
| `m.content IS NOT NULL` | 20.1 | 1.5-1.8 |
| `m.content IS NULL` | 8.7 | 1.8 |
| `m.locationIP IS NOT NULL` | 21.0 | 1.3 |
| `m.creationDate IS NOT NULL` | 9.8 | 1.3 |
| `size(m.content) = 0` | 9.6 | 3.2 |
| `MATCH (p:Person) WHERE p.email IS NOT NULL` (`STRING[]`) | 3.1 | 0.8 |

Query level (best of two passes, up to five bindings, same rows): bi1 7.2 to 5.9 ms; 27 other SNB and FinBench queries within noise (tcr10's short-run gap was JIT warm-up: 1.21-1.25 against 1.26 ms after 900 warm executions).

### 427 — recursive walks from the smaller masked end, SNB SF0.1 (2026-12-28)
Scope: maintainer laptop, dev container, JDK 25, SNB SF0.1, 16 workers, warm, two passes of three rounds over up to five bindings, same session, the tree with 426 against the tree with 427; same rows; not an AWS gate.

| Query | before ms | after ms | reversed |
|---|---|---|---|
| bi12 | 171.8 / 173.8 | 26.5 / 24.2 | yes |
| bi3 | 34.3 / 34.1 | 19.6 / 19.3 | yes |
| bi17 | 211.3 / 207.8 | 226.9 / 209.4 | yes (not its cost) |

ic3, ic5, ic11, ic12, bi4 and bi9 never reverse and move within noise (ic12 checked per binding over 15 warm rounds).

### 429 — re-planning after one-row results, SNB SF0.1 (2026-12-28)
Scope: maintainer laptop, dev container, JDK 25, SNB SF0.1, 16 workers, warm, `time2.py` (4 rounds of 5 passes over up to 5 bindings, minimum), the tree with 427 against the tree with 429, two passes, same session; same rows; not an AWS gate.

| Query | before ms | after ms | split |
|---|---|---|---|
| bi4 | 624.0 / 587.9 | 158.8 / 154.8 | `collect(forum.id)` |
| ic12 | 200.7 / 209.4 | 66.2 / 68.9 | `collect(tag.id)` |
| bi1 | 9.7 / 10.2 | 8.2 / 8.6 | `count(message)` |

bi10, bi12 and is6 within noise. Row digests equal on every SNB Interactive, SNB BI, FinBench and LSQB SF0.1 query (bi15, bi19 and bi20 do not parse in either build).

### 428 — masked closing builds, SNB SF0.1 (2026-12-28)

Laptop, 16 workers, warm, mean over 5 bindings, min of 3 rounds of 5; base = the tree after 429; two sessions each. Plans changed across the 70-query corpus: bi17, bi18 only; row digests equal.

| Query | base ms | rule ms |
|---|---|---|
| bi17 | 60.6 / 74.5 | 30.1 / 31.2 |
| bi18 | 29.7 / 33.5 | 21.6 / 21.9 |
| ic14 (control) | 52.8 / 61.6 | 52.6 / 54.3 |
| bi14 (control) | 92.8 / 99.5 | 91.3 / 94.8 |

Without the earlier-part exclusion: ic14 276 ms, bi14 182 ms (20-million-row probe). Scope: one laptop session; AWS and SF1 not run.

### 411-1 — C2 of generated stage methods (2026-12-29)
Scope: AWS c7i.4xlarge host C, C1E/C6 disabled, Temurin 25.0.4.1; 1 worker on CPUs 2,3; one fork per query, warm-up 10-30 s, 10+ runs; JFR `jdk.Compilation` (threshold 0), `jdk.Deoptimization`, `ladybug4j.RegionCompile`; tree before the 411 changes; one session, smoke scale, not a gate. Values are min / median / max over the forks that defined a generated class; "first C2" is from the stage's definition to the first level-4 compilation of a method of a `codegen.generated` class.

| Set, mode | Forks | Classes per query | C2 time of one stage method | First C2 after definition | Deopts |
|---|---|---|---|---|---|
| LDBC SF1, eager | 25 | 1 / 1 / 3 | 0.3 / 7.2 / 30.8 ms | 0.61 / 1.42 / 15.4 s | 0 |
| LDBC SF1, adaptive (before 411) | 29 | 1 / 2 / 5 | 0.3 / 6.9 / 32.5 ms | 0.12 / 2.33 / 15.8 s | 0 |
| temporal-medium, eager | 28 | 1 / 2 / 6 | 0.2 / 8.5 / 130 ms | 0.20 / 0.92 / 4.65 s | 0 |
| temporal-medium, adaptive (before 411) | 30 | 1 / 3 / 7 | 0.2 / 8.3 / 111 ms | 0.13 / 1.19 / 5.44 s | 0 |
| scenario-medium, eager | 46 (5 without a C2) | 1 / 1 / 17 | 0.2 / 8.7 / 66 ms | 0.22 / 0.60 / 4.44 s | 0 |
| scenario-medium, adaptive (before 411) | 47 (5 without a C2) | 1 / 1 / 17 | 0.2 / 8.7 / 56 ms | 0.13 / 0.66 / 3.97 s | 0 |
| types-medium core, eager | 52 (3 without a C2) | 1 / 1 / 3 | 0.3 / 13.1 / 37 ms | 0.31 / 0.70 / 2.08 s | 0 |

### 411-10 — adaptive default gate, run 3 (2026-12-29)
Scope: AWS c7i.4xlarge (Xeon 8488C), C1E/C6 off, Temurin 25.0.4.1; one session per host; 1 worker on CPUs 2,3 and 8 workers on 0-15; warm (10-30 s warm-up, 10+ runs, 3-20 s measured); one fork per query per cell and round; ratio = geomean of per-query medians of round medians; "base" = the tree before 411-5/6/7/10, "new" = the tree with them. Not the maintainer's matrix (no SF0.1, no cold cells, one fork).

| Set | new adaptive / new interpreted | new adaptive / base adaptive | base adaptive / base interpreted | eager / interpreted | 8 workers: adaptive / interpreted | noise twin |
|---|---|---|---|---|---|---|
| LSQB SF1 (9 queries) | 1.007 | 0.998 | 1.015 | 1.015 | 1.017 (q5 1.10) | 1.009 |
| LDBC SF1 (30 queries), round 1 | 0.996 | 0.999 | 1.015 | 0.987 | 1.009 | 1.002 |
| LDBC SF1, round 2, adjacent cells only | 1.002 | - | - | 0.982 | 0.999 | - |
| Temporal medium (30 queries), round 2 | 0.813 | 0.982 | 0.831 | 0.824 | 0.836 | 0.999 |
| Types medium (96 queries), round 1 | 0.910 | 0.997 | 0.910 | 0.910 (second host) | 0.922 (second host) | - |
| Fan-out grid (24 queries), 4 rounds | 0.874 | 0.996 | - | 0.877 | - | - |
| Scenario (49 queries), 1 round, drift-corrected estimate | ~0.85 (raw 0.818) | ~0.975 (raw 1.008) | ~0.91 (raw 0.876) | ~0.83 (raw 0.858) | ~0.92 (raw 0.890) | 1.176 (drift) |

LDBC round 2 drifted 10-15 % after 05:40Z (noise twin included), so only adjacent cells are compared there; temporal round 1 drifted the other way and is not used. Types at 8 workers: `*-filter-10` lose 10-32 % (f 1.32, d 1.19, dn 1.17, u16 1.15, i16 1.13, i128 1.11, u32 1.10; i64 0.70): the scan's generated predicate always runs in adaptive mode; the interpreted dense kernel costs about a third less per execution at 8 workers than at 1 (cause not found). Scenario needs a rerun on a host without drift.

### 411-30 — shared preferred path gate (2026-12-29/30)
Scope: AWS c7i.4xlarge, C1E/C6 off; one fork per query per cell and round, four rounds; warm (10-20 s warm-up, 10 runs, 3-10 s measured); 1 worker on CPUs 2,3, 8 workers on 0-15; base = the 411-10 tree, mid = 411-30, head = 411-30 and 411-31, one session per suite; ratio = geomean of per-query medians of round medians.

| Set | mid / base | head / base | head twin / head | mid / eager | adaptive head / interpreted | eager / interpreted | 8 workers head / base |
|---|---|---|---|---|---|---|---|
| LDBC SF1 (30) | 1.000 | 1.007 | 0.994 | 1.001 | 1.012 | 1.005 | 0.998 |
| LSQB SF1 (9) | 0.996 | 0.992 | 1.002 | 0.999 | 1.010 | 1.014 | 0.978 |
| Temporal medium (30) | 0.981 | 1.028 | 0.986 | 0.981 | 0.852 | 0.829 | 1.000 |
| Fan-out grid (24) | 0.993 | 0.981 | - | 0.996 | 0.866 | 0.880 | - |

Temporal a06_ctl and a14_ctl are bimodal per fork, settling on the generated path (1.5 s, 2.9 s) or the interpreted one (3.0 s, 5.4 s): rounds on the slow mode were a06_ctl base 0/4, mid 0/4, head 3/4, twin 0/4; a14_ctl base 3/4, mid 0/4, head 4/4, twin 4/4.

### 411-31 and 411-32 — warm operator stages gate (2026-12-29/30)
Scope: AWS c7i.4xlarge, C1E/C6 off; one fork per query per cell and round, four rounds; warm (10-20 s warm-up, 10 runs, 3-10 s measured); 1 worker on CPUs 2,3, 8 workers on 0-15; base = the 411-31 tree, head = 411-32, twin = head again, one session per suite and host; ratio = geomean of per-query medians of round medians. Cold forks: four processes per query and cell, one cold run then 20 timed runs, 1 worker. Compute = 12 expression-heavy queries over LDBC SF1 run from the gate kit, not committed (draft 442).

| suite (queries) | head / base | twin / head | head / base, 8 workers | adaptive / interpreted | eager / interpreted | head / min(interpreted, eager) |
|---|---|---|---|---|---|---|
| LDBC SF1 (30) | 1.001 | 0.994 | 1.002 | - | - | - |
| LSQB SF1 (9) | 0.994 | 0.997 | 0.977 | - | - | - |
| Temporal medium, no controls (15) | 0.999 | 1.000 | 1.000 | 0.787 | 0.793 | 0.999 |
| Compute (12) | 0.936 | 1.000 | 1.017 | 0.810 | 0.825 | 0.983 |
| Fan-out grid (24) | 1.000 | 1.012 | 0.987 | 0.872 | 0.881 | 0.995 |
| Types medium (11) | 1.025 | 0.992 | 0.977 | 0.860 | 0.854 | - |

| cold forks | first run head / base | 20 runs head / base | 20 runs head / min(interpreted, eager) | base / min |
|---|---|---|---|---|
| Temporal | 0.991 | 0.996 | 1.055 | 1.059 |
| Compute | 0.999 | 1.015 | 1.106 | 1.089 |
| Fan-out | 1.004 | 1.008 | 0.995 | 0.988 |

Compute b1-bool-knows is bimodal on the base (116, 152, 201, 204 ms per round) and not on head (118-134 ms). Types 1.025 is round drift: per round head / base 0.989, 1.05, 1.005, 1.018 against twin / base 1.004, 1.049, 0.995, 1.005. Compute with 8 workers is 1.002-1.017 per round with no 8-worker twin. In cold processes adaptive reaches the generated path late on boolean queries (b1 18.5 s over 20 runs against eager 14.1 s; b3 21.6 s against 13.7 s); draft 444.

### 411-17 — scan predicate path choice gate (2026-12-30)

AWS c7i host C, cpuidle C1E/C6 disabled, base 411-32 tree, types-medium, three rounds (kit floor windows), median of round medians.

| types-medium (26 queries) | head adaptive / interpreted | head adaptive / base | base / interpreted |
|---|---|---|---|
| 1 worker, geomean | 0.823 | 1.001 | 0.822 |
| 8 workers, geomean | 0.887 | 0.984 | 0.902 |
| 8 workers, f / d | 1.020 / 1.019 | 0.800 / 0.827 | 1.275 / 1.231 |
| 8 workers, i8 / u8 | 1.019 / 1.024 | 1.306 / 1.342 | 0.780 / 0.763 |
| 1 worker, dt / i32 (largest wins) | 0.504 / 0.515 | 1.032 / 1.037 | 0.488 / 0.497 |

Regression, head adaptive with 1 worker against the 411-32 head cells of the previous gate (host A): LDBC SF1 1.072 (n = 30; q22 0.32 vs 0.17 ms, q27 0.78 vs 0.32 ms), LSQB SF1 1.006 (n = 9). Scope: one host, one session; the q22/q27 gap was not reproduced on the maintainer's laptop and the same-host base rerun was not taken.

### 438, 439, 441 — to-one extensions, short walk unrolling, correlated key masks (2026-12-30)

AWS c7i.4xlarge (eu-west-1), C1E and C6 idle states disabled, matrix plan `gate-438-441-planner-fixes`, adaptive, cpus 2-3 (1 worker) and 2-9 (8 workers), 4 rounds of one fork each, warm median of the per-fork medians (ms). Base = the same tree with the rules off; LDBC regression queries and LDBC-shaped queries on `ldbc-snb-sf1`, temporal controls on `temporal-medium` (10 M transfers). Unordered checksums equal in every cell. Noise twin at 8 workers: within 0.89-1.03 (ic12 0.89, every other query 0.97-1.03).

| Query | workers | base | ToOneExtensions | + ToOneExtensionCosts | CorrelatedKeyMasks |
|---|---|---|---|---|---|
| q01 | 1 / 8 | 0.19 / 0.19 | 0.21 / 0.20 | 0.21 / 0.21 | |
| q18 | 1 / 8 | 0.68 / 0.68 | 0.39 / 0.39 | 0.40 / 0.39 | |
| q19 | 1 / 8 | 2.35 / 1.81 | 1.65 / 1.20 | 1.67 / 1.21 | |
| q22 | 1 / 8 | 0.34 / 0.23 | 0.36 / 0.25 | 0.36 / 0.26 | |
| q30 | 1 / 8 | 157 / 25.1 | 154 / 24.7 | 439 / 69.7 | |
| sc2 | 1 / 8 | 945 / 121 | 77.5 / 10.2 | 79.0 / 10.1 | 933 / 121 |
| sc4 | 1 / 8 | 240 / 42.2 | 246 / 41.9 | 169 / 22.5 | 237 / 44.1 |
| bi05 | 1 / 8 | 37.5 / 6.98 | 30.3 / 5.79 | 30.0 / 5.80 | 37.9 / 6.95 |
| bi06 | 1 / 8 | 732 / 101 | 765 / 105 | 575 / 80.5 | 720 / 109 |
| bi07 (BI5) | 1 / 8 | 989 / 143 | 982 / 139 | 990 / 144 | 26.0 / 13.0 |
| ic12 | 1 / 8 | 137 / 119 | 120 / 103 | 117 / 111 | 143 / 128 |

| Query (8 workers) | base | UnrollShortWalks | noise twin |
|---|---|---|---|
| c01_ctl | 8,090 | 82.8 | 80.2 |
| c02_ctl | 7,982 | 46.4 | 46.8 |
| c03_ctl | 21.2 | 9.56 | 8.76 |
| c01 (time-respecting twin, unchanged plan) | 2,807 | 2,530 | 2,481 |

At 1 worker with `UnrollShortWalks`: c01_ctl 518 ms, c02_ctl 358 ms, c03_ctl 17 ms (no base cell). q01's loss under `ToOneExtensions` (every fork slower): an extra `FLATTEN` above the to-one scan for the hash-join key and 49 native owners instead of 26 per execution (single-process profile, same instance).

### 440 — source-parallel plain walks (2026-12-30)

AWS c7i.4xlarge (eu-west-1), C1E and C6 disabled, matrix plan `gate-440-parallel-walk-sources`, adaptive, 8 workers on cpus 2-9, 4 rounds of one fork each, warm median of fork medians (ms); `UnrollShortWalks` off so the temporal controls stay recursive. Unordered checksums equal in every cell.

| Query | serial sources | parallel sources | noise twin (parallel) |
|---|---|---|---|
| temporal c02_ctl | 8,191 | 2,582 | 2,618 |
| temporal c03_ctl | 22.1 | 21.0 | 20.0 |
| temporal c05_ctl | 14,281 | 4,482 | 4,452 |
| temporal c08_ctl | 24,226 | 7,377 | 7,570 |
| ic01 | 4.78 | 4.75 | 4.91 |
| ic03 | 52.7 | 53.4 | 54.2 |
| ic05 | 221 | 213 | 219 |
| ic06 | 293 | 285 | 283 |
| ic09 | 75.0 | 75.1 | 82.0 |
| ic11 | 4.46 | 4.44 | 4.48 |

Execution-pool high water (round 1): c02_ctl 850 MB to 1,032 MB, c05_ctl 3,297 to 3,499 MB, c08_ctl 6,568 to 6,835 MB. Attribution probe (same instance, single process, interpreted, warm, 3-4 runs): c02_ctl 5.8 s serial at 8 workers, 6.3 s at 1 worker, 1.1 s parallel; c05_ctl 11.9 s to 3.0 s (14.9 s CPU in 2.9 s wall); c08_ctl 21.6 s to 6.4 s.

### 444, 445 — cold ramp attribution and the q22/q27 rerun (2026-12-30)

AWS c7i host C, cpuidle C1E/C6 disabled, one session; head = 411-17 tree, base = 411-32 tree.

| cold forks (4 x cold + 20 runs, 1 worker) | adaptive / min(eager, interpreted), sum of 20 runs | at run 20 |
|---|---|---|
| temporal a01 / a03 / a06 / a07 | 1.19 / 1.10 / 1.38 / 1.06 | 1.05-1.12 |
| compute b1 / b3 / m1 / p2 | 1.36 / 1.65 / 1.39 / 1.12 | b1 1.59, b3 2.07, m1 1.69 |

First level-4 compile of a stage method: median 1.6 s after the first region compile (64 fork/query cells), last 4.2 s.

| LDBC SF1, 1 worker, 3 rounds, warm median (ms) | base | head adaptive | eager | interpreted |
|---|---|---|---|---|
| q22 | 0.32 | 0.33 | 0.32 | 0.32 |
| q27 | 0.755 | 0.82 | 0.80 | 0.76 |

### 411-18, 411-11, 478 — stacked codegen gate, sessions B and B2 (2026-12-31)

AWS c7i.4xlarge host C, cpuidle C1E/C6 off; base = `ee405bb9` (411-17, 444). Cold cells: 4 forks x (cold execution + 20 runs; LDBC 10 runs), 1 worker; ratio = geomean over queries of the per-query geomean over forks. Warm cells: matrix kit, 10 s warm-up, 3 s measure.

| Cold, vs head adaptive with `runs` | temporal first / sum20 | compute first / sum20 / last5 |
|---|---|---|
| twin (noise) | 0.989 / 1.013 | 1.020 / 1.026 / 1.034 |
| `share` (478 default) | 1.004 / 0.924 | 1.010 / 0.908 / 0.791 |
| `work` (removed) | 1.011 / 1.011 | 1.019 / 1.000 / 0.992 |
| eager | 0.906 / 0.857 | 0.883 / 0.732 / 0.646 |
| interpreted | 0.909 / 0.987 | 0.964 / 0.922 / 1.004 |

| Cold, 411-11 (vs share) | temporal first / sum20 | compute first / sum20 | LDBC SF1 first / sum10 |
|---|---|---|---|
| seed | 1.016 / 0.975 | 1.014 / 1.032 | 1.057 / 1.237 |
| profile | 1.044 / 0.982 | 1.025 / 1.024 | 1.071 / 1.193 |

| Warm, 411-18 (session B2, boundary decay) | head | base |
|---|---|---|
| LSQB SF1 q2, 1 worker, / interpreted | 1.017 | 1.085 |
| types i8 / u8 filter-10, 8 workers, / eager | 1.337 / 1.248 | 1.320 / 1.355 |
| LSQB SF1, head / base (twin) | 0.999 (0.987) | |
| LDBC SF1, head / base, 1 round | 1.004 | |

### 411-2 — split of stage methods to the method size (2027-01-01)

AWS c7i.4xlarge host C, cpuidle C1E/C6 off, JDK 25.0.4, 1 worker on CPUs 2,3, matrix kit (warm-up 10-12 s, 10
runs, 3-4 s measured, 3 rounds; median of the round medians, ms). Base: the tree without this change (411-8 and
411-13 included), head: this change, twin: head again (noise cell); `s2500`: head with a split size of 2,500
bytes; interpreted: base in interpreted mode. Workloads: `split` (the filter ladder `flt-k<k>` =
`MATCH (n:T) WHERE (t1 + ... + tk) % 3 = 0 RETURN count(*)`, and 411-13's fused `sum-k014`/`sum-k016`, over
types-small), `compute` (411-13's LDBC-shaped cold set over LDBC SF1). Checksums equal in every cell.

| query | interpreted | base eager | head eager | s2500 eager | base adaptive | head adaptive |
|---|---|---|---|---|---|---|
| flt-k008 | 36.48 | 26.63 | 26.66 | 40.05 | 27.43 | 27.26 |
| flt-k012 | 48.18 | 43.71 | 44.00 | 51.61 | 43.96 | 43.49 |
| flt-k016 | 58.36 | 117.62 | 57.46 | 65.19 | 58.74 | 58.11 |
| flt-k020 | 69.90 | 166.76 | 69.23 | 83.37 | 70.51 | 69.77 |
| flt-k024 | 80.99 | 286.17 | 137.01 | 94.68 | 81.75 | 81.10 |
| flt-k032 | 106.18 | 106.65 (fallback) | 190.31 | 117.10 | 106.48 | 107.11 |
| flt-k048 | 159.93 | 160.14 (fallback) | 330.26 | 164.25 | 158.45 | 161.62 |
| sum-k014 | 46.69 | 36.54 | 36.40 | 36.34 | 37.19 | 37.32 |
| sum-k016 | 52.43 | 73.07 | 73.28 | 72.51 | 73.28 | 73.37 |
| b1-bool-knows | 191.73 | 122.63 | 117.69 | 115.71 | 125.32 | 117.96 |
| b3-bool-work | 215.03 | 105.17 | 107.42 | 96.40 | 105.11 | 105.35 |
| m1-math-filter | 84.66 | 47.68 | 48.17 | 48.42 | 50.98 | 51.15 |
| p2-sparse-1pct | 43.35 | 35.89 | 35.84 | 35.32 | 35.63 | 36.16 |

Head twin against head 0.98-1.02 on every query. Base falls back to the interpreter on flt-k032 and flt-k048 (a method of 8,544 and 9,250 bytes with the set-bit loop).

### 411-13 — stage method size against C2 time (2027-01-01)

AWS c7i.4xlarge host C, cpuidle C1E/C6 off, JDK 25.0.4, 1 worker on CPUs 2,3, 4 cold forks per step and mode, cold run plus 200 timed runs. Query `MATCH (n:T) RETURN sum(t1 + ... + tk)` over types-small (1,000,000 nodes), `ti = CAST(n.<column> AS INT64) % (7 + i)` over seven integer columns; `reduce0` of the fused aggregate update. C2 = level-4 compile time of `reduce0` (range over forks); settled = median of the last 20 runs.

| terms | bytes | C2 ms | C2 ms, OSR | first L4 end s, eager / adaptive | first / settled run ms, eager |
|---|---|---|---|---|---|
| 1 | 524 | 27-38 | 33-39 | 1.4 / 2.1 | 29 / 7.9 |
| 4 | 1,487 | 58-63 | 56-80 | 1.6 / 2.3 | 50 / 20.2 |
| 8 | 2,897 | 130-136 | 157-187 | 1.8 / 2.7 | 66 / 32.4 |
| 12 | 4,197 | 144-154 | 197-330 | 1.8 / 2.8 | 63 / 38.3 |
| 14 | 4,843 | 161-167 | 226-280 | 1.9 / 2.9 | 63 / 40.3 |
| 16 | 5,524 | 263-273 | 314-364 | 2.0 / 3.1 | 98 / 77.4 |
| 18 | 6,180 | 368-382 | 286-341 | 2.0 / 3.1 | 165 / 148.4 |
| 20 | 6,828 | 2,673-2,763 | 2,148-2,294 | 4.0 / 5.0 | 1,043 / 206.8 |
| 22 | 7,511 | 3,983-4,151 | 3,919-4,203 | 5.7 / 6.9 | 1,287 / 284.6 |

Real stages, same session (3 cold forks, 40 runs): LDBC SF1 compute b1 `run0` 5,508 bytes 414-436 ms, b3 `run0` 3,930 bytes 211-239 ms; generated methods under 500 bytes median 2.4 ms, 500-1,000 bytes 17.8 ms, 1,000-2,000 bytes 54 ms.

### 411-8 — predicates before neighbour IDs (2027-01-01)

Audit (laptop container, JFR execution samples, 1 worker, one fork, warm; indicative): share of the extend's samples in the expansion (CSR headers, neighbour-ID decode, row bookkeeping) / bit-packed predicate decode / predicate evaluation, interpreted: a01 0.28 / 0.21 / 0.15, a02 0.26 / 0.15 / 0.25, a11 0.38 / 0.17 / 0.24, a12 0.39 / 0.20 / 0.17, a14 0.39 / 0.17 / 0.19, a15 0.21 / 0.21 / 0.28, fan-out `filter-10` d0001-d1024 0.31-0.43 / 0.04-0.10 / 0.09-0.28; a03 (half the rows kept) spends 0.62 on output decode instead.

AWS g8a/g8b: c7i.4xlarge host C, cpuidle C1E/C6 off, warm windows 10-12 s warm-up and 3-4 s measure; base = `2ac0ce24`, head = base plus 411-8. Median of round medians, head/base; identical unordered checksums.

| Cell | adaptive | interpreted |
|---|---|---|
| temporal-medium (9), 1 worker, 3 rounds | 0.886 | 0.896 |
| a12 / a14 / a11 / a15 / a01 | 0.726 / 0.727 / 0.879 / 0.869 / 0.912 | 0.757 / 0.755 / 0.881 / 0.876 / 0.918 |
| a02 / a03 / a06 / a08 | 0.951 / 1.002 / 0.994 / 0.969 | 0.968 / 0.983 / 0.995 / 0.969 |
| fan-out `filter-10` d0001 / d0016 / d0256 / d1024, 1 worker | 0.974 / 0.945 / 0.921 / 0.918 | 0.976 / 0.967 / 0.957 / 0.938 |
| fan-out `count` (no predicate; noise), 1 worker | 0.984-1.026 | 0.948-1.001 |
| temporal-medium (9), 8 workers, 2 rounds | 0.875 | |
| fan-out (8), 8 workers, 2 rounds | 0.959 | |
| LDBC SF1 regression (30), 1 worker, 2 rounds | 0.980 (q22 1.082, q14 0.832) | |
| LSQB SF1 (9), 1 worker, 2 rounds | 1.001 | |

### 411-9 — measured order of scan predicates (2026-12-31)

Gate g9: AWS c7i.4xlarge host C, cpuidle C1E/C6 off, 4 rounds, warm windows 10-12 s warm-up and 3-4 s measure; base = `f8709fc5`, head = the first version of 411-9 (decode charged to the first stage, every timed call kept), twin = head. Geomean head/base; head/twin at 1 worker. The archived version (decode per column, fastest timed call per window) was not gated.

| Workload (queries) | adaptive t1 | interpreted t1 | adaptive t8 | head/twin |
|---|---|---|---|---|
| types-medium `*-expr` (8) | 0.992 | 0.994 | 0.990 | 0.999 |
| scenario-medium (6) | 0.935 | 0.907 | 0.922 | 1.016 |
| temporal-medium (8) | 0.964 | 0.959 | 0.955 | 1.001 |
| LDBC SF1 q20 (1) | 1.006 | 0.996 | 1.014 | 1.003 |

Per query: scenario hub-sparse-1e-1-d16 0.67-0.75, temporal a11_sparse_amount_1pct 0.84-0.87 and a14_sparse_two_hop_0p1pct 0.82-0.87, aml-relay 0.93-0.94, dt-expr 0.96, i64-expr 0.93-0.99; u64-expr 1.019 / 1.017 / 1.045 (twin 1.000, never switches; draft 501); hub-sparse-1e-3-d16 noisy (twin 1.10).

Audit 2 (laptop, 1 worker, 2 forks, forced / planned warm median, interpreted / adaptive, indicative): hub-sparse-1e-1-d16 selective predicate first 0.661 / 0.662; node-bool reversed 0.948 / 0.840; i8-expr modulo last 0.891 / 0.959; i64-expr modulo last 0.835 / 0.986; dt-expr `<>` last 0.972 / 0.905; u64-expr modulo first 1.060 / 1.046; edge-aml-math arithmetic first 1.142 / 1.102; temporal b01_relay_pair_ctl filters reversed 0.992 / 1.032.

### 409 — masked correlated domains (2026-12-31)

Not a gate. These are the only timings behind turning the rule on by default; neither the 405 corpus nor AWS was run.

Scope: maintainer laptop, dev container, JDK 25, LDBC SNB SF0.1 built locally from the repository's dataset pin (`benchmark/harness/datasets/datasets.py ldbc --scale 0.1`), default workers, warm; one JVM with four databases (default, default again as the noise cell, `UncappedCorrelatedDomains`, `MaskedCorrelatedDomains`), 11 interleaved rounds of 3 executions after 6 warm-ups; median of same-round ratios to the default. Queries are SNB shapes adapted for this change, each with a hub person (340 friends) and a low-degree person (10 friends) where two values are given; not the benchmark project's corpus of 405. Rows are equal in every cell. Of the repository's 54 benchmark queries only bi07 (an optional leg) changes plan under uncapped domains; the rule keeps native's plan there.

| Query | Uncapped / default | Masked / default |
|---|---|---|
| ic5 (filtered) | 0.86 / 0.85 | 0.88 / 0.83 |
| ic5 without filter | 1.62 / 1.60 | 1.05 / 0.99 |
| ic6 | 0.50 / 0.47 | 0.52 / 0.47 |
| is2 | 0.31 / 0.33 | 0.30 / 0.28 |
| key two-hop | 2.74 / 3.52 | 1.11 / 1.26 (the default plan) |
| friends' likers | 0.93 / 2.00 | 0.97 / 1.06 |
| friends' forums | 0.70 / 1.04 | 1.00 / 0.95 |
| top posts' tags | 0.077 | 0.056 |
| tag posters by city | 0.196 | 0.191 |
| ic3, ic9, friends-of-friends tags | plan unchanged | plan unchanged |

Plan cache on; noise cell 0.92-1.07. With the plan cache off, after the trial enumeration is reused (noise 0.95-1.07): ic5 without filter 1.50 / 1.45 uncapped, 1.005 / 1.014 masked; is2 0.50 / 0.49 and 0.50 / 0.52; key two-hop 1.33 / 1.52 and 1.005 / 1.06; friends' likers 0.92 / 1.28 and 0.95 / 1.06; friends' forums 0.70 / 0.87 and 1.05 / 0.86; top posts' tags 0.20 and 0.22.

### 410 — join-robustness audit: intersections and a heavy/light split (2026-12-31)

AWS c7i.4xlarge (Xeon Platinum 8488C, eu-west-1), C1E and C6 idle states disabled by the matrix
harness, JDK 25.0.4.1, interpreted mode, cpus 2,3 (1 worker) and 2-9 (8 workers), 4 rounds of one
fork each, warm median of the per-round medians (ms). "No intersections" is a scratch tree whose
join-order step plans no worst-case optimal join. Rows and unordered checksums are equal in every
cell. Native was not run in this session.

| Query | workers | head | head noise twin | no intersections |
|---|---|---|---|---|
| lsqb-q2 (LSQB SF1) | 1 / 8 | 2,137 / 335 | 2,106 / 329 | 2,001 / 269 |
| lsqb-q3 (LSQB SF1) | 1 / 8 | 2,366 / 361 | 2,365 / 356 | 8,449 / 1,076 |
| lsqb-q8 (LSQB SF1, no intersection) | 1 / 8 | 8,757 / 1,324 | 8,749 / 1,314 | 8,699 / 1,320 |
| q30 (LDBC SF1) | 1 / 8 | 165 / 24.2 | 161 / 24.5 | 518 / 76.5 |

| Hand-written heavy/light split of lsqb-q8 (head tree) | 1 worker | 8 workers |
|---|---|---|
| heavy half (`tag1` in the 1,179 tags above SJ's threshold K = 1,180) | 12,383 | 2,313 |
| light half (`NOT IN`) | 7,317 | 1,249 |
| sum against whole q8 | 19,700 / 8,757 | 3,561 / 1,324 |

Average intersect build list lengths (one profiled run, 16 workers): lsqb-q2 knows 42.5 and
`Message_hasCreator_Person` forward 1.0 (3,809,607 entries, 299 MB, unmasked; the binary plan builds
1,260,767 masked edges); lsqb-q3 8.2 / 42.5 / 57.8; LDBC q30 at SF10 260.6 / 5.2.

### 414, 415 — anti-edge counts in any join order, negated edge density (2026-12-31)

AWS c7i.4xlarge (eu-west-1), C1E and C6 idle states disabled, matrix plan `gate-414-415-anti-edges-and-negated-density`, LSQB SF1 (`hf-lsqb-sf1`), adaptive, cpus 2-3 (1 worker) and 2-9 (8 workers), 4 interleaved rounds of one fork each, warm median of the per-fork medians (ms). One tree with both changes; the rule sets differ per cell. Unordered checksums equal in every cell (q8 6,907,213, q9 1,596,153,418, as native). Only q8 and q9 hold a negated pattern in the repository's workloads; `NegatedEdgeDensity` alone changes no plan of LSQB q1-q9 (plans compared on the laptop), so it has no cell of its own.

| Query | workers | default | noise twin | moments | moments + density |
|---|---|---|---|---|---|
| q8 | 1 | 8,274 | | 12,636 | 9,105 |
| q8 | 8 | 1,265 | 1,283 | 2,164 | 1,405 |
| q9 | 1 | 113.8 | | 114.9 | 114.6 |
| q9 | 8 | 22.9 | 22.6 | 22.9 | 22.9 |

q9 is the anti-edge count in every cell (414; under moments it was 235x slower in 322's gate). Laptop, same tree, two runs each: q9 under moments 80 ms against about 24 s before 414.

### 433 — aggregating optional matches before their left join (2026-12-31)

Laptop smoke, not a gate: the maintainer's laptop dev container (shared with other containers),
JDK 25, LDBC SNB SF0.1 built from the repository's dataset pin, 4 workers, interpreted, warm median
of each fork (ms), two forks per cell, interleaved default, rule and noise cells. pl1, pl2 and j2 are
the spill-suite queries of the ladybug4j-benchmark repository with labels translated to the
repository's LDBC schema; q7 is LSQB q7 written over the same schema. Rows and unordered checksums are
equal in every cell.

| Query | default | noise | `AggregateOptionalMatches` | execution pool high water default / rule |
|---|---|---|---|---|
| pl1 | 113.8 / 113.5 | 110.7 / 112.6 | 9.3 / 8.6 | 546 / 6 MB |
| pl2 | 38.0 / 33.4 | 33.7 / 47.2 | 13.0 / 12.9 | 110 / 6 MB |
| j2 (rule does not fire) | 125.2 / 134.4 | 138.0 / 160.0 | 132.0 / 141.9 | 301 / 301 MB |
| q7 (second session) | 159.4 / 153.6 | 173.0 / 334.7 | 163.4 / 175.2 | about 214 MB either way |

### 495 — AggregateOptionalMatches gate (2026-12-31)

AWS c7i.4xlarge (Xeon Platinum 8488C, eu-west-1), C1E and C6 idle states disabled by the matrix
harness, JDK 25.0.4.1, interpreted, cpus 2,3 (1 worker) and 2-9 (8 workers), 4 rounds of one fork
each, warm median of the per-round medians (ms); matrix plan `gate-489-aggregate-optional-matches` (named before the renumbering),
tree of change 433 (rule opt-in, not yet narrowed). pl1 and pl2 are the spill-suite queries of the
ladybug4j-benchmark repository over the repository's LDBC schema on `ldbc-snb-sf1`; "2 GiB" cells
pass `--memory-budget 2g`; LSQB q7 runs on `hf-lsqb-sf1`. Rows and unordered checksums equal native's
in every cell that ran.

| Query | workers | default | noise | rule | native | execution pool default / rule |
|---|---|---|---|---|---|---|
| pl1 | 1 / 8 | 9,829 / 1,884 | 9,791 / 1,889 | 210 / 38.0 | 7,858 / 1,670 | 14.6 GB / 13-27 MB |
| pl1, 2 GiB | 1 / 8 | fails (memory limit) | fails | 210 / 38.3 | | |
| pl2 | 1 / 8 | 2,158 / 316 | 2,152 / 340 | 332 / 55.6 | 1,610 / 351 | 2.1-2.6 GB / 12-26 MB |
| pl2, 2 GiB | 1 / 8 | 2,175 / 498 | 2,086 / 506 | 331 / 55.6 | | |
| lsqb-q7 | 1 / 8 | 7,183 / 1,260 | 7,155 / 1,260 | 7,783 / 1,285 | 5,609 / 890 | 2.5-2.8 GB / 2.4-2.7 GB |

The narrowing that followed (no rewrite when every aggregate is `COUNT(*)`) leaves q7's plan equal
to the default one; it was not re-measured.

### 396 — casts between STRING and numbers, kernel smoke (2026-12-31)

`TextCastBenchmark` (function JMH source set), smoke preset: 1 fork, 2 × 1 s warm-up, 3 × 1 s
measurement, GC profiler; AWS c7i.4xlarge (Xeon Platinum 8488C), JDK 25.0.4.1, one thread, no
pinning, idle states not changed. One operation casts 2,048 values (seed 396): `short` is integers
below 10^5, doubles with three fraction digits, `DECIMAL(18, 2)` below 10^3; `long` is 18-digit
integers, 17-significant-digit doubles, 18-digit decimals. Baselines decode a `String` and use
`Long.parseLong`/`Double.parseDouble`, or `BigDecimal` text into the same writer. µs/op (B/op); the
engine paths allocate nothing.

| Cast | engine short | baseline short | engine long | baseline long |
|---|---|---|---|---|
| `STRING` to `INT64` | 27.2 | 62.7 (229 KB) | 57.4 | 108.9 (295 KB) |
| `STRING` to `DOUBLE` | 45.2 | 116.1 (344 KB) | 82.5 | 378.3 (838 KB) |
| `DOUBLE` to `STRING` | 56.1 | 621.8 (2.84 MB) | 56.7 | 656.1 (2.51 MB) |
| `DECIMAL(18, 2)` to `STRING` | 44.8 | 115.2 (409 KB) | 74.9 | 123.4 (491 KB) |

Before `Int128Math.writeUnsignedWord` counted digits by a power-of-ten table and wrote two digits
per division, `DECIMAL` long measured 215 µs (slower than `BigDecimal`). A kernel smoke on one host; no query measured.

### 493 — degree moments with row costs, seed degrees and scan charges (2026-12-31)

AWS c7i.4xlarge (eu-west-1), C1E and C6 idle states disabled, LDBC SNB SF1 (`ldbc-snb-sf1`), adaptive, cpus 2-3 (1 worker) and 2-9 (8 workers), 4 interleaved rounds of one fork each, warm median of the per-fork medians (ms), unordered checksums equal in every cell. Ratios to the default rules of the same session; noise twin at 8 workers. Queries: those whose SF1 plan `DegreeMomentEstimates` changes. Plan `gate-493-moments-row-costs` on the tree before the index-seek exemption; plan `gate-493-ldbc-after-index-seek-fix` after it (the exemption changed 8 LDBC regression plans and no shape, LSQB or temporal plan).

| Query | workers | default | noise twin | moments |
|---|---|---|---|---|
| shape ic12 | 1 / 8 | 144.6 / 135.6 | - / 0.99 | 0.54 / 0.47 |
| shape ic03 | 1 / 8 | 377.2 / 58.6 | - / 1.01 | 0.38 / 0.38 |
| shape ic04 | 1 / 8 | 67.8 / 28.3 | - / 1.00 | 0.45 / 0.55 |
| shape ic05 | 1 / 8 | 1,710.9 / 246.1 | - / 0.99 | 0.37 / 0.48 |
| shape ic06 | 1 / 8 | 1,849.8 / 322.5 | - / 0.98 | 0.61 / 0.63 |
| shape ic09 | 1 / 8 | 265.2 / 87.7 | - / 0.91 | 1.19 / 0.75 |
| shape bi06 | 1 / 8 | 776.1 / 111.2 | - / 1.00 | 0.68 / 0.72 |
| q27, before the exemption | 1 / 8 | 0.3 / 0.3 | - / 1.01 | 5.03 / 5.00 |
| q27 | 1 / 8 | 0.2 / 0.2 | - / 0.98 | 0.87 / 0.86 |
| q07 | 1 / 8 | 0.5 / 0.5 | - / 1.00 | 0.23 / 0.22 |
| q01 | 1 / 8 | 0.2 / 0.2 | - / 0.99 | 0.57 / 0.61 |
| q26 | 1 / 8 | 0.2 / 0.2 | - / 1.00 | 0.58 / 0.58 |
| q23 | 1 / 8 | 0.2 / 0.2 | - / 1.02 | 0.73 / 0.72 |
| q21 | 1 / 8 | 0.1 / 0.1 | - / 1.00 | 1.03 / 1.04 |

Before this change the 2026-12-31 rerun of the moments gate had ic12 at 2.49 / 2.68. LSQB q3, q4 and q8 were not gated (quick timing, one process, 8 workers: 1.46, 1.83, 1.75, plans unchanged by this change; draft 494).

### 494 — empty-list extension costs under degree moments (2027-01-01)

Plan `gate-494-empty-list-costs` (AWS c7i.4xlarge, C1E and C6 off, LSQB SF1 and LDBC SF1 shapes,
adaptive, 4 rounds interleaved, warm medians, checksums equal in every cell, noise twin of the
moments cell 1.00 on every query). Ratios are moments + `EmptyListCosts` over moments alone:

| Query | 1 worker | 8 workers | 8 workers vs default (moments / with rule) |
|---|---|---|---|
| lsqb-q2 | 2,309 -> 2,093 ms, 0.91 | 351 -> 325 ms, 0.93 | 0.95 / 0.88 |
| lsqb-q4 | 331 -> 124 ms, 0.37 | 45.6 -> 16.8 ms, 0.37 | 1.88 / 0.69 |
| lsqb-q8 | 13,912 -> 13,849 ms, 1.00 | 2,357 -> 2,325 ms, 0.99 | 1.70 / 1.68 |
| bi05 | 40.7 -> 24.8 ms, 0.61 | 7.6 -> 5.5 ms, 0.73 | 0.99 / 0.71 |
| bi06 | 534 -> 779 ms, 1.46 | 81.0 -> 112 ms, 1.38 | 0.72 / 1.00 |

Scope: the five queries whose plans the rule changes in the repository's LSQB and LDBC workloads
(screened at LSQB SF1 and LDBC SF0.1 on the laptop), one host, 1 and 8 workers. The rule pays where
an often-empty list sits among unflat extensions of one flat node (q4, bi05) and loses where the
discount tips a join shape (bi06). Reopen with a joint non-empty statistic (pairs of directions) or
a cost model that prices bi06's Post-first probe; then the rule may fold into
`DegreeMomentEstimates`.

### 364 — decimal FLOOR division forms, kernel smoke (2027-01-01)

`DecimalFloorBenchmark` (function JMH source set), smoke preset: 1 fork, 2 × 1 s warm-up, 3 × 1 s
measurement, GC profiler; AWS c7i.4xlarge (Xeon Platinum 8488C), JDK 25.0.4.1, one thread, no
pinning, idle states not changed. One operation floors 2,048 values spread over `DECIMAL(18, s)`
(seed 364). ns/op; every cell allocates 0 B/op.

| Form | s=2 | s=4 | s=10 |
|---|---|---|---|
| `floorDecimal64`, factor read per batch (interpreted kernel) | 5955 | 5896 | 5899 |
| literal divisor (fused stage) | 1940 | 1900 | 1820 |
| `DivisorMagic.quotient`, reciprocal once | 1937 | 2554 | 2573 |
| `floorDecimal128Low`/`High` over the same values widened | 29620 | 20634 | 20710 |

A kernel smoke on one host; no query measured. Re-opened by draft 512.

### 365 — decimal quotient forms, kernel smoke (2027-01-01)

`DecimalDivideBenchmark` (function JMH source set), smoke preset: 1 fork, 3 measurement
iterations, GC profiler; AWS c7i.4xlarge (Xeon Platinum 8488C), JDK 25.0.4.1, one thread, no
pinning, idle states not changed. One operation divides 1,024 operand pairs (seed 365), half of
the quotients negative. ns/op; the definitions and the magnitude allocate below 1 B/op.

| Shape | definitions as the interpreter calls them | one magnitude per row | `BigDecimal.divide` HALF_UP |
|---|---|---|---|
| `DECIMAL(4, 1) / DECIMAL(4, 1)` to `DECIMAL(10, 6)` (one-word result) | 12201 | 11444 | 17896 (65,856 B/op) |
| `DECIMAL(18, 2) / DECIMAL(18, 2)` to `DECIMAL(38, 20)` | 83788 | 32860 | 120396 (390,489 B/op) |
| `DECIMAL(38, 10)`, divisors above 2^64, to `DECIMAL(38, 6)` | 83811 | 32879 | 119369 (408,537 B/op) |

A kernel smoke on one host; no query measured. Re-opened by draft 514.

### 501 — the measured scan predicate order's bookkeeping on types-medium (2027-01-01)

Probe, not a gate: AWS c7i.4xlarge, cpuidle C1E/C6 off, types-medium (10M nodes, built on the host), 4 rounds interleaved, warm windows 10-40 s warm-up and 3-40 s measure, 1 worker on CPUs 2-3 and 8 workers on 2-9. One jar of the tree after 411-9's archived version (decode time per column, fastest timed call per flush window); "off" is the same jar with a scratch system property that never creates the statement's measured order (no timing, counting or flush; the planned order), the closest same-tree stand-in for the base on queries whose order never switches. Checksums equal in every cell. Warm medians on/off:

| Query | adaptive t1 | interpreted t1 | adaptive t8 | twin/on adaptive t1 |
|---|---|---|---|---|
| u64-expr | 0.999 (209.1 ms) | 0.992 | 1.019 (27.1 ms) | 1.000 |
| i64-expr | 0.931 | 0.983 | 0.951 | 1.004 |
| i8-expr | 0.980 | 0.969 | 0.944 | 0.981 |
| u32-expr | 0.976 | 0.971 | 1.024 (17.7 ms) | 1.010 |

u64-expr's 1.02-1.05x of the 411-9 gate (first version, against the base tree) does not reproduce in the archived version at 1 worker; at 8 workers its rounds overlap (on 26.6-27.6 ms, off 24.7-26.7 ms) and no twin was run there. Laptop check (i5-1335U, types-small, interpreted, 1 worker, 3 forks): u64-expr on/off 1.009, twin 0.995. Re-open with a gate that shows a loss beyond a HEAD-vs-HEAD twin at 8 workers.

### 512 — decimal factor division through the reciprocal, kernel JMH (2027-01-01)

`DecimalFloorBenchmark` (function JMH source set), JMH 1.37 run directly: 4 forks, 3 x 1 s warm-up,
5 x 1 s measurement, GC profiler; AWS c7i.4xlarge (Xeon Platinum 8488C), JDK 25.0.4.1, one thread,
idle states not changed. One operation floors 2,048 values over `DECIMAL(18, s)` (seed 364);
`Wide` dividends have a used high word. ns/op; every cell allocates below 1 B/op.

| Form | s=2 | s=4 | s=10 |
|---|---|---|---|
| interpreter before: division by a loop-invariant factor | 5707 | 5706 | 5707 |
| interpreter now: reciprocal loop invariants | 2021 | 2384 | 2382 |
| fused before: division by a literal | 1829 | 1824 | 1754 |
| fused now: literal constants | 1808 | 1683 | 1721 |
| 128-bit pair before (prototype run, same day and instance) | 30529 | 21451 | 21402 |
| 128-bit pair now | 18277 | 17727 | 17421 |
| 128-bit, one inline division per row (reference) | 19956 | 14259 | 14267 |
| 128-bit `Wide` pair before (prototype run) | 107301 | 106568 | 108172 |
| 128-bit `Wide` pair now | 34200 | 34097 | 28575 |
| 128-bit `Wide`, one inline division per row (reference) | 57871 | 57752 | 59970 |

A kernel measurement on one host; no query measured. Re-opened by draft 514.

### 514 — two-word decimal quotient once per row, kernel JMH (2027-01-01)

Scope: AWS `c7i.4xlarge` (Xeon Platinum 8488C, 16 vCPUs), Temurin JDK 25.0.4.1, JMH 1.37, 4 forks,
3 x 1 s warm-up, 5 x 1 s measurement, one thread, warm JVM, GC profiler; base = the tree before the
change, same session. ns per 1,024 rows.

| Shape | base `definitions` | carrying `definitions` | `pair` (same session) | `oneMagnitude` floor | `BigDecimal` |
|---|---|---|---|---|---|
| `DECIMAL(4, 1)` / `DECIMAL(4, 1)` to `DECIMAL(10, 6)` (one word) | 11,696 | 11,698 | 27,356 | 11,273 | 17,469 |
| `DECIMAL(18, 2)` / `DECIMAL(18, 2)` to `DECIMAL(38, 20)` | 82,036 | 31,873 | 79,117 | 31,934 | 115,840 |
| `DECIMAL(38, 10)`, divisors above 2^64, to `DECIMAL(38, 6)` | 81,178 | 32,586 | 79,918 | 31,610 | 114,459 |

`INT128` division (`Int128DividePairBenchmark`, same session): the `Low`/`High` pair 18,634
(divisors below 2^64) and 22,985 (above) against 8,543 and 11,106 for the `Low` definition alone,
so C2 does not share that division either (draft 521). `DecimalArithmeticQueryBenchmark` (whole
`sum` queries over the `Comment` table, 4 forks): 750-1,000 us per query in both trees and tiers,
error 90-200 us, no resolvable difference.

### 411-14 and 422 — warm-up inside a morsel, compared string CASE (2027-01-01)

AWS c7i.4xlarge host C, cpuidle C1E/C6 off, JDK 25.0.4, 1 worker on CPUs 2,3. Head is 411-14 with 422, base the
tree before both, twin is head again. Cold cells: 4 forks, a cold execution and 20 series runs, adaptive,
geomean over forks, ratio to base.

| workload / query | first | runs 1-5 | runs 6-20 | total | total (twin) |
|---|---|---|---|---|---|
| compute b1-bool-knows | 1.046 | 0.858 | 0.920 | 0.930 | 0.924 |
| compute b3-bool-work | 1.020 | 0.835 | 1.008 | 0.950 | 0.927 |
| compute m1-math-filter | 0.976 | 0.991 | 1.043 | 0.999 | 0.996 |
| compute p2-sparse-1pct | 1.059 | 0.978 | 1.076 | 1.041 | 1.027 |
| temporal-medium geomean (a01, a03, a06, a07) | 0.957 | 0.989 | 1.007 | 0.987 | 0.993 |

Warm, 2 forks, LDBC SNB SF1, median ms head / base (ratio), identical checksums:

| query | interpreted | eager | adaptive |
|---|---|---|---|
| b4 (custom/boolean, `coalesce(...) <> 'Firefox'` in the filter) | 1,641 / 3,380 (0.486) | 913 / 3,267 (0.280) | 1,009 / 3,245 (0.311) |
| b4n (comparison pushed into the branches by hand) | 1,629 / 1,623 (1.004) | 907 / 919 (0.987) | 988 / 1,021 (0.968) |
| b2 (string `CASE` grouping key) | 5,142 / 5,141 (1.000) | 5,146 / 5,146 (1.000) | 5,145 / 5,237 (0.982) |
| b5 (string `CASE` grouping key) | 326 / 327 (0.998) | 297 / 298 (0.996) | 303 / 304 (1.000) |

LDBC SNB SF1 interactive, 30 queries, adaptive, warm: head/base geomean 0.982, twin/base 1.011 (twin/head
0.970-1.151 per query); q16 1.050 (twin 1.084), q28 0.768 (twin 0.745).

### 407 — GOpt audit screens (2027-01-01)

Laptop, container, no idle-state control; default rules and workers; 12 runs per text, median of
the last 5; ratio = variant / twin (the original rerun after its variants); every variant's rows
and row checksum equal the original's. Smoke timings at small scale, not a gate.

| text (LDBC SF0.1) | `MATCH` split across `WITH *` | one label removed |
|---|---|---|
| q10 | 100x | |
| q22 | 23x | |
| q16 | 7.4x | 12x (`l`) |
| q18 | 6.9x | 5.5x (`p`) |
| q19 | 6.7x | |
| q07 | 5.4x | |
| q17 | 4.2x | |
| q01 | 3.5x | 1.0-1.2x (`p`, `pl`, `t`) |
| bi04 | 3.4x | 0.97x (`pl`) |
| q03 | 2.9x | |
| q30 | 2.7x | |
| q28 | | 4.5x (`l`) |
| q12 | | 2.5x (`l`) |
| bi06 | | 2.2-2.5x (`c2`, `m`) |
| ic01 | | 1.9x (`f`) |
| q09 | | 1.8x (`l`) |
| sc4 | | 1.5x (`p`) |
| bi02 | | 1.08x (`t`) |

bi07 with its chain split into two `MATCH` clauses before its optional legs: 3.3x. One `MATCH`
split into two clauses without `WITH`: same plan on all 18 texts. LSQB q3 with its five `MATCH`
clauses written as one: same plan.

LSQB q8 (SF1), join-order trace estimates against exact counts: `tag1<-message<-comment`
2,580,332-2,684,582 / 8,694,715; `message<-comment->tag2` 2,580,332-2,684,582 / 3,148,317; the
chain 2,580,332-2,793,043 / 15,276,319; with `tag1.TagId <> tag2.TagId` (true share 0.905) and
`NOT (comment)-[:Message_hasTag_Tag]->(tag1)` (true share 0.50) 26,845-27,930 / 6,907,213.

### 436 — large top-k under a spill directory (2027-01-01)

AWS c7i.4xlarge (Xeon Platinum 8488C, 16 vCPUs), Temurin JDK 25.0.4.1, idle states not changed,
default workers (12 used), LDBC SNB SF0.1, spill directory configured, plan cache off. Per cell 4
JVM launches of 5 runs each; the value is the median over launches of each launch's median, ms;
before is the same tree with `topKSpills` false (the old behaviour), twin a second run of after.
so1: `MATCH (a:Person)-[:knows]-(b:Person)-[:knows]-(c:Person)` (1,602,774 rows) returning two
names and three ids, `ORDER BY` all five `SKIP 801387 LIMIT 10`; so2: three columns, ids first,
descending, `SKIP 1200000 LIMIT 10`; so1 full: so1 with `SKIP 1602764` and no limit (a full sort);
small: 20 latest comments. Every cell returned the same rows as the others of its query.

| query | query limit | before | after | twin | after: spilled runs, high water |
|---|---|---|---|---|---|
| so1 | 4 GiB | 454 | 1,192 | 1,177 | 0, 515 MiB (before 733 MiB) |
| so1 | 256 MiB | memory limit | 1,348 | 1,257 | 0, 242 MiB |
| so1 | 128 MiB | memory limit | 1,580 | 1,574 | 49, 128 MiB |
| so2 | 4 GiB | 350 | 797 | 747 | 0, 352 MiB (before 573 MiB) |
| so2 | 256 MiB | memory limit | 899 | 933 | 0, 195 MiB |
| so2 | 128 MiB | memory limit | 1,170 | 1,071 | 31, 128 MiB |
| so1 full | 4 GiB | 1,463 | 1,411 | 1,364 | 0 |
| so1 full | 128 MiB | 2,240 | 2,168 | 2,098 | 49 |
| small | 4 GiB / 128 MiB | 26 / 19 | 17 / 23 | 19 / 19 | 0 |

JFR on the laptop (so1, 4 GiB): the spilling top-k took 2,866 samples against 1,676, with
`MemorySessionImpl.checkValidStateRaw` under `RunSort.radixSort` at 405 samples against 91 (the
spillable scopes give each buffer its own arena). Spill-unit scopes for the runs brought the sink
pipeline back to 992 ms against 917 ms unpressured, but so1 at 128 MiB went from 1,477 to 3,445 ms
(54 stolen runs, 283 MB read back): draft 525. SF1 not run.

### 516 — pass-through match merging screen (2027-01-01)

Laptop, LDBC SF0.1 and LSQB SF1 databases, one run per text, plans compared as explain text, rule
`MergePassThroughMatches` against the same tree without it.

| Texts | Under the rule |
|---|---|
| LDBC queries, 14 `WITH *` split variants (q01, q03, q07, q10, q16-q19, q22, q24, q26-q28, q30) | plan equals the original's, rows equal |
| LDBC shapes: bi04 and ic13 `WITH *` splits, bi07 chain split before its optional legs | plan equals the original's, rows equal |
| LSQB q2 and q4 `WITH *` splits | plan equals the original's, rows equal |
| Unmodified LDBC (30), LDBC shapes (21), LSQB (9) | no plan changes |

The split variants' cost without the rule is in "407 — GOpt audit screens".


### 517 — label-pruned nodes, single-label removal screen (2027-01-01)

Laptop, LDBC SF0.1 database, the LDBC queries and shapes with one labelled node's label removed
(135 variants), one run for plan shapes, 12 runs (median of the last 5, against the labelled
original) for the residuals; rows equal the original's except bi01 without `c`'s label.

| Tree | Variants planning differently |
|---|---|
| before (407) | 78 |
| estimator prices pruned tables only | 39 |
| plus property infos and references narrowed | 17 |
| final (ID and properties narrowed, references republished, fixpoint, recursive endpoints) | 16 |

Residuals (all count the unlabelled variable's key): q22 1.79, q14 1.66, q12 1.58, q13 1.43, q19
1.39, q28 1.38, q11 1.35, q26 1.28, q18 1.24, q16 1.18, q24 0.87, q27 0.85, q29 0.84, q20 0.74, q25
0.68, q15 0.42. No unmodified LDBC (30), shapes (21) or LSQB (9) text changes plan.

### 399 — path mask on the relationship build's extension (2027-01-01)

AWS c7i.4xlarge (Xeon Platinum 8488C, 16 vCPUs), Temurin JDK 25.0.4.1, idle states not changed,
default workers, plan cache off, warm. Per cell 4 JVM launches, before and after interleaved, each
of 10 warm and 30 measured runs; the value is the median over launches of each launch's median,
ms, with the launch range. Before is the tree without 399, after the same tree with it; no
HEAD-vs-HEAD cell. Hub database: synthetic, built with the v0.22.1 CLI, 200,000 `Account` nodes
and 1,600,000 `Transfer` relationships (amount DOUBLE, ts INT64); node 0 has 500,000 outgoing and
500,000 incoming relationships; paths 1 -> 0 -> 2 and 1 -> 5 -> 2. SNB: LDBC SNB SF0.1, `knows`
paths from Person 26388279067534 (hub) and 619 (mid). Every cell returned the same row count
before and after. The relationship build is the wall time of its pipeline (profile), median.

| database | query | rows | before | after | rel build before -> after |
|---|---|---|---|---|---|
| hub | `(a {id: 1})-[* SHORTEST 1..3]->(b {id: 2}) RETURN p` | 1 | 23.7 (22.7-24.3) | 15.2 (13.8-15.6) | 2.25 -> 1.01 |
| hub | `(a {id: 1})-[*1..2]->(b {id: 2}) RETURN p` | 2 | 95.8 (85.6-106.5) | 74.0 (73.4-74.5) | 3.71 -> 1.99 |
| hub | `(a {id: 1})-[*1..2]->(b) RETURN p` | 500,009 | 1,063.7 (1,060.7-1,066.6) | 1,073.0 (1,070.1-1,078.1) | 31.2 -> 33.5 |
| SNB | hub `*1..2` undirected | 9,172 | 24.3 (23.5-25.1) | 24.7 (24.2-25.9) | 1.29 -> 1.33 |
| SNB | hub `*1..3` undirected | 552,881 | 1,714.2 (1,694.8-1,758.9) | 1,729.8 (1,701.5-1,741.3) | 1.44 -> 1.52 |
| SNB | mid `*1..3` undirected | 30,016 | 95.5 (94.0-96.2) | 95.8 (94.6-97.2) | 1.40 -> 1.46 |
| SNB | mid to hub `SHORTEST 1..10` | 1 | 5.3 (5.2-5.6) | 5.2 (5.0-5.3) | - |
| SNB | `a.id % 10 = 3`, `*1..2` undirected | 159,958 | 306.0 (303.0-313.4) | 308.2 (303.0-319.0) | 1.42 -> 1.39 |

The wide hub path (every path through the hub, the mask filters almost nothing) is 0.9% slower with
non-overlapping launch ranges: the mask pipeline 39.5 -> 42.8 ms and the relationship build 31.2 ->
33.5 ms. Skipping the mask there is draft 526. FinBench was not run (no data in the agent's
container).

### 527 — correlated key masks on intersections, is7 (2027-01-01)

AWS c7i.4xlarge (Xeon Platinum 8488C, 16 vCPUs), Temurin JDK 25.0.4.1, idle states not changed,
default workers, plan cache off. SNB SF0.1 rebuilt with the v0.22.1 CLI in the benchmark project's
shape (`HAS_CREATOR` from Post and Comment to Person and `REPLY_OF` from Comment to Post and
Comment as one relationship table each; `KNOWS`; dates as strings), the benchmark's
`is7.ladybug.cypher` with the most replied post (893353237791, 19 rows) and comment (824633825676,
13 rows). Per cell 4 JVM launches of 60 runs each, the three jars interleaved; the value is each
launch's median over all 60 runs, including result rendering, ms (range over launches), and the
execution memory high water. 86912b8 is the benchmark's earlier commit, before is the tree after
changes 399 and 523, without 437 and 527. Rows equal in every cell.

| message | 86912b8 | before | after | high water 86912b8 / before / after |
|---|---|---|---|---|
| post | 17-18 | 51-53 | 17-18 | 7 / 55 / 7 MiB |
| comment | 9-10 | 39 | 9-10 | 7 / 55 / 7 MiB |

Before, the intersection's builds read all 286,744 messages' creator edges and all 1,528 persons'
`KNOWS` edges; after, 1 message and 11 persons, as at 86912b8. The benchmark's SF1 cells (155 ms at
92c580d against 2.22 ms at 86912b8, maintainer's report) were not rerun.

## 446: measured path choice with fused aggregate arguments (2027-01-01)

AWS c7i host C, cpuidle C1E/C6 disabled, JDK 25.0.4, 1 worker (cpus 2,3), runner 2 forks, warm-up 10-15 s,
measure 3-6 s, warm medians in ms; head = 446, base = the tree before it, twin = a second head run.

| cell (types-small) | base adaptive | head adaptive | twin | interpreted | eager |
|---|---|---|---|---|---|
| sum-k014 | 36.14 | 36.43 | 36.17 | 45.16 | 35.70 |
| sum-k016 | 69.58 | 50.99 | 51.14 | 50.70 | 69.57 |
| flt-k008 | 26.94 | 26.94 | - | 35.44 | 26.56 |
| flt-k048 | 155.35 | 153.60 | - | 153.66 | 316.48 |

Geomeans head/base: compute-types 0.965 (twin 0.969), compute 0.991 (twin 0.995), LDBC SF1 30 queries 1.001.

Attribution of the other cases on the same host, types-medium, 8 workers, 2 forks (ms):

| query | interpreted | eager | adaptive |
|---|---|---|---|
| i8-filter-10 | 3.621 | 2.786 | 2.831 |
| u8-filter-10 | 3.536 | 2.790 | 2.824 |
| i32-filter-10 | 5.157 | 3.238 | 3.305 |
| i64-filter-10 | 5.711 | 3.828 | 3.866 |

Warm loops per mode, LDBC SF1, µs per execution: q27 1 worker interpreted 790-847, eager 903-974, adaptive
762-805; q16 362-440, 380-463, 357-424; q28 1 worker 152-172, 162-175, 179-197; q28 2 workers 140-144,
155-179, 159-177.
### 521 — 128-bit quotients once per row (2027-01-02)

AWS `c7i.4xlarge` host A, C1E/C6 disabled, pinned to CPUs 2-3, Temurin 25.0.4.1, JMH run directly with 4
forks, 3 x 1 s warm-up, 5 x 1 s measurement, GC profiler; head is the working tree, base the committed
tree before the change (`99f6650b`), both in the same session.

`Int128DividePairBenchmark` (1,024 rows per operation, µs per operation; mixed-sign two-word dividends,
`narrow` one-word divisors, `wide` two-word divisors; `pair` runs the shipped `Low`/`High` definitions,
`lowOnly` the low word alone as the one-division floor):

| divisor, operation | head carrying | head pair | base pair | floor (low only) |
|---|---|---|---|---|
| narrow, `/` | 10.46 | 22.20 | 21.39 | 9.72 |
| wide, `/` | 13.79 | 23.88 | 26.28 | 12.66 |
| narrow, `%` | 10.36 | 18.82 | - | 9.85 |
| wide, `%` | 14.92 | 32.07 | - | 12.12 |

`Int128ConstantDivisorBenchmark` (2,048 rows, µs; divisor 1000003, the other divisors within 3% except
where noted; dividends of 64 or 100 significant bits):

| form | bits | head | base |
|---|---|---|---|
| plain `/` (carrying) | 64 | 6.32 | 15.81 |
| plain `/` (carrying) | 100 | 19.80 | 44.30 |
| reciprocal `/` (carrying) | 64 | 7.25 (-97: 8.74) | 11.55 |
| reciprocal `/` (carrying) | 100 | 16.16 | 20.96 (1000000007 and -97: 27.7, 28.3) |
| reciprocal `/` (head pair) | 100 | 21.13 | - |
| plain `%` (carrying) | 100 | 19.41 | 38.64 |
| reciprocal `%` (carrying) | 100 | 16.27 | 31.63 |
| `%` | 64 | 6.1-6.3 every form | 6.2-6.3 (plain -97: 9.46) |

`DecimalDownscaleBenchmark` (1,024 rows, µs, head tree; `pair` replays the shipped `Low`/`High` calls):
shift 4: 7.70 carrying, 19.70 pair; shift 18: 8.24 and 19.66; shift 20: 10.72 and 28.13.

Allocation is 0.0-0.3 B per operation in every cell (no per-row object). The carrying forms run
1.7-2.6x faster than the pairs and within 5-23 % of the one-division floor.

### One-word dividends skip the reciprocal

The measurements show one exception: with 64-bit dividends, the reciprocal quotient (7.25 µs, 8.74 µs
for -97) is slower than the plain carrying division (6.32 µs), whose one-word path is one hardware
division; the remainder already had that path (`int128RemainderLow`), which is why every `%` form ties.
`DivisorMagic.int128Quotient` therefore divides a dividend that fits one signed word in hardware; it
cannot overflow, as a divisor with a reciprocal is never -1. The downscales share `int128Quotient`.

Before and after the fast path, AWS c7i host B (same configuration, the same session, JMH 4 forks;
µs per 2,048 rows, divisors 1000003 / 1000000007 / -97):

| cell | before | after | plain |
|---|---|---|---|
| reciprocal `/`, 64-bit dividends | 6.54 / 6.52 / 7.85 | 5.69 / 5.68 / 5.69 | 5.68-5.70 |
| reciprocal `/`, 100-bit dividends | 14.53 / 14.56 / 14.57 | 15.05 / 14.94 / 15.07 | 17.69-17.90 |

and the downscales over 125-bit values only (µs per 1,024 rows, shift 4 / 18 / 20): 6.98 / 7.44 / 9.61
before, 7.22 / 7.29 / 9.65 after. A one-word dividend's reciprocal quotient is 13-27 % faster and ties
the plain division; a two-word dividend pays the branch, up to 3.6 %. Kept: decimal and `INT128` values
of at most 64 significant bits are the common case, and the reciprocal still beats the plain division
on two-word dividends by 15 %.

### 519 — one compare kernel per operator (2027-01-02)

AWS `c7i.4xlarge` host A, C1E/C6 disabled, CPUs 2-3, Temurin 25.0.4.1; head is the working tree, base
the committed tree before the change (`99f6650b`), same session.

`VectorFlavorColdBenchmark` (2,048 `INT64` rows, 32 words per operation; `operators` is how many of the
six operators one call site cycles through; `shared` replays the replaced kernel, which takes the
operator as an argument; `scalar` is the plain loop; JMH run directly, 4 forks, 3 x 1 s warm-up,
5 x 1 s measurement, GC profiler):

| cell | operators | per operator | shared | scalar |
|---|---|---|---|---|
| steady state, ns | 1 | 185.5, 0 B | 186.2, 0 B | 539.7 |
| steady state, ns | 6 | 187.0, 0 B | 6,982.7, 44,032 B | 1,364.9 |
| single shot in fresh JVMs (12 forks x 60), µs | 1 | 545 ± 307 | 497 ± 264 | 177 ± 32 |
| single shot in fresh JVMs (12 forks x 60), µs | 6 | 607 ± 320 | 513 ± 247 | 183 ± 32 |

With six operators at one call site, the shared kernel is not intrinsified and allocates 21 bytes per row;
the per-operator kernels stay at the one-operator time (37x). With one operator they tie. A single shot
in a fresh JVM runs the interpreter and the C1 code of the Vector API (about 91-94 KB per operation
either way) and does not separate the two within its noise.

Not inlined (the call sites of the audit where C2 gave up): the same benchmark with
`-XX:CompileCommand=dontinline` on the public kernel entries only (`VectorFlavors::compareInt*` and the
replayed shared method), so each kernel is compiled on its own with the operators its call site passed
(AWS c7i host B, same configuration, same day; ns per operation):

| operators | per operator | shared | scalar |
|---|---|---|---|
| 1 | 174.3, 0 B | 196.0, 0 B | 492.7 |
| 6 | 173.3, 0 B | 6,531.5, 44,032 B | 1,254.6 |

A per-operator kernel compiled on its own keeps its constant comparison: it stays intrinsified, at the
inlined time and without allocation, where the shared kernel falls back to Java with six operators
(37.7x). A first run of this cell on host A also kept the kernels' private load helpers out of
inlining, which is not a state C2 reaches (the helpers are 16 bytes, below the 35-byte size C2 always
inlines), and made every form allocate; it
is not used.

First executions in fresh JVMs (types-small, eager, 1 worker, `MATCH (n:T) WHERE n.i64n < 0 RETURN
count(*)`, 20 JVMs per cell, median ms of the first, second and third execution, each including
prepare; the `SCALAR_FLAVORS` fault turns the flavour off):

| tree | flavour | 1st | 2nd | 3rd |
|---|---|---|---|---|
| head | on | 1,122.6 | 89.8 | 25.4 |
| head | off | 1,078.0 | 94.5 | 29.4 |
| base | on | 1,120.6 | 79.0 | 36.5 |
| base | off | 1,054.8 | 102.0 | 58.6 |

The interquartile ranges (first execution 1,041-1,184 ms, second 59-183 ms) cover every difference
between the trees; the first execution with the flavour pays about 45-65 ms for loading the Vector API
in both trees.

### 518 — string constants from fused stages (2027-01-02)

AWS `c7i.4xlarge` host B, C1E/C6 disabled, Temurin 25.0.4.1, benchmark runner on LDBC SNB SF1 (b2 and
b2-ctl of the compute workload), eager and adaptive, 1 worker (CPUs 2-3) and 8 workers (CPUs 2-9),
4 forks, 5 runs after a 10-15 s warm-up (2027-01-02); head is the working tree, pre the same tree with this change's
six codegen files reverted, twin a second head cell in the same session; interpreted head as reference.

Warm medians in ms over the pooled runs of the 4 forks, pre / head and twin / head; every cell returns the same result checksum:

| query | workers | mode | head | pre | twin | pre / head | twin / head |
|---|---|---|---|---|---|---|---|
| b2 | 1 | eager | 4,142.5 | 4,915.9 | 4,161.7 | 1.187 | 1.005 |
| b2 | 1 | adaptive | 4,218.1 | 4,961.0 | 4,154.8 | 1.176 | 0.985 |
| b2-ctl | 1 | eager | 3,932.4 | 3,936.8 | 3,947.2 | 1.001 | 1.004 |
| b2-ctl | 1 | adaptive | 3,955.0 | 3,889.3 | 3,960.7 | 0.983 | 1.001 |
| b2 | 8 | eager | 589.4 | 706.7 | 591.8 | 1.199 | 1.004 |
| b2 | 8 | adaptive | 604.6 | 708.5 | 608.7 | 1.172 | 1.007 |
| b2-ctl | 8 | eager | 551.6 | 554.1 | 556.1 | 1.005 | 1.008 |
| b2-ctl | 8 | adaptive | 575.4 | 599.6 | 586.9 | 1.042 | 1.020 |

Fork medians do not overlap between head and pre for b2 in any cell (for example 1 worker eager:
head 4,125-4,162, pre 4,894-4,924). Interpreted head at 1 worker: b2 4,925.8, b2-ctl 4,692.8. b2 now
runs its filter and its `CASE` in one generated region and is 15-17 % faster at 1 and 8 workers, within
5-7 % of its integer-key control (from 25-28 % before). The proposal's note that b2 ran slower eager
than interpreted at 1 worker is not reproduced on this host: eager was equal to interpreted before the
change (4,916 / 4,926) and is 16 % faster now.

### 486 — masked and uncapped correlated domains on the corpus (2027-01-02)

AWS c7i.4xlarge (Xeon Platinum 8488C, 16 vCPUs), Temurin JDK 25.0.4.1, C1E and C6 off, matrix plan
of 18 cells, 4 rounds interleaved, one fork per cell and round (warm-up 10-20 s, at least 10 runs,
measure 3-15 s), interpreted mode. Value: the median over rounds of each fork's median time (ms);
the other columns are ratios to it. Data: the benchmark project's SNB queries
(SemyonSinchenko/ladybug4j-benchmark, `*.ladybug.cypher`) on SF1 data loaded with the v0.22.1 CLI
into the benchmark project's schema (multi-pair `HAS_CREATOR`, `REPLY_OF`, `LIKES`, `HAS_TAG`,
`IS_LOCATED_IN`, `IS_PART_OF`). ic5 from a non-hub person (ic5m; the hub takes 35 s), ic1 and
ic14 with list columns wrapped in `size()` (the runner's checksum does not take lists); LSQB q7
SF1 and the shape bi07 on LDBC SF1. Checksums equal in every cell.

Queries whose plans the rule changes, rule on (default), off and uncapped; native at 8 workers:

| query | default 8w ms | noise | off | uncapped | native | default 1w ms | noise | off | uncapped |
|---|---|---|---|---|---|---|---|---|---|
| bi11 | 81.4 | 0.99 | 2.78 | 0.99 | 0.87 | 337.8 | 1.00 | 1.70 | 1.00 |
| ic1 | 21.8 | 1.00 | 1.14 | 0.69 | 5.20 | 39.9 | 0.98 | 1.33 | 0.39 |
| ic5m | 6,630.9 | 1.00 | 0.99 | 0.87 | 0.09 | 30,372.0 | 1.00 | 1.04 | 0.88 |
| ic7 | 210.6 | 0.98 | 3.83 | 0.99 | 3.09 | 891.2 | 1.00 | 5.21 | 0.99 |
| ic11 | 5.0 | 0.98 | 1.12 | 0.97 | 2.86 | 6.8 | 0.98 | 1.35 | 1.00 |
| geomean | | 0.991 | 1.684 | 0.892 | 1.279 | | 0.994 | 1.754 | 0.805 |

Queries whose plans only uncapped changes, 8 workers:

| query | default ms | noise | uncapped |
|---|---|---|---|
| bi13 | 325.2 | 1.00 | 1.01 |
| bi14 | 1,209.1 | 1.01 | 0.79 |
| bi16 | 8.9 | 1.01 | 1.09 |
| bi2 | 48.6 | 1.01 | 0.94 |
| bi4 | 458.4 | 1.01 | 0.98 |
| bi5 | 42.0 | 0.99 | 2.49 |
| bi6 | 5,464.8 | 1.01 | 1.00 |
| bi8 | 186.0 | 1.00 | 1.13 |
| ic10 | 3,677.0 | 0.99 | 0.03 |
| ic14 | 279.4 | 1.02 | 0.17 |
| ic3 | 477.4 | 0.99 | 1.02 |
| ic6 | 748.2 | 0.98 | 1.00 |
| ic9 | 622.6 | 1.01 | 0.83 |
| is2 | 5.1 | 1.00 | 14.15 |
| lsqb-q7 | 1,329.3 | 0.99 | 1.06 |
| shape bi07 | 12.0 | 1.00 | 6.60 |
