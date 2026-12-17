# Proposal

Depends on: 012-cut-flat-tuple-overhead-and-probe-layout; related to 037-fuse-filter-then-lazy-decode (decode).

Status: draft stub from change 012 (2026-12-16); the maintainer places it in the order table.

## Why

012 closed with LSQB q4 still above twice native: its per-batch cuts (single-parent descriptors, interrupt reads,
worker-local copy counts) and chain link rows were neutral to small on q4, because q4's time is CSR decode and
the fixed cost of one-row batches, not chain walks. `attribution-012` (AWS c7i.4xlarge, C1E/C6 off, LSQB SF1,
interpreted, one round, indicative; async-profiler CPU, 1 worker, the tree after 011): q4 225 ms against native
86 ms (2.60; 2.53 at 4 workers). Self time, share of engine samples:

- CSR header and neighbour decode about 40 %: `IntegerBitpacking.decodeValues` 8.2, `RelTableScanState.next` 6.9,
  `expand` 5.1, `decodeDenseHeaders` 3.7, `singleHeader` 2.8, `expandRun` 2.5, `Column$Segment.decodeValues` 2.3.
- Validated views per one-row batch: `ValueVector.checkedView` 4.2 and `view` 1.7 (q4), `requireCovered` 4.6 (q8,
  1 worker) and 6.2 (q8, 4 workers); segment bounds checks 3.0 (q4) and 6.5 (q8).
- Zeroing grown row-buffer region slices: `unsafe_setmemory` 5.8 % of q8 at 1 worker (`ExecutionRegion.allocate`
  from `RowBuffer.grow`).
- A flat probe emits one match per output batch; a probe tuple with many matches pays the per-batch path per match.
- q8's flat probe: `FlatKeyState.hasMatch` 10.0 % self time while the chain step after the first entry is 0.8 %;
  the remaining cost is likely the directory slot read per probe tuple (a random access) and the per-tuple path, not isolated yet. 012 built link rows
  (next link and chain key in one 16-byte row) and measured them neutral on LSQB (`smoke-012c`), so it reverted them.
- Long chains elsewhere: 005's LDBC-shaped SF1 profiles (tree 7e4c7998, 1 worker; native plans for the counts) put
  the flat probe at 70.7 % of ic09's samples, about 760 ns per match against native's 110 ns over 10.46M matches, with
  at least 6.1 entries per key, and ic05's chains at about 97 entries per key. The link rows of 012 (perhaps with the
  payload beside them) were never measured on these shapes.

## What Changes

- Decode only the CSR headers and neighbour runs a one-position bound batch needs, word at a time (009's decoders),
  without re-validating the column segment per batch.
- Validate a vector's storage once per capacity change rather than per view: a cached covered row count that a view
  of fewer rows skips, kept exact across grow, reset and close.
- Grow row-buffer region slices without zeroing bytes a producer always writes before it publishes them.
- Emit several matches of one flat probe tuple per output batch where the consumer accepts an unflat payload group.
- Hide the directory read of flat probes: look up the slots of several consecutive probe tuples ahead (read-ahead
  of the probe input with its other chunks buffered, or prefetch), so the chain walks of a batch overlap.
- Gate: LSQB SF1 at 1, 4 and 8 workers against native and the 012 tree, 4 rounds with a noise twin; q4 below 2.0
  of native; no LDBC regression-set query worse than the noise band.

## Impact

`storage` (CSR scan), `common` (vectors), `processor` (row buffers, hash join probe).
