# Proposal

Depends on: 135-13-cut-hash-aggregate-and-top-k-loop-instructions (its gate and profiles);
135-11-validate-aggregate-and-gather-loops-per-batch (the one-entry `MIN`/`MAX` loop `offerAll`).
Added by the agent on 2026-11-20 under the maintainer's authorization of that night to continue
with new changes after 135.13.

## Why

After change 135.13, simple aggregation over the small integer and temporal types is still about
2x native on typed `medium` (`u8-agg` 2.26, `dt-agg` 1.94, `ts-agg` 1.50; `large` 2.10, 1.79,
1.63), at 60-78 instructions per input row against native's 24-32. In `u8-agg`
(`RETURN min(n.u8), max(n.u8)`) `AggregateFunction.offerAll` is 50 % of the time and
`Byte.toUnsignedInt` 12 %: change 135.11 keeps the per-row replace-if-better step for every type,
because floating `MIN`/`MAX` is not transitive over NaN. For the integer types, `DATE` and the
timestamps (physical integers), the order is total, so the minimum of a batch is the same whatever
the order of the rows, and the step reduces to one comparison per batch.

## What Changes

- **Integer reduction in `offerAll`:** for `INT8` to `UINT64` (the temporal types are physical
  integers), `MIN` and `MAX` of a one-entry batch compute the batch's extreme in a branch-free
  loop (unsigned types compared with the sign bit flipped), then apply the single replace-if-better
  step once against the stored state. Floating, `BOOL`, `STRING` and 128-bit values keep their
  loops.
- **Contiguous rows:** when the batch's positions are contiguous (ascending and unique, so the last
  minus the first is the count minus one) and the argument has no nulls, the loop runs over the row
  range without reading the positions, a shape C2 can vectorize.
- **Tests:** the change 135.11 differential test against single-row updates gains every integer
  width, signed and unsigned, with extremes, contiguous and gapped batches, with and without nulls;
  the allocation budget is unchanged.
- **Gate (AWS, the change 135.10 kit):** typed `medium` against native; LDBC is not touched (no LDBC
  query aggregates an unkeyed integer `MIN`/`MAX` over enough rows to matter).

## Non-goals

- Floating `MIN`/`MAX` (the NaN rule), `SUM`/`AVG` (overflow checks per row), grouped updates, the
  grouping hash table.

## Capabilities

### Modified Capabilities

- `processor/hash-aggregate`: one-entry integer `MIN`/`MAX` as a batch reduction.

## Impact

- `function/aggregate` (`AggregateFunction`), its tests.
