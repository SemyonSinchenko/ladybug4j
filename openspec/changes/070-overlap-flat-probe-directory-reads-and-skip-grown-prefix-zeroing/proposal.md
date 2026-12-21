# Proposal

Draft stub from change 043 (2026-12-17); the maintainer places it in the order table.

Depends on: 043-cut-one-row-batch-decode-and-view-costs; related to 053-batch-hash-probes-for-memory-parallelism.

## Why

Two items of 043's proposal were not implemented in 043, which delivered the covered-row view cache and the opt-in
`BatchFlatMatches` rule:

- Flat probe directory reads. 012's attribution (AWS c7i.4xlarge, C1E/C6 off, LSQB SF1, interpreted, 1 worker,
  one round, indicative) put `FlatKeyState.hasMatch` at 10.0 % of q8's self time, with the chain step after the
  first entry at 0.8 %: the directory slot read per probe tuple (a random access) is the likely cost. A flat probe
  reads one tuple at a time, so these misses do not overlap.
- Zeroing grown row-buffer slices. The same attribution put `unsafe_setmemory` at 5.8 % of q8 at 1 worker
  (`ExecutionRegion.allocate` from `RowBuffer.grow`). A grown buffer is zeroed when handed out and then its first
  `used` bytes are overwritten by the copy, so about half of that zeroing is redundant. Skipping it changes the
  memory spec's scenario that every region member reads as a fresh zeroed buffer (`common/memory`), so it needs a
  spec delta: a grown member whose prefix the caller copies into before publishing it.

Update from 053 (2026-12-20): 053 loads the chain heads of a whole flatten run in passes of independent loads before
the flat probe reads them (no read-ahead buffering needed: the flatten's saved run gives the positions), which covers
the first item: LSQB SF1 q5 0.90-0.91, q8 0.96-0.97 and q7 0.97-0.99 of the 052 tree at 1 and 8 workers (AWS c7i host
B, 4 rounds). The second item stays open.

## What Changes

- A grown region member zeroes only the bytes past the copied prefix; the spec delta states that the prefix is
  written before the member is visible to any reader.
- Gate: LSQB SF1 q8 and the LDBC regression set at 1, 4 and 8 workers against native and the tree before it, 4 rounds
  with a noise twin.

## Impact

`processor` (hash join probe, row buffers), `common` (execution region, scratch buffers).
