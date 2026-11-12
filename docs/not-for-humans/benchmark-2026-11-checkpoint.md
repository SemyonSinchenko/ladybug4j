# Mid-plan performance checkpoint (change 124.1), November 2026

This is the agent-facing record of the night benchmark of change 124.1 and the analyses that
followed it, from 2026-11-11 to 2026-11-12. It is the evidence behind changes 124.2–124.9 and the
maintainer's reorder of the plan.

It is not normative. Binding outcomes live in the changes' spec deltas. Raw data lives in the
git-ignored `.agents-memory/124-1/`, `.agents-memory/memory-model-research/` and
`.agents-memory/loop-shape-research/`, which a fresh clone does not have. Every number here keeps
its scope, and every number from a session that failed the noise rule is labelled noisy.

## 1. Setup and method

- **Instances:** two AWS `c7i.4xlarge` (Xeon Platinum 8488C, 8 cores × 2 threads, 30 GiB, us-east-1f,
  Ubuntu 26.04.1, kernel 7.0, Temurin 25.0.4.1, 120 GB gp3). They were the instances of change 104.7.
- **Tree:** HEAD `cd1d7f5` (change 124 archived) plus the uncommitted change 124.1 kit. Baseline
  trees B0 = `2544e2e` (104.7 measured tree) and B1 = `b41a13d` (after 105–107, before 108).
- **Kit:** `benchmark/harness/remote/checkpoint.py`, with profiles `checkpoint-a` (small graphs) and
  `checkpoint-b` (medium graphs). The session ran 22:27–05:20 UTC (A) and 22:29–07:03 UTC (B).
- **Placement:** the controller runs on core 0, with one logical CPU per measured core. "Wide" is
  7 workers on cores 1–7.
- **Measurement settings:** the 104.7 setting (at least 10 s warm-up, 30 runs or 60 s) for LDBC,
  LSQB and temporal cells. Short settings (2–5 s warm-up, 10 runs) for the typed experiment.
- **Correctness:** every Ladybug4j cell was cross-checked against the same session's native cell by
  rows and order-insensitive checksum.
- **Datasets:**
  - LDBC SNB SF0.1 and SF1;
  - LSQB SF1 (converted v47 → v49);
  - temporal `small`/`medium`/`large`;
  - the new typed dataset: `types-small` with 1 M nodes and 4 M edges, `types-medium` with 10 M
    nodes and 20 M edges, and 202 queries over 25 column types × 9 shapes.
- **Profilers:**
  - JFR (`profile` settings plus `ladybug4j.jfc`) per fork, with NMT summaries;
  - async-profiler 4.6 (CPU, allocation, lock, wall) for the 10 worst-gap SF0.1 queries;
  - `perf stat` (cycles, instructions, branch misses, dTLB) and `perf record` of native. The VM
    exposes no last-level-cache counters.

## 2. Stability

Both sessions are **not stable**, so every absolute number is noisy.

| Session | Calibration JMH | Calibration native | Cause |
|---|---|---|---|
| A | 4,587 → 4,649 → 5,033 ns (+9.7 %) | +9.4 % | the machine slowed down for both engines alike |
| B | 5,027 → 10,029 (+99.5 % at 01:53) → 4,395 ns | 329 → 653 → 291 ms | a host-side slowdown with negligible steal time |

On B the same HEAD SF1 cell ran 20 % faster at 06:50 than at 00:05. Comparisons between different
phases of B before about 06:30 are therefore unreliable. Same-cell and interleaved comparisons
hold: the shared cell, the trees, the load cells, and native beside Ladybug4j. The shared cell
(LDBC SF0.1 q03/q08/q20/q26, 1 worker, both engines) gave 17.3/17.8 on A and 17.6/17.5 on B, so the
two instances agree.

**Method flaw found afterwards.** With one CPU per worker, warm-up of 5–10 s does not settle the
JIT. In the measured half of q01, C2 still ran about 800 compilations, and the worker thread got
only 38 % of wall time. This inflates the gap of short queries at 1 worker by about 2×.
The next session must either warm up longer or give the JIT its own cores.

