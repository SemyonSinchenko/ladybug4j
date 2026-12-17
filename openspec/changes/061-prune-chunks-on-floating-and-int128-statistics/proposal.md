# Proposal

Draft stub from change 038 (2026-12-17); the maintainer places it in the order table.

Depends on: 038-revisit-string-layout-and-zone-maps (statistics facts verified).

## Why

Zone maps prune only integer-form columns (legacy 126 D4). 038 verified the missing native facts from the
committed fixtures (`fixtures/native-v49/provenance/floating-native-facts.md` section 8 and
`exact-numeric-native-facts.md` section 9): every `FLOAT`/`DOUBLE` segment stores the real minimum and maximum of
its non-null, non-NaN values as doubles whatever the codec (a NaN when it holds only NaN, zeros when only nulls),
and every `INT128` segment its real bounds in 16 bytes; `UINT128` and `STRING` statistics are placeholders.

038 did not build the pruning: no committed workload has a plain `FLOAT`, `DOUBLE`, `INT128` or `DECIMAL`
column-against-literal predicate on a node scan (`node-double` filters an expression; the temporal workloads
filter relationship properties), so the mechanism had no gate to pass.

## What Changes

- First a workload where the bounds can prune: a node property correlated with load order (for example a
  timestamp-derived `DOUBLE`, or an `INT128` key range), in the scenario set.
- Then pruning over the verified bounds with IEEE semantics, not native's: never prune `<>` on floating columns
  (NaN rows pass it), never prune when a bound is NaN, compare `-0.0` and `0.0` as equal; `INT128` through its
  16-byte bounds; `DECIMAL` only once the literal is bound at the column's scale.
- Gate: the new workload's win, and no loss on the scenario set and LDBC SF1, with a HEAD-vs-HEAD noise cell.

## Impact

`storage` `Column` statistic bounds and `ColumnPredicate`; `processor` physical mapper push-down.
