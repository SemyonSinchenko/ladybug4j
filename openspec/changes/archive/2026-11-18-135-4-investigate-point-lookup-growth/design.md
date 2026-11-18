# Design

## Context

Change 135, session report item 3; recordings `hyp-q03scale` (steady state, q03 and q09 at SF0.1
and SF1) and the per-query diagnostic forks.

## Decisions

### D1. Count before changing

An execution-scoped counter of shared-arena creations and closes by owner kind, read by a test and
by the benchmark runner's existing memory facts (`arenaClosesPerExecution` is already reported per
fork). First output: the counts for q03, q09, q21, q29 at SF0.1 and SF1, and the call sites that
create the data-dependent ones.

**Result (2026-11-18).** The counters D1 asks for already exist: `MemoryMetrics.arenasClosed` per
execution (`arenaClosesPerExecution`) and the region fallbacks by reason
(`region.fallbacksPerExecution`). In the default `EXECUTION_REGION` mode every close beyond the
region's own arena is an owner arena of a fallback, so the fallback reasons are the owner-kind
split; lease arenas exist only in `CHECKED_LEASE` mode. Counts from the benchmark runner on AWS host
A (1 worker, interpreted), with the call sites from a temporary stack probe on
`MemoryOwner.allocate`'s fallback branch (not committed):

| Query | Rows SF0.1 / SF1 | Closes SF0.1 | Closes SF1 | Fallbacks (all `GROWTH`) at SF1 |
|---|---|---|---|---|
| q03 | 0 / 1 | 1 | 7 | 3 `Column.copyStrings`, 3 `QueryPrimaryKeyLookup.copy` |
| q09 | 0 / 1 | 5 | 8 | 3 `Column.copyStrings`, 2 `TableColumnGather.writeStrings`, 2 literal fills |
| q21 | 1 / 1 | 3 | 6 | 2 `Column.copyStrings`, 2 literal fills, 1 selection scratch |
| q29 | 1 / 1 | 5 | 10 | 3 `Column.copyStrings`, 4 literal fills, 2 selection scratches |

Findings:

1. Every data-dependent close is a `GROWTH` fallback. There are no `SIZE`, `CAP` or `LIMIT`
   fallbacks at either scale.
2. Almost every `GROWTH` fallback is the *first* allocation of a buffer that starts empty. A UTF-8
   vector's data region is allocated with 0 bytes, and the first `appendUtf8` or `reserveUtf8`
   goes through `ensureDataCapacity`, which calls `MemoryOwner.allocateGrown`. That path is the
   same for:
   - string column decode: `Column.copyStrings`;
   - the primary-key lookup's output copy: `QueryPrimaryKeyLookup.copy`;
   - the hash-join payload gather: `TableColumnGather.writeStrings`;
   - every string literal the evaluator materializes: `LiteralExpressionEvaluator.fill`.

   None of these allocations replaces a buffer, so none can pin replaced bytes, and pinning
   replaced bytes is the only reason for the `GROWTH` fallback (`RegionFallback.GROWTH`). The rest
   are spare selection scratches (`SelectionVector.scratchBuffer` via
   `DataChunkState.spareScratchBuffer`). They are real growths, but each replaces a buffer far
   smaller than one region chunk.
3. The quantity that drives the count is not pages, segments or rows read. It is the number of
   string vectors and selection scratches that receive any data in the execution, which is bounded
   by the plan. It grows from SF0.1 to SF1 because the fixed parameters match nothing at SF0.1 and
   one entity at SF1:
   - q03 and q09 return 0 rows at SF0.1 and 1 row at SF1;
   - in q21 and q29 the person filter passes rows to the expand only at SF1.

   The two scales therefore run different work. In particular, q03's SF0.1 time (55 us) is a miss of
   the post lookup, and native's 14 us at SF0.1 is the same miss, so the 1.36 native ratio in D3
   compares a miss with a hit too.