## 3. Coverage and correctness

| Workload | ok | unsupported | failed |
|---|---|---|---|
| LDBC SF1 (30) | 30 | 0 | 0 |
| LSQB SF1 (9) | 8 (q5–q9 now run) | 0 | 1 (q3, 4 GiB per-query limit) |
| temporal `medium` (34) | 8 | 14 (unsupported built-ins) | 12 |
| typed `small` (202) | 202 interpreted, 92/92 eager core | 0 | 0 |

**Defects found:**

| Defect | Root cause | Change |
|---|---|---|
| 9 temporal `c0*_ctl` queries fail: "allocator handed out 24250000 bytes … expected 33554432" | `MemorySizes.roundedAllocationBytes` rounds every size to a power of two; Arrow 19 rounds only below its 16 MiB chunk size | 124.2 |
| `a06_risk_score_case(_ctl)`: "Cannot evaluate expression with type AGGREGATE_FUNCTION" | `QueryBinder.requireNoAggregateToEvaluate` rejects aggregates carried from an earlier `WITH`; native checks expression scope | 124.3 |
| LSQB q3 and temporal `b02` exceed 4 GiB; `--memory-budget` cannot lift the per-query limit | a fixed 4 GiB default plus no harness option, and plans that differ from native (q3 builds 72 M two-hop paths, about 11 GB) | 124.4 (option; unlimited default by maintainer decision), 124.5 (join order), 124.7 (distinct state at about 144 B/entry) |
| `f-topk` (FLOAT `ORDER BY … LIMIT 10`) differs from native | **native** v0.22.1 defect: the top-k boundary filter uses IEEE `<`, so `-0.0` is kept or dropped by timing. Ladybug4j returns the full sort's window as the spec requires | 124.4 (data avoids `-0.0`; no spec scenario, by maintainer decision) |
| `d-group`/`dn-group` differ at 4 workers in both engines | parallel `sum(DOUBLE)` depends on addition order; a query-design artifact | 124.4 |

All other results equal native's.

## 4. Results (geometric means of warm medians, Ladybug4j ÷ native; noisy)

**Gap to native:**

| Workload | 1 worker | 4 | 7 |
|---|---|---|---|
| LDBC SF0.1 | 8.8 | 3.9 | 3.1 |
| LDBC SF1 | 6.9–8.7 (drift-bounded) | 3.8 | 4.0 |
| LSQB q2+q4 | 12.0 | – | – |
| LSQB long (q1, q5–q9) | 45 | – | 47 |
| temporal `medium` (8 runnable) | 2.5 | – | – |
| typed `small`, interpreted / eager | 3.0 / 2.1 | – | – |
| typed `medium`, interpreted / eager | 2.6 / 1.8 | – | – |

At SF0.1, 104.7 measured 8.7 at 1 worker and 3.3 at 7, so the gap is unchanged.

**Typed gap by shape** (`types-small`, interpreted):

| distinct | expr | scan | group | topk | agg | filter | extend |
|---|---|---|---|---|---|---|---|
| 0.72 | 2.3 | 2.6 | 2.6 | 3.6 | 4.0 | 4.4 | 9.5 |

**Long LSQB queries per query (1 worker):**

| Query | Gap | Explanation |
|---|---|---|
| q1 | 1,477 | native uses `COUNT_EXTEND_CHAIN` and never enumerates; we enumerate 221.6 M paths |
| q9 | 842 | native uses `COUNT_ANTI_EDGE_CHAIN` |
| q6 | 74 | join order (native: one hash build of 10,491 rows) |
| q8, q5, q7 | 6.9, 4.0, 3.5 | per-row cost |

**Regression across trees** (interleaved, two rounds on A):

