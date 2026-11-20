# Design

## Context

Change 135.11's gate measured the blocking operators on typed `medium` at one worker against native
(interpreted, AWS `c7i.4xlarge`, 2026-11-19):

| shape | geomean | worst queries |
|---|---|---|
| top-k | 2.87 | `d` 6.85, `dt` 5.59, `dec18` 4.50, `i64` 4.00, `i32` 3.05, `u8` 3.04 |
| grouping | 1.32 | `d` 1.78, `ts` 1.77, `dt` 1.63, `u8` 1.55 |
| simple aggregation | 1.13 | `u8` 2.42, `dt` 2.18, `ts` 1.88 |
| distinct | 0.57 | `u8` 1.33; every other column below 1 |

## D1. Analysis

Self time in the measured window of the 135.11 gate's async-profiler CPU recordings (host C, typed
`medium`, interpreted, one worker), per operation:

- **Top-k (`d-topk`, `MATCH (n:T) RETURN n.d ORDER BY n.d LIMIT 10`):** `OrderBySink.consume`
  85 % inclusive. It encodes every row's key record (`OrderKeys.encode` 47 %, of which the
  `normalizeDouble` frame 25 %) and only then compares each record with the heap's boundary record
  (`filter` 33 %: `compareUnstored`, `mismatch`, byte loads). After the first reduction almost every
  row orders after the boundary, so nearly all of that work is thrown away. Native's top-k compares
  the raw value with the boundary value first and encodes only the rows that pass. Per row, then,
  Ladybug4j does the encode (null byte, normalization, big-endian stores into the record), a
  `mismatch` over the key bytes and a byte compare, where native does one value comparison.
- **Grouping (`d-group`, `RETURN n.bucket, min(n.d), max(n.d) ORDER BY n.bucket`):** the grouped
  `MIN`/`MAX` update (`AggregateFunction.offerEach`) is 40-45 %: per value the seen bit
  (`AggregateFunction.bit` 12 %), the per-entry slot, base and capacity lookups
  (`AggregateEntries.column` 6 %), and the segment liveness and bounds checks of the per-entry
  region (`checkValidStateRaw` 7 %, `checkBounds` 7 %), around the comparison (`offerDouble` 10 %).
  Change 135.11 removed these checks only from the one-entry path (`offerAll`). The hash table
  (`locateAll`, `findOrAppend`, `wordsEqual`) is 17 %.
- **Simple aggregation (`u8-agg`, `dt-agg`):** after change 135.11 the update loop itself is short;
  `SelectionCursor.next` is 20-22 %: the aggregate worker fills the argument's position array
  through the cursor, one call and a form switch per row, even for an `ALL` selection.
- **Distinct (`u8-distinct`):** the hash table's insert-or-find (`findOrAppend` 23 %, key word loads
  27 %, `wordsEqual` 10 %); it is the only distinct query above native (1.33).
- **Hash-join probe:** change 135.10's LDBC profiles found the probe loops in no top frame of any
  query above 1.5x native (its design, "Profiles"); q19's payload gather was change 135.11's.

## D2. Changes

- **Positions per form.** `SelectionCursor.fillPositions` writes a selection's positions into an
  array with one counted loop per form (an `ALL` ramp, one bulk copy for `INDEXED`, a word loop
  for `BITMASK`). The aggregate worker's three position fills and the order-by sink's two use it.
- **Top-k boundary pre-filter.** When the run has a boundary and the first order key is an 8-, 4-,
  2- or 1-byte key of the sink's row chunk, `OrderBySink` first compacts the batch's row positions
  to the rows whose first key orders at or before the boundary's
  (`FixedWidthValues.keepOrderKeysAtMost` through `OrderKeys.keepFirstKeysAtMost`), and only then
  encodes and filters as before. The pre-filter normalizes each value with the same
  `OrderKeyDefinitions` function as the encoder and compares it, behind the null byte, with the
  boundary record's key bytes read as one unsigned word. So a dropped row is one the record filter
  would have rejected (it orders strictly after the boundary on the leading key), and a tie stays
  for the record filter, which also decides the later keys and long strings. Boolean, 128-bit and
  string leading keys keep the encode-then-filter path. Rows the pre-filter drops count as
  `TOP_K_BOUNDARY_REJECTED`.
