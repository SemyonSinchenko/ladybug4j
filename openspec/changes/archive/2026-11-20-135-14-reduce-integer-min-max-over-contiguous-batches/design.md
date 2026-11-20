# Design

## Context

Change 135.13's gate left simple aggregation over the small integer and temporal types at about 2x
native (typed `medium`: `u8-agg` 2.26, `dt-agg` 1.94, `ts-agg` 1.50), at 60-78 instructions per
input row against native's 24-32. Its profile of `u8-agg` (`RETURN min(n.u8), max(n.u8)`) puts
50 % in `AggregateFunction.offerAll` and 12 % in `Byte.toUnsignedInt`: change 135.11's one-entry
loop runs the replace-if-better step on every row, with its unsigned comparison, because floating
`MIN`/`MAX` must see the rows in order.

## D1. Integer batch extreme

- For `INT8` to `UINT64` the order is total, so the minimum (maximum) of a batch does not depend on
  the order of its rows, and offering only that extreme with the single-row step leaves the state
  that offering every row would: a tie with the stored value does not replace it either way, and
  the seen bit is set once.
- `offerIntegerExtreme` computes the extreme of a null-free batch in a branch-free loop
  (`Math.min`/`Math.max` over values widened to `long`; unsigned values zero-extended, or for
  `UINT64` compared with the sign bit flipped), then calls the type's single-row offer (`offerInt8`
  to `offerUInt64`), so the comparison stays the shared `ComparisonDefinitions` one.
- Positions are ascending and unique, so they are contiguous exactly when the last minus the first
  is the count minus one; then the loop runs over the row range without reading the positions.
- One small method per width (`byteExtreme`, `shortExtreme`, `intExtreme`, `longExtreme`), as for
  change 135.13's per-area offers.
- A batch that may hold nulls keeps change 135.11's loop; floating, `BOOL`, `STRING` and 128-bit
  values keep theirs.

## D2. Evidence

- `AggregateFunctionTest.integerBatchExtremesLeaveTheStateOfRowByRowOffers`: every integer width,
  signed and unsigned, random values with each width's extremes and ascending values, contiguous,
  single-row and gapped batches, `MIN` and `MAX`, against single-row updates. Two mutations fail
  it: ignoring the unsigned widening of bytes, and dropping the last row of a contiguous batch
  (caught by the ascending column).
- The existing nullable-batch differential test and the allocation budgets run unchanged.

## Results

AWS `c7i.4xlarge` (host C), the change 135.10 kit, typed `medium` (62 queries), steady-state
windows, interpreted against native, one worker, 2026-11-20 04:34-06:03Z; compared with change
135.13's second typed run on the same host (another session).

| query | 135.13 | 135.14 |
|---|---|---|
| `u8-agg` | 2.26 | **1.61** |
| `dt-agg` | 1.94 | **1.12** |
| `ts-agg` | 1.50 | **1.29** |
| `i32-agg` | 0.48 | 0.32 |
| `i64-agg` | 0.51 | 0.47 |
| `d-agg` (floating, unchanged path) | 1.22 | 1.21 |
| aggregation geomean | 1.01 | **0.81** |
| all 62 queries | 1.21 | 1.14 |

The other shapes moved within drift (top-k 1.34 -> 1.31, grouping 1.20 -> 1.18, scan 1.34 ->
1.33). `u8-agg` remains the slowest aggregation (28 ms against native's 17.5 ms); this gate took no
profile, so its remaining cost is not attributed. LDBC was not re-run: no LDBC query is
dominated by an unkeyed integer `MIN`/`MAX`.
