# Design

## Context

Change 135: JMH `gc.alloc.rate.norm` per query (jmh-a), runner memory and process facts
(`heapAllocatedBytesPerExecution`, `ownersPerExecution`, `arenaClosesPerExecution`, context
switches over the measured runs) for gaps-a SF0.1 and SF1, `perf stat` per engine, async-profiler
allocation profiles in the diagnostic forks.

## Decisions

### D1. Attribution set

q03, q09, q13, q19, q21, q29, q30 (point lookups, data-growing allocators, the heaviest hand-offs)
at SF0.1 and SF1, one worker, long warm-up: allocation by site (async-profiler `alloc` cut to the
measured window), owners by kind, hand-offs by cause. Output: a table of constant and
data-dependent parts per query, ranked by time share.

**Result (2026-11-18).** The tree is HEAD plus change 135.4. Facts come from the 135.4 gate's
1-worker LDBC runs (AWS host B at SF1, host C at SF0.1). Owner sites come from a temporary probe,
1/64 sampled, on `MemoryOwner.allocate` (not committed). CPU shares come from async-profiler `cpu`
over one local fork at SF0.1, 1 worker; they cover warm-up, but are dominated by the steady state.

1. **Most of the scale growth in the set is the same artefact as in 135.4: different work.** At
   SF0.1 the fixed parameters of q01-q07, q09 and q10 return 0 rows, and at SF1 they return 1-5
   rows. In queries that return the same row at both scales, the owner growth comes from data-sized
   state (hash-table chunks, intermediate row buffers growing, frontier buckets). For example, q30
   has 59 hash-table chunk owners and 48 row-buffer growths per execution at SF0.1, and q13 goes
   from 30 to 72 owners. The proposal excludes data-sized state from setup. No per-execution setup
   site was found whose count grows with the pages read within a morsel. The decode scratch
   (`DecodeScratch.grow`) grows a few times per execution because it starts small in every
   execution; that is plan-shaped (bounded per column and morsel).
2. **The constant part dominates a one-row hit.** `q03h` (the q03 shape with SF0.1 post 32484)
   takes 216-274 us against native's 20 us, and 54 us when it misses. CPU shares:

   | Cause | Share | Kind |
   |---|---|---|
   | Release of the result batch: one owner arena per result column buffer (`RowBuffer.grow` under the result governor, about 9.4 owners per execution for 3 string columns), each closed with a handshake (`ExportedResult$Batch.releaseView` -> `PublicationRetain.close` -> `closeOwnerArena`) | 19 % of the main thread, plus most of the VM thread's 15 % of all CPU (`VM_HandshakeAllThreads`) | constant per result batch |
   | Worker setup (`StreamingTask$Worker.create`): operator local states, vectors of 2048 rows | 35 % of the worker thread | constant per plan |
   | Zeroing fresh buffers (region slices, scratch, validity resets), mostly inside worker setup | 18 % of the worker thread | constant per plan |
   | Snapshot checks per execution (`PageFile.requireUnchanged`, `CheckpointFingerprint.read`, `PendingWalArtifacts.requireClean`) | 10 % of the main thread | constant per execution |
   | Execution region close (one handshake) | 4 % of the worker thread | constant (135.4 bound) |
   | Flat-chunk selection owners (`SelectionVector.installSinglePosition`) | 4-9 owners per execution | constant per plan |

3. **Thread hand-offs.** With 1 worker, context switches per measured execution are 5-16 at SF0.1
   and 13-55 at SF1 in most queries; q30 has 107 and 412. They follow the rows returned and the
   morsels claimed (q30 claims more at SF1). A one-row hit pays the main-to-worker hand-off and
   the result hand-off.

**Steps chosen (2026-11-18).** The maintainer was away and had authorized continuing in order, so
the ranking above decides the choice. Each step is measured separately and is reverted if it
loses (D2).

- **Step 1.** A row buffer allocates the first buffers of all its non-nested columns as one buffer
  group: validity, values, offsets and the first string bytes. So a result batch has one owner
  arena instead of one per column buffer. The group is used only when its single rounding costs no
  more bytes than the separate buffers (`MemorySizes.groupFits`).
  - String columns group. For three string columns, as in q03, the group takes 131 072 bytes
    against 148 224 separately, because each column's 2049 offsets round 16 KiB up to 32 KiB.
  - A fixed-width column of 2048 rows keeps separate buffers. Its values fill 16 KiB exactly, so a
    group would round up to 32 KiB. A first gate build without this check doubled such batches,
    which `ResultStreamTest`'s back-pressure bound caught, so that build was stopped and re-run. A buffer that grows leaves the group, as UTF-8 data
  leaves a vector's group. The group closes with the row buffer. This targets the largest constant
  cause of a one-row result and applies to every row buffer except hash-table chunks, which
  already borrow from their chunk.
