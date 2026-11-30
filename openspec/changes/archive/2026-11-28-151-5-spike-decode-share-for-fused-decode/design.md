# Design

## Context

Change 135.21 found no win for decode fused into extend predicates. Change 135.25 D3 asked first
for the ceiling: the share of extend time spent decoding predicate-only columns, over a grid of
selectivity × predicate-only columns × codec, with the rule that under about 20 % fusion is
closed.

The maintainer listed this change for the night of 2026-11-27, which answers task 0.1 (run it).
Nothing new was run. Change 150.0
already profiled (Q12) the AML, window and sparse queries of the temporal workload on the gate
machine with the method this proposal fixes:
- AWS c7i.4xlarge, one worker pinned, C1E/C6 disabled;
- eager with the change 135.16 kernel, and interpreted;
- async-profiler CPU samples over the measured window.

This change reads the extend split from those collapsed stacks instead of running the full grid.

## Decisions

### D1. Truncation

| Proposal axis | Covered by 150.0 Q12 | Not covered |
|---|---|---|
| selectivity | 0.01 % (a13), 0.1 % (a12, a14), 1 % (a01, a11), window and CASE cells (a07, a08, a15), AML scores (a09, a10) | 10 % and 50 % |
| predicate-only columns | 1 (a11–a13), 2–3 (a07, a08, a15), scores (a09, a10) | 6 |
| codec | integer bit-packing (57–74 % of the predicate decode), uncompressed (20–37 %, a08 65 %), boolean bit-packing (5–7 %) | wide bit-packing apart from narrow, ALP, dictionary strings |

No generated data forces a codec, so the codec axis is what the temporal data happens to use. The
cross-check against decode counters was not run.

### D2. Attribution

The attribution classifies each measured-window sample whose stack holds
the extend (`ScanRelTable$LocalState.next`):
- **predicate decode:** a storage decode frame (`Column`, `Codecs`, `BlockUnpack`) below
  `RelTableScanState.applyRowFilter`, which decodes the columns the extend's owned predicates read
  before it evaluates them;
- **predicate evaluation:** the scan-predicate filter frames (`ScanPredicateFilter`,
  `GeneratedScanPredicate`);
- **other decode:** the projected columns decoded after the filter;
- **rest:** CSR walk, windows, selection.

A predicate column that the query also projects is decoded once, under the filter, so it counts as
predicate decode. Nothing here separates predicate-only columns from projected ones.

## Results

Share of extend time; eager (interpreted in parentheses).

| Query | Extend / measured | Predicate decode | Predicate evaluation | Other decode |
|---|---|---|---|---|
| a01 window 1 % | 83 % | **38.9 %** (37.0) | 9.2 % (14.2) | 19.7 % |
| a07 window decimal fee | 82 % | **38.4 %** (36.0) | 9.9 % (15.8) | 19.6 % |
| a08 window CASE score | 90 % | **57.7 %** (44.1) | 11.6 % (31.4) | 18.2 % |
| a15 AML fee rate 7 d | 92 % | **39.5 %** (34.3) | 15.9 % (26.3) | 13.9 % |
| a11 sparse 1 % | 90 % | 18.4 % (16.4) | 25.3 % (30.9) | 18.9 % |
| a12 sparse 0.1 % | 97 % | 18.8 % (18.1) | 24.2 % (30.9) | 20.2 % |
| a13 sparse 0.01 % | 98 % | 20.5 % (18.8) | 24.7 % (31.3) | 18.7 % |
| a14 sparse two hop 0.1 % | 98 % | 20.1 % (20.3) | 23.4 % (30.0) | 20.5 % |
| a09 AML decimal score | 53 % | 7.5 % (6.8) | 56.1 % (56.4) | 8.9 % |
| a10 AML CASE score | 73 % | 16.6 % (4.1) | 57.5 % (89.2) | 8.2 % |

## Outcome (the 20 % rule)

Fusion is **not closed**. Predicate decode is 38–58 % of the extend on the window and CASE-score
queries, all of which are realistic AML shapes. It is about 20 % on the very sparse filters, where
the predicate evaluation itself is the larger share, and under 20 % on the decimal and CASE AML
scores, which are evaluation-bound.

The ceiling sits in integer bit-packing, 57–74 % of the predicate decode. The proposal's follow-up
therefore applies, as a draft for the maintainer: rebuild L2 with word-at-a-time unpack of whole
bit-packed runs, one unpack per column shared across stages, for integer bit-packing first. Before
building, the follow-up runs the uncovered cells (10–50 % selectivity, six columns, ALP, dictionary
strings).

## Not done

- No AML grid cells or generated codec-forcing data were added to the temporal workload, so the
  `benchmark/temporal-workload` delta of the proposal is not made.
- The counter cross-check and the second run per cell were not done; each cell is one 150.0
  profile.