4. Each such fallback costs one `Arena.ofShared()` close, which is a handshake with every JVM thread.
   For q03 at SF1 that is six handshakes for one returned row. The handshakes happen at export
   release or scope close, which matches change 135's profile (`CloseScopedMemoryClosure` on the VM
   thread).

### D2. Fix shape

Chosen by the maintainer on 2026-11-18 (option 1 of three). Constraint: every native buffer keeps
exactly one owner and its leases (AGENTS.md "Memory and ownership contract"); no segment outlives
its lease; a member of an execution region keeps the region's release rules.

- **Fix.** A grown buffer uses an owner arena (`RegionFallback.GROWTH`) only from the region's
  growth threshold on, which is half a region chunk (128 KiB by default,
  `ExecutionRegion.growthThresholdBytes`). Below it, the replacement is an ordinary region member.
  The first allocation of an empty UTF-8 data region is no growth at all: `ValueVector.ensureDataCapacity`
  allocates it like any first allocation.
- **Bytes pinned.** A geometric chain of growths below the threshold pins less than the threshold
  per growing buffer until the execution ends, and the existing cap
  (`RegionFallback.CAP`, `max(64 MiB, limit / 4)`) bounds the sum over all buffers.
- **Rejected options.**
  - Option 2, "only growth from an empty buffer is no growth", leaves the selection-scratch closes
    of q21 and q29.
  - Option 3, "give UTF-8 data an initial size", costs memory on every string vector and still
    sends large strings to an owner arena.
- **Counters.** No new counters. The existing ones (`arenaClosesPerExecution` and
  `region.fallbacksPerExecution` by reason) already split the closes by kind in the default mode.
- **Ownership tests.**
  - `GroupedVectorBuffersTest.deniedSmallGrowthInARegionLeavesTheOldDataUsable`: a small growth in a
    region whose next chunk is over the limit fails, leaves the old data readable, and releases
    everything at execution end.
  - `theFirstUtf8BytesOfAnEmptyDataRegionAreNoGrowth`.
  - `ExecutionRegionTest.grownBuffersBelowTheGrowthThresholdAreRegionMembers`: close order, with
    closed members reserved until the region closes.
  - Cancellation of region members is unchanged and stays covered by "Cancellation releases the
    region" and `QueryCancellationHarnessTest`.
- **Changed test.** `DataChunkPoolReuseStressTest.oversizedBatchesDiscardWithoutRaisingTheRetainedFootprint`
  compared region bytes per batch. Those bytes are reserved per chunk, so they could see the
  oversized slot only while its growth took an owner arena. In region mode the test now checks
  that the discarded storage was closed (closed-but-unreleased bytes) instead.
- **Invariant test.** `PointLookupArenaClosesTest` runs the same lookup shape, with string outputs
  and with or without one hop, over benchmark-small (250 Person) and mid-scale (300 000 Person).
  Both close exactly one arena. Equality alone would not catch the defect, because the closes
  follow the plan, so they were equal (two) at both scales before the fix. Removing the fix fails
  the test.
- **Spec delta.**
  - It modifies "Region exclusions and cap" to add the growth threshold and the empty-buffer rule.
  - The proposal's "Export release" scenario is dropped. Result batches are held under the
    result's `CLIENT_RESULTS` governor, never under the execution's, so their buffers are never
    region members. Each of them has an owner arena of its own, closed at release, and their
    number follows the result's columns and batches, not the pages the query read. They are not
    in the execution's arena count, and no committed counter isolates them per release, so the
    scenario had no test it could stand on. The change does not touch that path.

### D3. Gate

Amended by the maintainer on 2026-11-18, because the fixed parameters miss at SF0.1 (D1). The gate
runs on the same AWS host, HEAD against the change:

- q03, q09, q21 and q29 at SF0.1 and SF1, 1 worker, long warm-up.
- `q03h`: the q03 shape with SF0.1 post 32484, which hits (1 row).
- Native at both scales on the same host.
- LDBC SF0.1 and SF1 at 1 and 4 workers, to check for regressions.