| Comparison | 1 worker | 4 workers |
|---|---|---|
| HEAD vs B0, SF0.1 | 1.052 and 1.078 | 1.022 and 1.008 |
| HEAD vs B0, SF1 | 0.912 | – |

The split between 105–107 and 108–124 is not stable across rounds.

**Code generation (eager ÷ interpreted):**

| Measure | Ratio |
|---|---|
| Runner cells, SF0.1 | 0.97 (1 worker), 0.86 (4 workers) |
| JMH per execution | 0.83 (SF0.1, 1 worker), 0.85 (SF0.1, 4 workers), 0.79 (SF1) |
| Typed core shapes | 0.70 (`small`), 0.67 (`medium`) |
| Tiered | 0.94 |
| Adaptive | 1.01–1.02 |

**Other measurements:**

| Measure | Result |
|---|---|
| Cold start, SF0.1 (open + prepare + first execution) | native 114 ms; Ladybug4j 1,869 ms; with a JDK AOT cache (`-XX:AOTCacheOutput` training run in load mode) 1,139 ms |
| GC variants vs G1 | Parallel 1.01, ZGC 1.08, G1 with fixed 2 GB heap 1.05 |
| Load, executions per second (Ladybug4j vs native) | SF0.1 interactive, one worker per query, 8 clients: 442 vs 4,802. SF1 interactive: 61 vs 487. LSQB analytic: 1.1 vs 7.1. Eager does not change throughput |
| Median heap per execution | SF0.1 218 KB; SF1 428 KB (max 1.9 GB); `types-medium` 2.4 MB (max 4.3 GB) |
| Peak RSS | at most 821 MB |

## 5. Where wall time goes

### 5.1 Short queries (most LDBC; 0.2–2 ms vs native 12–200 µs)

75–95 % of wall time is fixed per-query cost.

Shares at 1 worker, with JIT threads excluded:

| Query | per-row | arena close | other framework | drain | JVM |
|---|---|---|---|---|---|
| q03 | 3 % | 71 % | 19 % | 6 % | 1 % |
| q02 / q09 | 18–19 % | 54–57 % | 19–20 % | 5–6 % | 2 % |
| q01 | 45 % | 32 % | 17 % | 4 % | 2 % |
| q17 / q20 | 75–82 % | 3–10 % | 10 % | 4 % | 1 % |

- **Shared FFM arena close.** Each `MemoryOwner` holds an `Arena.ofShared()`. Closing it
  handshakes every JVM thread, at about 7–10 µs fully loaded. q03 closes 20 per execution, q01 49,
  q09 76, and about 175 at 4 workers.
  - The top Ladybug4j caller frame is `MemoryOwner.closeOwnerArena`.
  - Shared-close cost grows superlinearly with thread count (JDK-8335480 review: 52 µs at 1
    thread, 2.2 ms at 16). This is why the gap grows with workers: q01 is 27× at 1 worker and
    102× at 7.
- **Other framework work:**
  - memory bookkeeping 5.8 % (an ArrowBuf, ledger, segment and lease per buffer, plus zeroing);
  - operator setup 4.1 %; storage checks 2.6 %, including a 4 KB page buffer and a fingerprint
    check per query;
  - scheduling 2.2 %, park/unpark 1.8 %, Arrow export 0.9 %.
  - Context switches: 2.05 M for the 30-query session, against native's 2,751.
- **At 7 workers** workers are only about 47 % busy, and per-worker setup is 18 % of wall time.
- **JVM.** GC barely moves the median but moves p95 (q01 p95 5.3 ms against a 1.6 ms median).
- **Removing work.** Removing arena closes would take the modelled gap of the 10 worst queries
  from 20.3× to 12.7×; removing all framework overhead would take it to 8.1×.

### 5.2 Per-row work

The typed experiment, where fixed cost is under 10 %, measures per-row cost:

