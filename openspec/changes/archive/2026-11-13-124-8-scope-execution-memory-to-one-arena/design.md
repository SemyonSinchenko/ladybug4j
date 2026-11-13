# Design

## Context

- **Bytes and views.** Arrow owns the bytes (stage 05 D1). FFM segments are bounded views, created
  only by `ArrowSegments` (`ofAddress(addr).reinterpret(cap, arena, null)`).
- **Arenas.** Since stage 15 each owner shares one shared arena among its leases. The arena
  closes at physical release, before the last Arrow reference drops, so a saved segment never
  reads freed memory.
- **History of attempts.** 104.3 measured 7.3 µs per shared-arena open plus close against 0.18 µs
  of Arrow bookkeeping. It dropped its pool and rejected global-scope segments. 104.5 grouped
  buffers per owner and rejected one arena per scope.
- **Lifetime boundaries already in the code.** Execution buffers live under the query's `EXECUTION`
  governor (`Connection.admitQuery`, `Connection.java:463`). Results live under a separate
  `CLIENT_RESULTS` governor (`Connection.openResults`, `:366`), and `transferToResult` has no
  production caller. So no execution buffer outlives its execution.
- **Remaining owners.** The 104.5 census of tree C shows that almost every remaining owner has
  query lifetime: vector buffers 29 %, chunk regions 16 %, `DecodeScratch` 11 %, `RowBuffer` 9 %,
  single-position selections 7 %, directories 11 %.

## Goals

1. At most one shared-arena close per execution for the execution governor, plus one per
   excluded owner.
2. Unchanged results, diagnostics and stale-access determinism after the execution ends.
3. A bounded memory cost: closed-but-unreleased bytes stay at or below a cap. Above the cap,
   allocations fall back to today's model.
4. No change to kernels, decoders, codegen, export or results.

## Decisions

### D1. Lifetime is a governor property

`SegmentLifetimeMode` gains `EXECUTION_REGION`. Modes are already per governor, never global.
`Connection.admitQuery` selects it for execution governors only. `OWNER` remains for every other
governor, and `CHECKED_LEASE` remains for tests.

### D2. Region chunks and slices

- **Chunks.** A region chunk is one Arrow buffer, reserved through the governor and the worker
  credit. Its default size is 256 KiB, configurable within 64 KiB–1 MiB; task 2.1 measures the
  choice.
- **Workers.** Each worker owns a bump pointer into its current chunk, so allocation takes no lock
  and no atomic per buffer. A chunk that cannot hold a request is retired, and a new one is drawn.
- **Alignment.** Slices start at 64-byte offsets, as group members do today.
- **Segments.** A slice's segment is `ArrowSegments.slice(chunk, offset, size, executionArena)`:
  bounded to the slice and scoped to the execution arena.
- **Zeroing.** Fresh slices are zeroed on allocation, because Arrow buffers are not zeroed;
  "Members read as fresh buffers" still holds.

### D3. Owners keep authority; release is logical until the end

- A region member has a `MemoryOwner` with a region flag. Leases, retains, close idempotence, leak
  reports and transfer checks are unchanged.
- Closing the owner and its last lease marks the member closed and adds its bytes to the
  execution's closed-but-unreleased counter.
- The bytes stay reserved, and the slice is never handed out again within the execution.

### D4. Execution end

`MemoryGovernor.close()` for an execution governor performs these steps in order:

1. join and validate that every member has closed. Members still open are reported as leaks, as
   today.
2. close the execution arena: one handshake.
3. release every chunk's Arrow reference.
4. return the reserved bytes to the database budget.

Failure and cancellation take the same path after siblings join. A close that cannot complete,
because a worker never joined, is reported, and the whole region stays accounted as leaked; the
governor does not free it.

### D5. Exclusions and fallbacks

| Allocation | Model | Reason |
|---|---|---|
| `CLIENT_RESULTS` / export, `PAGE_CACHE`, `DERIVED` | owner arena | outlive the execution |
| size ≥ threshold (default 1 MiB) | owner arena | a 7 µs close is small next to zeroing 1 MiB (about 24 µs) |
| growth beyond the first allocation | owner arena | geometric growth would otherwise pin up to about 2× |
| spillable state (change 138 on) | owner arena | spilled buffers must free their bytes |
| closed-but-unreleased bytes ≥ cap | owner arena | bounds pinned memory |
| a new chunk does not fit the query's limit | owner arena | a query that fits with an arena per owner must not fail on chunk granularity (added after the full check with the region as the default) |

