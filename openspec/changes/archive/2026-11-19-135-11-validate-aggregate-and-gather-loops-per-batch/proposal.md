# Proposal

Depends on: 135-10-rebaseline-native-gap (the ratios, the profiles and follow-up F1);
135-3-cut-group-instructions (per-type aggregate update methods); 135-9 (statement-retained
chunks, whose string vectors the gather writes). It cuts the interpreted loops that the loop
change 135.13 and the generated stages of change 136 build on.

## Why

Change 135.10 measured simple aggregation (`min`, `max`, `sum` without grouping, typed `medium`,
one worker) at 2.69x native, up to 7.98x on `u8`, and LDBC q19 at 4.73x native at SF1. In both,
most of the time goes to checks that the hot-path rules require once per batch but that run once
per value:

| Loop | Share of the profile | Self time per value |
|---|---|---|
| Aggregate update (`AggregateFunction.offerAll`, `offer*`) | 56-83 % | validity bit `bit` 13-21 %; scoped-segment session check `MemorySessionImpl.checkValidStateRaw` 15-16 % and `checkBounds` 5-10 %; entry and column lookups `AggregateEntries.column`/`region` 12-17 %; the per-type arithmetic only 6-13 % |
| q19's hash-join string payload gather (`TableColumnGather.writeStringWindow`, `ValueVector.commitUtf8`) | 54 % | the same session and bounds checks, plus zeroing of the payload buffers (`unsafe_setmemory` 8 %) |

A generated stage that inlines the same methods keeps these checks, so they are removed in the
shared code first.

## What Changes

- **Aggregate update:** per batch, the update resolves the entry's columns and regions, reads the
  input's validity as words, and checks bounds and the segment's session once. It then loops over
  raw indices with per-type methods small enough to inline, with a branch-free path for a batch
  without nulls. This applies to every aggregate function and type that `offerAll` serves, and to
  the grouped path (`offerEach`) where it shares the per-value code.
- **String payload gather:** `writeStringWindow` sizes the offsets and data once per window,
  copies runs of values with bulk copies, and commits offsets once per window instead of per value.
  It zeroes only the bytes it does not write, and only when the layout requires it.
- **Evidence:**
  - allocation-budget tests for both loops;
  - instructions per input value before and after (`instructions.py`);
  - differential tests against the row reference for nulls, all-null and empty batches, sliced
    and misaligned buffers, and multiplicities above one;
  - a JIT guard (change 135.6's `HotLoopJitTest` rule) that the new loop methods compile to
    bounded code.
- **Gate (AWS, the change 135.10 kit):** typed `medium` aggregation and LDBC SF0.1 and SF1 against
  native, same session, with the steady-state windows. Target: aggregation at most 1.5x native
  (geometric mean) and q19 at most 2.5x at SF1; the maintainer accepts a smaller win.

## Non-goals

- Top-k, hash-table probing and grouping instructions (change 135.13).
- Generated stages (change 136).
- Point-lookup growth (change 135.10 follow-up F3).

## Capabilities

### Modified Capabilities

- `processor/hash-aggregate`: per-batch validation of aggregate updates.
- `processor/pipeline-runtime` or `common/vector-memory` (decided in design): payload gather
  writes offsets and data once per window.

## Impact

- `function/aggregate` (AggregateFunction, AggregateEntries), `processor` (TableColumnGather,
  AggregateWorker), `common/vector` (ValueVector UTF-8 commit), tests, the remote kit (gate cells).