- **Grouped `MIN`/`MAX` per state area.** `offerEach` over the fixed-width types groups the batch's
  entries by state area once (`AggregateEntries.groupByArea`, a stable counting pass into reused
  scratch, cached until an entry or slot changes, so the aggregates of one batch share it). It then
  runs, per area, a loop with the area's segment and column starts in locals and the argument's
  segments copied once, so the per-row work is the seen-bit test, one value load and compare, and
  the stores. An entry's rows keep their order, so the floating NaN rule, which is not transitive,
  gives the same state as single offers. Each value type is its own small method, as for the
  order-key encoders (change 132.2): one method with all ten loops (2,500 bytecodes) made `ts-group`
  2.4x slower in a local run, while the split version did not.
- **Branch-free floating order-key normalization.** The first gate (below) left `d-topk` at
  4.15x native, with 44 % of its time in `OrderKeyDefinitions.normalizeDouble` inside the
  pre-filter and an IPC of 1.40: the `value < 0` branch mispredicts on random signs. The definition
  now computes the same bits without a branch (the sign bit, a nonzero magnitude and not a NaN, as
  masks), for `DOUBLE` and `FLOAT`. It is the single definition the encoder and the pre-filter
  share; `FloatingOrderKeyNormalizationTest` checks it against the branching rule over the special
  values and 400,000 random bit patterns in both directions, and the encoder's pinned-byte and
  native-order tests run unchanged. `KernelDescriptorsTest` pins the new kernel-body fingerprint;
  the semantics did not change, so no kernel version moves.
- **Not changed:**
  - the hash table's locate and compare for grouping and distinct: 17 % of `d-group` and the
    `u8-distinct` cost, with every other distinct query below native; change 135.3 already cut its
    instructions per row;
  - the hash-join probe (D1).

## D3. Evidence

- `OrderKeysPrefilterTest`: for every fixed-width form, signedness, floating flag and direction,
  with nulls, ties, NaN of both signs, signed zeros and extremes, over a sliced view and gapped
  positions, the pre-filter keeps exactly the rows whose encoded first key is at most the boundary's,
  in order. Two mutations (a strict tie compare; a wrong null byte) fail it.
- `AggregateFunctionTest.groupedOffersOverSeveralStateAreasLeaveTheStateOfRowByRowOffers`: three
  areas, repeated groups, the ten fixed-width types with and without NaN, `MIN` and `MAX`, three
  batches of one size over slots defined once, against the one-entry loop of `updateAll`. A
  flipped comparison and a grouping that is not invalidated on re-pointing each fail it.
- `SelectionCursorTest`: `fillPositions` equals the cursor for every form and shape and writes
  nothing past the count.
- Allocation budgets: `AggregateAllocationTest` gains a `DOUBLE` `MIN`/`MAX` shape over 1,000 groups;
  `OrderByAllocationTest`'s top-k case gains a descending `DOUBLE` key. The existing order-by,
  top-k and aggregate tests (ties across reductions, null boundaries, negative zero after the first
  reduction, worker sweeps) run unchanged.
- `HotLoopJitGuard`/`HotLoopJitTest`: two profiles (a single-table grouped `MIN`/`MAX` over an
  `INT64` and a descending `INT64` top-k) and four watched methods
  (`offerInt64sInArea`, `groupByArea`, `keepLongKeysAtMost`, `fillPositions`); the first two loops
  must reach C2 within the 16 KB bound.

## Results

AWS `c7i.4xlarge` x 3, the change 135.10 kit (`rebaseline.py`), steady-state windows, interpreted
against native, one worker, 2026-11-20 00:49-04:26Z. The comparison is with the change 135.11 gate
of 2026-11-19 (same hosts and kit, another session; drift between sessions has reached about
9 %).