The cap defaults to `max(64 MiB, 25 % of the query's effective limit)`, configurable through
`ExecutionOptions`. Every fallback is counted by reason in the profile.

### D6. Export and transfer

An execution buffer never becomes a result buffer: `transferToResult` has no production caller. A
future caller must transfer a region member by copying it, with the copy counted, or by allocating
the result outside the region. A test asserts that a region member cannot be exported directly.

### D7. Metrics and explain

`MemoryMetrics` adds:
- region chunks and region bytes;
- closed-but-unreleased bytes and their high-water mark;
- fallbacks per reason;
- arena creations and closes per execution.

`PROFILE` and the benchmark document's memory facts report them.

### D8. Interaction with checked-lifetime mode

`CHECKED_LEASE` keeps one arena per lease and ignores regions. The mode-agreement scenario covers
all three modes.

### D9. Why not reuse chunks across executions now

Reuse is safe only after the arena that scoped a chunk has closed. Without that, a stale segment
could read reused memory. It is a possible follow-up if the gate shows remaining `munmap`/TLB
shootdown cost, which change 104.6 suspected. The gate measures `/proc/interrupts` TLB counts to
decide.

## Implementation notes (tasks 3.1–3.5)

- **Per-thread cursors.** Allocation sites receive no worker handle (`ScratchBuffers.allocate`, vector
  allocation), so the region keeps each allocating thread's bump cursor in a `ThreadLocal` owned by
  the region. A slice costs one thread-local lookup, with no lock and no atomic. Chunk draws
  synchronize once per chunk. Entries of pooled threads go stale with their region and are expunged
  by later executions. A worker credit, when the caller passes one, reserves the chunk.
- **Zeroing once per chunk.** A chunk is zeroed when it is drawn. No slice is handed out twice, so
  every slice reads as zeroed bytes without a fill per buffer.
- **Members hold no Arrow buffer.** A member's `MemoryOwner` has no `ArrowBuf`, and its leases take
  no Arrow reference: the region's chunk keeps the bytes alive. This also removes the ArrowBuf,
  ledger and retain bookkeeping per buffer that report section 6 attributes 5.8 % to. A member's
  size is the allocator's rounded target, as for an owner allocation, so capacities are the same in
  every mode.
- **The closed-but-unreleased authority is the region.** The cap and the leak check read the
  region's own counter. `MemoryMetrics` mirrors it as a gauge, because tests may share one metrics
  instance between governors.
- **Region-close failure.** `MemoryGovernor.close()` still returns its floor and closes its holder
  when the region has open members, then throws. `StreamingExecution` attaches that failure to the
  stream's failure.
- **The switch.** `ExecutionOptions.executionRegion` is on by default since the gate (task 5.2, the
  maintainer accepted the switch on 2026-11-13). `ExecutionOptions.regionSettings` holds explicit
  region sizes, or `null` for `ExecutionRegion.Settings.defaults` of the query's effective limit,
  which `Connection.admitQuery` computes. For measurements, these turn the region off: runner
  `--no-execution-region`, `LdbcCompatibility --execution-region false` (make `REGION=false`), and JMH
  `region=false`.
- **Growth.** Every allocation that replaces a buffer that grew goes through
  `MemoryOwner.allocateGrown` or `ScratchBuffers.allocateGrown`: vector UTF-8 data and `growTo`,
  `RowBuffer`, `SortRun`, `DecodeScratch`, `FrontierRuntime`, the aggregate directory,
  `SelectionVector` scratch, and `PackedChildSlices`. A first allocation stays in the region.
- **Mode agreement in the suites.** The mode-parameterized suites run in all three modes. Where a
  suite expects physical release, it ends the execution first in region mode (`ExecutionEnd`), so the
  owner modes still assert immediate release. In region mode, byte gauges and Arrow bytes count
  region chunks, and closed members stay reserved until the execution ends; these are the region
  counts the requirement excludes. Cases that publish or transfer an execution owner are skipped in
  region mode, because the region forbids exactly that; `ExecutionRegionTest` covers the guard. Two
  `DataChunkPoolTest` cases that assert a discard frees its bytes at once are skipped in region mode
  for the same reason. `SegmentLifetimeModeEquivalenceTest` now copies its result out of the
  execution into a results-governor owner, as production does, and compares all three modes: values
  and every counter are equal except arena counts and the chunk-granular high-water mark.