The change is accepted when:
- q03 at SF1 against native at SF1 improves;
- arena closes per execution stay plan-bounded (1 for q03 at SF1);
- the hit-to-hit scale ratio (q03 at SF1 over `q03h` at SF0.1) is reported next to native's, or
  the maintainer accepts the measured remainder.

**Result (2026-11-18).** AWS c7i.4xlarge, same session, HEAD (`base`) against the change (`fix`).
Ratios are fix/base medians unless noted; checksums are equal in every cell.

Point lookups on host A, 1 worker, 60-90 s warm-up, two orders:

| Query | SF1 fix/base | SF1 closes | SF0.1 fix/base | Native SF0.1 / SF1 (us) | Fix x native SF1 (base) |
|---|---|---|---|---|---|
| q03 | 0.85, 0.78 | 7 -> 1 | 1.02, 0.99 (miss) | 14.3 / 19.7 | 13.7 (16.1-17.4) |
| q09 | 0.77, 0.74 | 8 -> 1 | 0.78, 0.78 | 55.4 / 73.2 | 4.6 (5.9-6.3) |
| q21 | 0.98, 0.95 | 6 -> 1 | 0.89, 0.89 | 51.2 / 73.9 | 2.7 (2.8) |
| q29 | 0.87, 0.86 | 10 -> 1 | 0.80, 0.81 | 58.8 / 110.0 | 2.6 (3.1) |
| q03h | - | - | 0.83, 1.05 (7 -> 1) | 20.0 / - | - |

Comparing hit with hit, native's q03 SF1 / `q03h` SF0.1 ratio is 0.99, and the change's is
0.98-1.25 (base 1.22-1.32). So what remains is not growth with scale: it is the fixed cost of
returning one row. A miss takes 54 us and a hit 216-274 us, against native's 14 and 20 us. That
cost goes to change 135.5. The candidate is the `CLIENT_RESULTS` owners: each has an owner arena of
its own and closes it at release.

LDBC regression set, `--warmup-min 10s`:

| Cell | Geomean fix/base (medians) | Minimums |
|---|---|---|
| SF0.1, 4 workers (host C) | 0.769 | 0.763 |
| SF1, 4 workers (host B) | 0.772 | 0.768 |
| SF0.1, 1 worker (host C) | 1.051 | 1.008 |
| SF1, 1 worker (host B) | 1.004 | 1.025 |

The 1-worker cells pin JIT, GC and the query to one CPU with a short warm-up, and both trees were
bimodal there. For example, base ran q15 at 4.9 ms on 1 worker and at 0.78 ms on 4. Their outliers
were re-run with a 60-90 s warm-up, 2 forks, in both orders:

- **SF0.1, host A** (q01, q02, q04, q10, q17, q08, q25): geomeans 0.816 and 0.798, minimums 0.794
  and 0.779. q04 went from 1.72 to 0.71 and q17 from 2.20 to 0.93.
- **SF1, host B** (q19, q07, q02, q10, q15, q09): geomeans 0.950 and 0.986, minimums 0.909 and
  0.913.
  - q19 is bimodal per fork in both trees (about 9 or 12 ms), which is JIT, not the change.
  - q07 stays about 5 % slower on medians in both orders (521-566 against 512-523 us), with
    minimums 3-4 % better. It is 0.80 at 4 workers. This 1-worker remainder is recorded, not
    chased.

Arena closes per execution fall to 1 for every LDBC query except q11 (17 -> 2) and q30 (47-51 ->
21). The gate is accepted: q03 at SF1 improves against native (16.1-17.4x -> 13.7x), closes are
plan-bounded (1), and the hit-to-hit ratio is reported above. Data:
`.agents-memory/135-4/aws/{A,A-recheck,B,B-recheck,C}`.