| Shape | Ladybug4j ÷ native |
|---|---|
| scan | 3–7× (i64 count 4.9 vs 1.4 ns/row) |
| filter | 4.5–12× |
| aggregate | 2.4–15× |
| expression, interpreted | 4–10× |
| expression, eager | 1.4–2.8× |
| string | about 1× |
| int128 / decimal38 | faster than native |

IPC is 1.83 for Ladybug4j against native's 2.07 at 1 worker, with 4.7 branch misses per 1,000
instructions against 1.0.

### 5.3 Medium and long queries

1. **Plan shape** (124.5, 124.6): count chains (q1, q9) and join order (q3, q6, `b02`).
2. **Fixed cost per extend call for one bound node.** Each call costs about 640–840 ns, against
   native's 10–80 ns. This is 50–90 % of LSQB q2/q4/q30, the rest of q6, and the typed extend.
   The cost comes from:
   - `RelTableScanState.init`/`next` re-validating per call;
   - `openColumns` reopening every column when consecutive bound nodes fall in different node
     groups. Each reopen goes through `Column.openSegments` and allocates a list, `Segment`,
     `Codec` and a concatenated string: 2.7 GB per execution on q4;
   - `decodeDenseHeaders` decoding twice per node;
   - `ValueVector.checkedView` allocating per `view()` (3.8 GB per typed extend execution);
   - for strings, `commitUtf8` rewriting all remaining offsets up to capacity on every commit
     (`ValueVector.java:2146`).

   No change in the order table addresses this. Change 134 adds kernels inside extend but keeps
   the per-call cost.
3. **One-value-at-a-time bit-unpacking.** `Codecs.java:742-775` unpacks one value at a time, where
   native uses FastPFor's unrolled 32-value routines (`compression.cpp:681-691`). It accounts for
   35–55 % of samples on scan-heavy queries.
4. **No in-scan predicate.** q20 (68×) decodes `content` for 1.8 M comments before
   `length > 1000` keeps 628. Change 133 covers this.
5. **Primary-key lookup decodes a 2,048-row window per key.** About 32 µs per key, 95 % of q17
   (`QueryPrimaryKeyLookup.java:246/267`). No change covers it.
6. **Scaling at 7 workers:**
   - 13 % of samples are page reloads in warm runs (`BufferManager.load`); the cause is
     unverified;
   - the per-batch `SelectionEdits.tupleCount` costs 3–6 %;
   - single-morsel sources serialize q1 and q17.

## 6. Memory model research (input to change 124.8)

- **Why one shared arena per owner.** Stage 05 made Arrow own the bytes, with FFM segments as
  bounded views; stage 15 made the views share an arena per owner. The rule that follows: a
  stale segment must fail, never read freed or reused memory.
  - 104.3 dropped a buffer pool (+0.18 µs per buffer at best) and rejected global-scope segments.
    That is the origin of the "no unscoped segments" rule.
  - 104.5 consolidated owners, with q08 −56 % and q09 −37 %. It rejected one arena per scope
    because growing and spilled buffers would hold memory.
- **Options evaluated:**