## Experiment and gate

**Phase 1: microbenchmarks.** JMH `smoke` with `-prof gc`, focused cases; laptop for proportions,
AWS for numbers.
- Shared-arena close cost against live and parked JVM threads (1, 5, 17).
- N = 20/80 owners against one region with N slices plus one close.
- Allocation cost per buffer: owner (ArrowBuf, ledger, segment, lease) against a region slice.
- A sum loop over 2,048 LE longs from a region slice and from an owner segment, which must be equal.

**Phase 1 results (task 2.1, 2026-11-12).**
- **Scope.** `ExecutionRegionBenchmark` in `common`, JMH `smoke` preset (1 fork, 2 × 1 s warm-up,
  3 × 1 s measurement, `-prof gc`). It ran on the maintainer's laptop: 12 CPUs at about 3.9 GHz,
  JDK 25. The region side is modelled with the prototype's primitives: one Arrow chunk reserved
  through the governor, one `Arena.ofShared()`, and zeroed bounded slices at 64-byte offsets. The
  numbers are proportions, not AWS numbers. Error bars are wide (3 iterations).
- **Shared-arena open and close.** Other threads parked: 7.0 µs (1 thread), 9.5 µs (5), 12.7 µs
  (17). Other threads running: 7.6 µs, 16.8 µs, and 3.3 ms ± 8.3 ms at 17 threads. That last cell
  oversubscribes 12 CPUs, so the handshake waits for descheduled threads to reach a safepoint.
  Each close allocates 48 B.
- **One execution of 4 KiB buffers, each allocated, zeroed, written, read and closed.**

  | Buffers | Owner per buffer | Region, 64 KiB chunks | 256 KiB | 1 MiB |
  |---|---|---|---|---|
  | 20 | 150–171 µs, 9.4 KB | 10.0 µs | 10.6 µs | 10.1 µs |
  | 80 | 608–734 µs, 37.8 KB | 17.0 µs | 16.3 µs | 15.4 µs |

  The owner side costs about 8 µs per buffer, almost all of it the arena close. The region side is
  15–40× cheaper and allocates 0.5–2.4 KB per execution.
- **Bookkeeping per buffer, no arena on either side.** Owner (Arrow buffer, ledger, owner, scope
  slot, in `CHECKED_LEASE` mode without a lease): 329 ns and 256 B. Slice: 4.4 ns and 40 B. The
  prototype's member owner and lease add back part of the owner side, so 4.4 ns is a lower bound.
- **Sum loop over 2,048 LE longs.** Owner segment 443.9 ns; region slice 443.9 ns. They are equal,
  as required.
- **Chunk size.** Chunk size makes no difference within the noise from 64 KiB to 1 MiB. The
  default stays at **256 KiB**: it holds 64 buffers of 4 KiB, so q03-sized executions need one
  chunk per worker. It also keeps the unused tail of a retired chunk small next to the cap.

**Phase 2: prototype behind the mode.**
- Run the full ownership, race, leak, pool, cancellation and allocation-budget suites in `OWNER`,
  `CHECKED_LEASE` and `EXECUTION_REGION`.
- Run LDBC SF0.1 compatibility and the typed `tiny` cross-check under `EXECUTION_REGION`.
- Read the handshake log for q01, q03, q08 and q09.

**Phase 2 results (tasks 3.4–3.5, 2026-11-12, laptop, correctness only).**
- The `common` memory suites pass in all three modes (622 tests, 11 publish/transfer cases skipped
  in region mode), and so does `SegmentLifetimeModeEquivalenceTest` over three modes.
- `ExecutionOwnerBudgetTest` and `ExecutionAllocationBudgetTest` pass with the switch on: one arena
  created and closed per execution plus the excluded owners, and the heap per execution within the
  per-operator allowance.
