# Proposal

Depends on: 135-21-spike-fused-decode-in-extend (archived: the L1 and L2 prototypes, their numbers and
the AML cells a09/a10); 135-16-investigate-extend-kernel-binding-cost (archived: the kept extend
predicate kernel); 135-25-decide-night-spike-findings (design D3); 151-measure-temporal-thesis-gate.
Added by the maintainer on 2026-11-23 from change 135.25. **For discussion:** the maintainer discusses
this change before it runs, and may drop it.

## Why

Change 135.21 found no win for decode fused into extend predicates (L1 / eager 0.983-1.075, L2 / eager
1.008-1.294). Its benchmark did not cover the cases where fusion could pay. Data size alone does not
change the per-window economics (windows of at most 2,048 rows stay cache-resident), so temporal large
repeating medium's ratios is no evidence. Not measured: very low selectivity with several
predicate-only columns, wide or expensive codecs (ALP was not fused; dictionary strings and wide
decimals were absent), and a fair L2: the prototype unpacked one value at a time and repeated the
unpack when two stages read one column. Before any fusion is rebuilt, the decode share of extend time
answers whether the ceiling is worth it.

## What Changes

- **A measurement spike, no production code:** profile the extend of AML-shaped queries and report the
  share of extend time spent decoding predicate-only columns (decode, scratch writes, column copy)
  against predicate evaluation and the rest.
- **Grid:** selectivity {0.1, 1, 10, 50} % x predicate-only columns {1, 3, 6} x codec {narrow
  bit-packed, wide bit-packed, ALP, dictionary string}; one AML-shaped query per cell, added to the
  temporal workload with generated data that forces each codec (verified by the column's page codec
  facts) and checksums.
- **Method:** AWS gate machine, one worker pinned, C1E/C6 disabled, eager with the change 135.16
  kernel; async-profiler CPU attribution over the measured window, cross-checked with decode counters;
  at least two runs per cell.
- **Rule:** if decode is under about 20 % of the extend in the realistic cells, fusion is closed with
  this evidence; otherwise the spike's design proposes a change that rebuilds L2 with word-at-a-time
  unpack of whole runs, one unpack per column shared across stages, for the codecs where the share is
  high.

## Non-goals

- Implementing fusion.
- New codecs or decode paths.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `benchmark/temporal-workload`: the new AML-shaped grid cells.

## Impact

The temporal workload and its data generator, the remote kit; no engine module.
