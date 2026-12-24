# Proposal

Draft stub from change 094 (2026-12-23); the maintainer places it in the order table.

Depends on: 094-keep-batch-weights-in-hash-join-builds (design D4), the default-on rules `WeightedRecursiveWalks` and
`TopKBoundaryFlatten`.

## Why

With `WeightedRecursiveWalks` on by default, a plain walk reaches a hash-join build as a batch of multiplicity above
one, and `HashTable.WorkerPartitions.append` stores each tuple once per walk (`copies` equal entries; 12.48 M tuples
for LDBC-shaped ic09 at SF1 per change 094's proposal). An async-profiler CPU profile of ic09 (AWS c7i host C, LDBC
SF1, git HEAD of 2026-12-23, interpreted, 1 worker, 20 s warm, one profiled run, indicative; median 626 ms) puts 58.6 %
of the samples inclusive in `WorkerPartitions.appendToPartition`, 37.9 % in `RowBuffer.append`, 18.2 % in
`HashTable.finalizeState` (17.8 % `buildChained`) and 11.2 % in the probe. Change 094 cut the per-entry costs
(validity append, chunk zeroing, chain loop shape) but not the number of entries.

094 did not build the weight, for this reason: storing a tuple once with an `INT64` weight is easy on the build
side (the `copies` loop in `WorkerPartitions.append`), but the probe has to give each match its weight back. A batch
carries one multiplicity (`ResultSet.multiplicity`), and an unflat probe output holds matches of many entries with
different weights, so the weight cannot ride as batch multiplicity unless the probe emits only runs of equal
weight. The alternative is to repeat each match `weight` times in the output. That keeps today's output rows and
removes only the build-side copies. Either way, every inner and left probe variant (flat key, unflat unique key,
list payload groups, the count rewrites over the build) has to read the weight. Semi, anti and mark probes ignore
it, since existence does not depend on copies.

## What Changes

- An upper bound first: ic09 with the build storing each walk tuple once (weight column) and the flat probe
  repeating each match `weight` times, against the 094 tree.
- If it pays: the weight column in the entry region, set only when the build's input can carry multiplicity above
  one, and read by every inner and left probe variant; generated-vs-scalar and repeated-vs-weighted differential
  tests (count, sum, top-k with ties, left join with nulls).
- Gate: LDBC-shaped ic03, ic05, ic06, ic09 at 1 and 4 workers against native and the 094 tree, noise cell, four
  forks.

## Impact

`processor` (hash table entry region, build append, every probe variant), `optimizer` (nothing if the weight is
set from the batch at run time).