- LDBC SF0.1 compatibility with `--execution-region true`, 1 and 4 workers: 130 passed, 0 failed.
- Typed `tiny` against native (`native_runner`, 1 thread), the change with `--execution-region`: at
  1 worker all 202 queries have native's rows and order-insensitive checksum. At 4 workers, 200 are
  equal and `d-agg` and `dn-agg` report `mismatch` (a run differing from its own cold run). Both
  report it without the region too (3 forks, 20 runs each): a parallel `sum` over DOUBLE values
  depends on the merge order. This is not a region effect.
- Example memory facts (typed `tiny` `b-scan`, 1 worker): 8 owners, 1 arena close, 1 chunk, 0
  fallbacks per execution.

**Phase 3: AWS gate.** One instance, one session, HEAD against the change interleaved per cell:
- LDBC SF0.1 and SF1 at 1/4/7 workers;
- `LdbcExecutionBenchmark` at the `full` preset;
- the change 104.6 attribution phase;
- the SF0.1 load cells;
- warm-up long enough for C2 to settle on one CPU (report section 2).

**The kit profile (task 5.1).** `checkpoint.py --profile gate-124-8` builds the base tree from
commit `30d5479` (HEAD before this change; upload its tarball to `build/checkpoint/trees/`), then
runs:
- `gate-sf01`: LDBC SF0.1 at 1, 4 and all wide workers;
- `gate-sf1`: SF1 at 1 and 4 workers;
- `gate-jmh`: `LdbcExecutionBenchmark` at the `full` preset, `region=false,true`, in the change's
  tree;
- `gate-attribution`: the change 104.6 attribution, every setting with and without the region,
  recorded forks with handshake logs;
- `gate-load`: SF0.1 load cells with 1, 4 and 16 clients.

Every runner cell interleaves the base tree and the change with `--execution-region`, alternating
which runs first. Each run is bracketed by `/proc/interrupts` TLB readings (`*.tlb.json`). Cells use
the 104.7 setting (10–30 s warm-up, 30 runs or 60 s). A 1-worker cell runs on the "four" CPUs so C2
has cores of its own: report section 2 offers that or a longer warm-up, and a longer warm-up over
30 queries and 10 cells would not fit the session.

**Dry run (2026-11-12, laptop container, `--dry-run`, not gate evidence).** Every phase completed.
The base runner was the change's own runner without the region, and SF1 was skipped. The container
reports no TLB line, so the readings are null. Attribution at 50 runs per fork gave these
observations; they are noisy:
- shared-arena closes per execution: q03 20 → 1, q01 50 → 7, q08 77 → 8, q09 68 → 8 at 1 worker,
  and about 155–175 → 14–19 at 4 workers;
- unrecorded wall time at 1 worker: q03 157 → 56 µs, q08 1,085 → 443 µs, q09 737 → 489 µs, q01
  1,217 → 991 µs;
- at 4 workers: q01 3,114 → 1,143 µs, q08 3,222 → 640 µs, q09 2,731 → 597 µs.

These only show that the kit works and point in the direction of H1/H2. The gate decides.

Hypotheses, each labelled fact or noisy:

| ID | Hypothesis |
|---|---|
| H1 | arena closes per execution ≤ 1 + excluded owners (q03, q08, q09) |
| H2 | q03 ≥ 40 % faster, q08/q09 ≥ 30 % faster at 1 worker, more at 4 |
| H3 | no query slower beyond its spread |
| H4 | execution high-water mark at most +10 % (closed-but-unreleased high-water reported) |
| H5 | identical results and checksums |

**Kill criterion.** If H2 fails while H1 holds, the arena close was not the cost. The change then
records that, keeps only the metrics, and does not switch the default.

## Gate report (task 5.2, 2026-11-12/13)

**Instance and scope.** One `c7i.4xlarge`-class instance (`ec2-44-222-197-165`, 16 vCPUs = 8 cores x 2,
Xeon Platinum 8488C, KVM, kernel 7.0-aws, glibc 2.43), one session. The base tree is `30d5479`
(HEAD before the change). The change is the working tree with `--execution-region`. Raw results
are in `.agents-memory/124-8/aws/` (not committed).

- **Pass A** is the kit profile `gate-124-8` as designed, with the instance's default idle states.
- **Pass B** repeats the SF0.1, SF1, JMH and load cells with C1E and C6 disabled.