**Typed `medium` (62 queries; host C, run 2 with every change of D2).** Ratio to native, geomean per
shape (run 1 lacked the branch-free normalization):

| shape | 135.11 | run 1 | run 2 |
|---|---|---|---|
| top-k | 2.73 | 1.50 | **1.34** |
| aggregation | 1.13 | 1.00 | 1.01 |
| grouping | 1.23 | 1.21 | 1.20 |
| distinct | 0.58 | 0.54 | 0.58 |
| scan / filter-10 / expr / extend | 1.47 / 2.08 / 1.73 / 0.63 | 1.37 / 2.26 / 1.84 / 0.60 | 1.34 / 2.20 / 1.81 / 0.61 |
| all 62 | 1.37 | - | **1.21** |

Per query (135.11 -> run 2): `d-topk` 6.85 -> 1.70, `dt-topk` 5.59 -> 1.74, `dec18-topk` 4.50 ->
1.56, `i64-topk` 4.00 -> 1.47, `i32-topk` 3.05 -> 1.62, `u8-topk` 3.04 -> 1.64, `ts-topk` 2.81 ->
1.44; `d-group` 1.78 -> 1.32; `u8-agg` 2.42 -> 2.26, `dt-agg` 2.18 -> 1.94; `u8-distinct` 1.33 ->
1.01. The string top-k, grouping and distinct queries and `dt-group` (1.63 -> 1.74), `u8-group`
and `ts-group` stay within drift: their remaining time is the hash table (D2, not changed).

**Typed `large` (the 33 operator queries; host B, every change of D2).** Top-k 1.34, aggregation
1.00, grouping 1.22, distinct 0.64, each within a few percent of `medium` per query: at five times
the rows the ratios hold, so what remains is per-row work, not a constant (no earlier `large`
cell exists for a before/after).

**LDBC (hosts A and B, without the branch-free normalization, which no LDBC query uses as a top-k
key).** SF0.1 1.47 / 0.71 (one / four workers; 135.11 1.44 / 0.72); SF1 1.64 / 1.05 (1.62 / 1.04).
Neutral: every query within the session drift (largest move q08 at four workers, +13 %).

**Instructions per input row** (`instructions.py`, host A, typed `medium`, one worker, CPU 2; HEAD
573f116b against this change; `d-topk` re-measured with the branch-free normalization):

| query | native | HEAD | change | IPC HEAD / change |
|---|---|---|---|---|
| `d-topk` | 16.3 | 182.0 | 48.9 | 3.42 / 4.17 |
| `dt-topk` | 24.4 | 122.1 | 53.3 | 5.36 / 4.98 |
| `i64-topk` | 34.0 | 205.6 | 59.6 | 5.80 / 5.12 |
| `i32-topk` | 27.1 | 119.9 | 53.6 | 5.46 / 5.04 |
| `u8-agg` | 24.2 | 79.2 | 59.9 | 5.20 / 4.73 |
| `dt-agg` | 31.5 | 93.1 | 77.7 | 5.20 / 4.71 |
| `d-group` | 260.9 | 567.5 | 427.1 | 5.65 / 4.91 |
| `ts-group` | 224.5 | 519.8 | 468.2 | 5.71 / 5.50 |
| `u8-group` | 210.3 | 444.8 | 437.9 | 5.69 / 5.61 |
| `u8-distinct` | 147.9 | 162.8 | 152.8 | 4.67 / 4.71 |

Top-k retires 3.4-4x fewer instructions per row; before the normalization fix `d-topk` retired
42.8 per row at an IPC of 1.40, so the fix costs six instructions per row and saves 2.6x the cycles.
Grouping keeps about twice native's instructions in the hash table; simple aggregation keeps 2-2.5x
native's.

**Remaining gaps (for change 136 and the next checkpoint):** the grouping hash table
(`locateAll`, `findOrAppend`, `wordsEqual`, about 25-30 % of `dt-group`, and the per-area grouping
pass, 6 %); `u8-agg` and `dt-agg` at about 2x native; top-k at 1.4-1.8x, whose remaining time is
the scan and the pre-filter loop itself.
