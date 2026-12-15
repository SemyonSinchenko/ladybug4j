# Proposal

Depends on: 007-close-popular-benchmark-gaps, 010-spike-valhalla-value-objects (layout findings),
011-spill-probes-and-recursive-state (the join entry must be spillable as Arrow IPC).

Status: draft stub from change 007 (maintainer decision 2026-12-15: close 007 on its gate and move the two
structural LSQB gaps here); placed on 2026-12-15 after 011 as a memory-model change.

## Why

After 007, LSQB q4 and q8 stay above twice native at every worker count, with plans equal to native's (hash
joins, the same extends). 007's first gate session (AWS c7i.4xlarge, C1E/C6 off, LSQB SF1, one fork per cell, so
indicative; 007's design records the 4-round gate) measured, Ladybug4j / native at 1 / 4 / 8 workers: q4 2.73 /
2.71 / 2.56, q8 2.09 / 2.17 / 2.05; q5 1.75 / 1.73 / 1.59 and q7 1.43 / 1.60 / 1.70 share the causes. Two causes
remain, both structural rather than a hot loop:

1. **Per-batch cost on one-row batches.** A flat probe emits one match per output batch and an extend from a flat
   bound node serves one parent per batch, as native does; every per-batch step is then a per-row step. q4 (one
   message, three extends) runs about ten million one-row extend batches in 265 ms at 1 worker, about 26 ns each
   end to end. Profile of 007's tree (async-profiler 1 ms, 1 worker, SF1): `SelectionEdits.tupleCount` 10.8 % (an
   operator row count for `PROFILE` and the morsel events, computed per batch over the output scope),
   `SelectionCursor.reset` 9.2 % (re-arming the bound cursor per bound batch), `ValueVector.checkedView` 5.7 % and
   `view` 2.3 % (window checks per call), `DataChunk.reset` 5.0 %, `PackedChildSlices.invariantViolation` 2.6 %;
   every accessor checks closure and reads the pool guard's volatile flag. Native q4: `tryScanCachedTuples` 20 %,
   `setNodeIDVectorToFlat` 11 %, CSR header lookups 15 %: its per-tuple path carries no bookkeeping.
2. **Probe chain layout.** A chained join entry spreads over separate arrays (hash, next link, key table ID, key
   offset; payloads elsewhere), so a chain step costs up to four independent cache misses where native's
   `compareEntry` reads one row. 007 removed the table-ID and hash loads for single-table keys; q8's mark join
   (`keysEqual` 14.9 % at 4 workers before that) and q2/q5 (`FlatKeyState.next/keysEqual` 10-22 %) remain
   miss-bound. The unflat probe already overlaps misses across positions; the flat probe walks one chain at a time.

## What Changes

- Measure, then cut, the per-batch path of flat tuples: row counts and invariant checks per morsel or at batch
  formation instead of per batch and per call; one bound-cursor and view preparation per bound batch, not per
  served parent; a flat-tuple fast path through extend, probe and projection that keeps factorization.
- Evaluate a row layout for join entries (hash, next link and keys together, payloads beside), against the
  current struct-of-arrays layout, with JMH per chain length and LSQB end to end; and batch the flat probe's
  chain walks across consecutive flat tuples so misses overlap (013 C47 is the general form).
- Gate: LSQB SF1 at 1, 4 and 8 workers against native and the 007 tree in one session (4 rounds, noise twin);
  q4 and q8 below 2.0 of native, no LDBC regression-set query worse by more than the noise band.

## Non-goals

Plan changes (013), decode (009), per-execution setup (008).

## Capabilities

### Modified Capabilities
- `processor/pipeline-runtime`, `processor/hash-table`, `processor/id-hash-join` as the design needs.

## Impact

`processor`, `common` (vectors, selections), `benchmark`.