**Calibrations (pass A).** Calibration 1: JMH 4,966 ns (spread 0.3 %), native 326 ms (0.9 %). Closing
calibration: JMH 4,835 ns (-2.6 %), native 318 ms. The session was stable. Pass B ran without
calibrations: its `--only` run cannot calibrate. Its comparisons are interleaved base/region pairs
inside one cell, so they do not depend on drift between phases.

**Pass A results (default idle states).**

| Cell | Geomean region/base | Faster beyond spread | Slower beyond spread |
|---|---|---|---|
| SF0.1, 1 worker (4 CPUs) | 0.993 | 8 | 8 |
| SF0.1, 4 workers | 0.846 | 11 | 10 |
| SF0.1, 7 workers | 1.064 | 2 | 10 |
| SF1, 1 worker (4 CPUs) | 1.016 | 6 | 1 |
| SF1, 4 workers | 0.846 | 9 | 5 |

- JMH (`full`, 1 worker): q03 -39 %, q09 -63 %, q17 -8.5 %, q20 -4.4 %, but q01 +20 %, q08 +8.6 % and q26
  +24.5 %.
- JMH (`full`, 4 workers): q01 -61 %, q08 -71 %, q09 -60 %, q26 -62 %, q17 -15 %, q20 -15 %, q03 -4 %.
- Load (SF0.1, executions per second): 1 client 120 → 131, 4 clients 160 → 537, 16 clients 133 → 543.

**Diagnosis of the pass A regressions.**
- The attribution phase shows arena closes and handshake time per execution falling as designed, for
  example q08 at 1 worker: 78 → 9 closes and 307 → 118 µs of handshakes. With the fork on one CPU
  the region won everywhere (q03 223 → 75 µs, q08 1,353 → 668 µs). With four CPUs the root task's
  queue time rose from about 10 µs to 140–430 µs, and the join waits grew.
- CPU profiles of q26 at 1 worker show the same CPU time in both modes but more wall time in region
  mode, so the cost is waiting. Page faults were not higher with the region, and TLB shootdowns
  were equal.
- The guest exposes `intel_idle` C-states, including C6 with a 190 µs exit latency. With the region,
  executions are short and handshakes rare, so idle vCPUs reach C6 between the scheduler's handoffs.
  Every wake-up then pays that latency.
- Disabling C1E and C6 (q01/q03/q08/q26, 1 worker on four CPUs) turned region/base from 1.246 into
  0.439. Owner mode also gets faster without deep idle (q08 2.50 → 1.33 ms), so the baseline numbers
  carry the same environment effect.
- The pass A regressions are therefore deep-idle wake-up latency. The region exposes it by removing
  the handshakes; it is not a cost of the region's memory model.

**Pass B results (C1E and C6 disabled).**

| Cell | Geomean region/base | Faster beyond spread | Slower beyond spread |
|---|---|---|---|
| SF0.1, 1 worker (4 CPUs) | 0.521 | 29 | 0 |
| SF0.1, 4 workers | 0.329 | 29 | 0 |
| SF0.1, 7 workers | 0.234 | 30 | 0 |
| SF1, 1 worker (4 CPUs) | 0.635 | 28 | 0 |
| SF1, 4 workers | 0.419 | 28 | 0 |

- Load (SF0.1, executions per second): 1 client 160 → 405, 4 clients 178 → 594, 16 clients 146 → 577.
- JMH (`full`, 1 worker): q01 -30.5 %, q03 -75.2 %, q08 -66.2 %, q09 -62.5 %, q17 -8.8 %, q20 -1.1 %,
  q26 -32.1 %.
- JMH (`full`, 4 workers): q01 -65.5 %, q03 -74.7 %, q08 -78.0 %, q09 -72.6 %, q17 -21.2 %, q20 -23.9 %,
  q26 -66.2 %.

**Native context (same instance, kit phase `native-sf01`).**
- Native itself depends strongly on the idle states. With C1E and C6 disabled, native's SF0.1
  geomean is 0.384 of the default-idle time at 4 workers and 0.283 at 7 workers. At 1 worker on
  one CPU it is unchanged (1.067). Gaps to native measured with default idle states therefore
  compare two inflated numbers.
- Gap to native with shallow idle states, as the SF0.1 geomean of Ladybug4j over native:

  | Workers | Base tree | Change with the region |
  |---|---|---|
  | 1 | 8.4x | 4.4x |
  | 4 | 7.7x | 2.5x |
  | 7 | 9.9x | 2.3x |

  The kit runs native's 1-worker cell on one CPU and the gate's 1-worker cells on four.