- **Not taken.** The snapshot checks are the read-only safety checks that refuse a database
  changed under the reader. Making them cheaper changes a safety contract, which needs the
  maintainer. Worker setup and zeroing need retained per-statement worker state, which is a larger
  design; it is left for the maintainer, with these numbers.

### D2. Steps and gate

One step per ranked cause, each with an allocation-budget test (AGENTS.md "Evidence") and an AWS
measurement against HEAD in the same session (the attribution set plus LDBC SF0.1 and SF1 at 1 and
4 workers). Kept when it lowers the target's time beyond the noise rule without regressions.

**Result of step 1 (2026-11-18).** AWS c7i.4xlarge, same session. `base` is HEAD plus change 135.4;
`s1` is the step. Ratios are s1/base medians, with minimums in brackets; checksums are equal in every
cell.

| Cell | Geomean | Target |
|---|---|---|
| D1 set + `q03h`, SF1, 1 worker, 60-90 s warm-up (host A), two orders | 0.978, 0.967 (0.960, 0.957) | q03 0.44, 0.96 (0.65, 0.80) |
| D1 set + `q03h`, SF0.1, same (host A), two orders | 0.944, 0.898 (0.919, 0.950) | `q03h` 0.63, 0.94 (0.61, 0.74) |
| LDBC SF1, 4 workers (host B), two orders | 1.000, 0.964 (0.979, 0.971) | q03 (0.52, 0.51) |
| LDBC SF0.1, 4 workers (host C), two orders | 0.991, 1.000 (0.989, 1.005) | q03 misses at SF0.1 |
| LDBC SF1, 1 worker, 60-90 s warm-up (host B) | 0.986 (1.004) | q03 0.45 (0.58) |
| LDBC SF0.1, 1 worker, 60-90 s warm-up (host C) | 1.005 (0.998) | - |

The step halves a one-row string result: q03 at SF1 drops from 250-264 us to 112-117 us in three of
four cells. It is neutral elsewhere. No query is slower in every cell. Single-fork outliers point
both ways and do not repeat across cells:

- q08 SF1, 1 worker: 1.24 (1.33), but 0.86-1.11 with 4 workers.
- q09 in the D1 set: 1.04-1.08. It returns no rows at SF0.1, so no row buffer is allocated there.
- q16 SF0.1, 1 worker: 1.33 (1.15).

These match the per-fork JIT bimodality that change 135.6 addresses (q19's base ran its slow mode,
4.5 ms against 2.0 ms, in one SF0.1 cell). **Kept.**

Growth from SF0.1 to SF1 on the step's tree (`benchmark/harness/remote/setup_growth.py`, D1 set,
1 worker):

| Query | Heap | Owners | Context switches | Morsels | Time | Rows |
|---|---|---|---|---|---|---|
| q03 | 1.39 | 1.77 | 1.46 | 1.00 | 2.19 | 0 -> 1 |
| q09 | 1.26 | 1.18 | 8.12 | 1.00 | 2.54 | 0 -> 1 |
| q13 | 3.16 | 2.40 | 1.76 | 1.00 | 75.2 | 1 -> 1 |
| q19 | 1.30 | 1.01 | 0.92 | 1.00 | 5.25 | 1 -> 1 |
| q21 | 1.12 | 1.42 | 1.64 | 1.00 | 2.00 | 1 -> 1 |
| q29 | 1.43 | 1.91 | 1.11 | 2.50 | 2.11 | 1 -> 1 |
| q30 | 1.36 | 1.47 | 3.95 | 2.20 | 12.2 | 1 -> 1 |

The morsels count only source morsels. A query that expands one bound node into many edges claims
one morsel at both scales: q13 claims 1 morsel while its time grows 75x. Its owners and heap then
grow with the data-sized state the expansion builds (aggregate hash tables, intermediate row
buffers; the owner probe of D1). The runner's owner count does not separate that state from setup.
Splitting it needs owner counts by purpose per execution. That is recorded here as the open part of
"setup grows no faster than morsels": the spec delta's scenarios test the one-row lookup and the
scan, where the split is not needed. Data: `.agents-memory/135-5/aws/{A,B,C}`.