| Option | Verdict | Why |
|---|---|---|
| A. `ArrowBuf.getLong` without arenas | rejected | default mode reads a volatile refcount per access and races with a free on another thread (1.43 ns/row against 0.58 for clean FFM); unsafe mode (0.49 ns/row) turns stale access into SIGSEGV or reused memory; `ArrowBuf` sits on `sun.misc.Unsafe` memory access (JEP 471/498, removal planned after JDK 26); Arrow's proposed `arrow-memory-ffm` (PR #1334) reads through one unbounded segment |
| B. Own layout over FFM | rejected | same bytes, same lifetime problem, and loses Arrow export, IPC and spill |
| C. Few long-lived arenas with slicing | **recommended** | the JDK team's advice ("shared arenas are only meant for long-lived lifetimes", panama-dev 2024-07), Lucene's fix (lucene#13325, PR #13570), and the javadoc `SlicingArena` |

  The "mutable builder frozen at stage boundaries" idea was also rejected. The handshake happens
  when bytes are freed, frozen or not, and buffers are reused across batches by design.
- **Arena kind has no per-row cost.** Shared, confined, global and auto arenas measure
  0.58–0.63 ns/row in a clean loop (laptop smoke).

## 7. Loop-shape research (input to change 124.9)

Microbenchmark of `x < c` producing a selection over 1 M INT64 rows. Laptop smoke on one pinned
i5-1335U P-core, about ±15 %, so the numbers are relative only:

| Variant | ns/row |
|---|---|
| current interpreted shape | 9.8 (50 % pass), 4.1 (0.5 % pass) |
| current shape, branch-free | 2.35 |
| clean FFM loop: final local segment, counted int loop, one pass, branch-free | 0.58 |
| `long[]` / raw Unsafe | 0.36–0.69 / 0.45–0.56 |
| Vector API compare into a bitmask | 0.21 |
| bit-unpack width 11: current / width-specialized | 1.01 / 0.67 ns/value |

The checks are not hoisted because of how the code indexes, not because of FFM:

1. **Non-linear indexes.** `Operand` reads `(position & rowMask) | fixedRow`, the trick that
   serves flat and unflat inputs from one flavor (`Operand.java:79-81`). Bits are addressed as
   `bit >>> 3` (`Validity.java:27-43`, `VectorView.java:341-347`). C2 eliminates range checks
   only for `a*i + b` indexes.
2. **Two data-dependent branches per row:** `setValid`/`setNull` and `if (passes)`.
3. **A byte read-modify-write per Boolean**, which is a loop-carried dependency.
4. **Three passes per filter:** compare, select, then `SelectionWriter.publishIndexed`, which
   re-validates every position (5–15 % of samples).
5. **Fused stages** iterate `while (bits != 0)` with `numberOfTrailingZeros`, which is not a
   counted loop, and do a per-row `VectorOps.setBit` read-modify-write (`StageEmitter.java:189-200`,
   `:571-620`).
6. **Zero-length heap segments** (`VectorView.EMPTY`, `ArrowSegments:33`, `BufferLease:117`)
   make segment call sites polymorphic. This is a secondary effect, about 10 % in the mirror.

Native v0.22.1 filters with AVX2 compare → `movemask` → compaction into `sel_t`
(`simd_filter_avx2.cpp:128-153`), or a branch-free `buf[n]=pos; n+=r` loop
(`binary_function_executor.h:188-197`).

The conflict with accepted outcome K7 (one emitted flavor, no per-batch choice): the
`rowMask|fixedRow` trick exists to serve one flavor, and it is now the main per-row cost.

## 8. Recommended plan (as proposed on 2026-11-12)

| Change | Purpose |
|---|---|
| 124.2 | allocator rounding |
| 124.3 | binder carried aggregates |
| 124.4 | harness, query-limit option, typed data, unlimited default |
| 124.5 | native join-order parity |
| 124.6 | count-chain rewrites |
| 124.7 | distinct state footprint |
| 124.8 | per-execution arena with regions |
| 124.9 | kernel loop contract |

Candidates not yet drafted:
- per-call extend and scan cost (reuse scan state and columns across bound nodes, no view
  allocation per call, a `commitUtf8` fix);
- batched primary-key lookup;
- morsel parallelism for small sources;
- benchmark-kit warm-up on one CPU.

## 9. Data locations (git-ignored, may be missing)

- `.agents-memory/124-1/checkpoint-a/`, `checkpoint-b/`, `extra-a/`: result documents, JFR
  (`*.jfr.zst`, `*.views.txt`, `*.nmt.txt`), async-profiler, perf, attribution, JMH, `report.md`.
- `.agents-memory/124-1/analysis/`, `analysis-b/`: attribution scripts and outputs, native and
  Ladybug4j LSQB plans and profiles.
- `.agents-memory/memory-model-research/` (`notes.md`, `external.md` with sources) and
  `.agents-memory/loop-shape-research/` (benchmark sources and raw JMH output).