**Hypotheses.**

| ID | Result | Label |
|---|---|---|
| H1 | Arena closes per execution are one plus the fallbacks: q03 20 → 1, q08 78 → 9, q09 76 → 8 at 1 worker; about 155–176 → 14–19 at 4 workers. | fact |
| H2 | Pass B at 1 worker: q03 -74 %, q08 -66 %, q09 -62 %; at 4 workers -72 %, -78 %, -72 %. Pass A holds at 4 workers and at 1 CPU, but not at 1 worker on four CPUs. | fact in pass B; noisy in pass A |
| H3 | Pass B: no query slower beyond its spread in any SF0.1 or SF1 cell. Pass A: 1–10 queries per cell slower, all explained by deep-idle wake-up latency. | fact in pass B; fails in pass A |
| H4 | Summed per cell, the EXECUTION pool high-water is +3 % to +10 %. Single queries reach 1.72x only where the base sits at the 1 MiB credit floor, under 1 MiB in absolute terms; q30 at 4 workers is +13 % (20.0 → 22.6 MiB). | fact in aggregate |
| H5 | Rows and checksums are identical in every cell of both passes. | fact |

**Kill criterion.** It does not apply: H1 holds, and H2 holds wherever deep-idle latency is removed
or several workers are busy. The arena close was the cost.

**Default.** Pass A as designed failed H3. The diagnosis says that failure comes from the environment's
idle states, which affect the baseline too, and pass B meets every hypothesis. The agent left the
decision to the maintainer, who accepted making the region the default for query execution
governors on 2026-11-13.

**Findings for follow-up (not part of this change).**
- The scheduler's park/unpark handoffs pay deep-idle wake-up latency on cloud guests. A short spin
  before parking, or keeping the root worker hot, would help both modes. This needs its own change.
- Remaining arena closes in region mode come from client-result export and from growth replacements
  of small buffers (UTF-8 data, selection scratch). A size limit on the growth exclusion would keep
  small replacements in the region; that changes the spec's "Region exclusions and cap".
- The gate kit should record cpuidle states and run short-query cells with deep states both enabled
  and disabled.

## Risks / Trade-offs

- **[Long analytic queries pin transient bytes]** → the cap, the size threshold and the growth
  exclusion, with fallback counters. The gate reports the closed-but-unreleased high-water mark.
- **[Different accounting while a query runs]** → bytes of closed members stay counted until the
  end. Tests that assert a mid-query drop are updated through the modified requirements.
- **[A use-after-close bug inside one execution reads stale bytes]** → this is no worse than the
  accepted owner-level case. `CHECKED_LEASE` still detects it, and the suites run in that mode.
- **[A failed execution close leaks a whole region]** → reported and accounted as a leak; never
  freed while a worker may still access it.
- **[The gain is smaller than modelled]** → change 104.6 found that part of the end-of-production
  cost is not handshakes. The AWS gate decides; the kill criterion is above.

## Maintainer decisions (2026-11-12)

- **104.5 D1 reopened.** The maintainer approved one shared arena per execution for execution
  governors, with the exclusions and cap of D5 ("this task is about changing the model, so change
  it").
- **AGENTS.md edited.** "Owners and leases" now states that a region member's physical release
  happens at execution end, after the execution arena closes.
- **Groups are one slice.** The maintainer asked for every required edit without a separate answer
  on groups, so the agent's recommendation stands: a buffer group stays one owner over one
  allocation. In an execution region, that allocation is one slice, and members are ranges of it.
  A group at or above the size threshold falls back to an owner arena like any other buffer.
- **Further stale requirements (task 4.2).** These are updated through MODIFIED deltas:
  `common/vector-memory` "Checked-lifetime mode" and "Grouped buffers under one owner", and
  `processor/pipeline-runtime` "Per-execution allocation of a prepared statement". The
  `project/baseline` spike requirement ("released only after their final lease closes") still holds
  and is not changed. Outside the specs, the edits are AGENTS.md, `architecture-map.md` rows
  `LBJ-common-memory-owner` and `LBJ-common-segment-lifetime-mode`, and the Javadoc of
  `SegmentLifetimeMode`, `MemoryOwner`, and `MemoryOwner.Member`.
