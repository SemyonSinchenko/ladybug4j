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

## Experiment and gate

**Phase 1: microbenchmarks.** JMH `smoke` with `-prof gc`, focused cases; laptop for proportions,
AWS for numbers.
- Shared-arena close cost against live and parked JVM threads (1, 5, 17).
- N = 20/80 owners against one region with N slices plus one close.
- Allocation cost per buffer: owner (ArrowBuf, ledger, segment, lease) against a region slice.
- A sum loop over 2,048 LE longs from a region slice and from an owner segment, which must be equal.

**Phase 2: prototype behind the mode.**
- Run the full ownership, race, leak, pool, cancellation and allocation-budget suites in `OWNER`,
  `CHECKED_LEASE` and `EXECUTION_REGION`.
- Run LDBC SF0.1 compatibility and the typed `tiny` cross-check under `EXECUTION_REGION`.
- Read the handshake log for q01, q03, q08 and q09.

**Phase 3: AWS gate.** One instance, one session, HEAD against the change interleaved per cell:
- LDBC SF0.1 and SF1 at 1/4/7 workers;
- `LdbcExecutionBenchmark` at the `full` preset;
- the change 104.6 attribution phase;
- the SF0.1 load cells;
- warm-up long enough for C2 to settle on one CPU (report section 2).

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

## Open questions for the maintainer

- Approve reopening 104.5 D1 (one arena per scope) with the exclusions and cap of D5.
- Approve the AGENTS.md "Owners and leases" edit: physical release of a region member happens at
  execution end.
