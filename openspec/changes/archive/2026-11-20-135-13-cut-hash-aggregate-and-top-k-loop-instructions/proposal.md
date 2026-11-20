# Proposal

Depends on: 135-10-rebaseline-native-gap (ratios and profiles per operation, design D3);
135-11-validate-aggregate-and-gather-loops-per-batch (per-batch validation of the aggregate update
and the payload gather); 135-3-cut-group-instructions (key words and entry slots). Split from
change 136 by the maintainer on 2026-11-19: this change analyses and optimizes the interpreted
loops of the hash, aggregate and top-k operators; change 136 generates them.

## Why

Change 135.10 measured the blocking operators against native on typed `medium` at one worker:
- top-k 2.87x (`d` 7.22x, `ts`, `dec18` and `i64` about 4.2x);
- simple aggregation 2.69x (change 135.11 takes its per-value checks);
- grouping 1.32x (`d`, `dt` and `ts` about 1.8x);
- distinct 0.57x.

The profiles place the time inside each operator's own loops:
- **top-k:** the sink takes 61-83 % on fixed-width keys. The time goes to key normalization
  (`OrderKeyDefinitions.normalizeDouble` 25 % for `d`), per-row filtering against the heap bound
  (`OrderBySink$LocalState.filter` 9-16 %) and unstored-key comparison (`OrderKeys.compareUnstored`
  7-13 %).
- **grouping:** the hash table (`locateAll`, `findOrAppend`, `wordsEqual`) takes 36-44 % on
  fixed-width keys.
- **distinct:** the hash table takes 44-67 %.

A generated stage that borrows these loops inherits their instruction count. The interpreted loops
are the complete fallback and the baseline a generated stage is measured against, so they are cut
first, measured per input row against native, as change 135.3 did for grouping.

## What Changes

- **Analysis per operation:** instructions per input row of Ladybug4j and native (`instructions.py`)
  for top-k, simple aggregation (after change 135.11), grouping, distinct and the hash-join probe
  (build and probe on typed keys). For each, the loop's work per row is listed with its cost and
  compared with native's per-row work, from `perfasm` or JIT logs.
- **Top-k:**
  - the heap bound is checked per batch in a loop over normalized keys, without per-row calls;
  - keys are normalized once per batch into a reused buffer;
  - comparison of fixed-width keys is word-wise and does not re-encode stored rows.
- **Grouping and distinct:** the probe for fixed-width keys hashes, locates and compares in one
  loop per batch over words, without per-row chunk walks or reference stores.
- **Hash-join probe:** the same treatment where the analysis shows a per-row cost above native's;
  otherwise recorded.
- **Evidence:**
  - allocation-budget tests for every touched loop;
  - differential tests against the row reference (nulls, ties, `LIMIT` larger than the input, empty
    input, multiplicities);
  - `HotLoopJitTest` entries for the new loop methods;
  - instructions per input row before and after.
- **Gate (AWS, the change 135.10 kit):** typed `medium` top-k, aggregation, grouping and distinct,
  LDBC SF0.1 and SF1, and typed `large`, against native, same session. The decision record per
  operation lists the before and after ratios.

## Non-goals

- Generated stages (change 136). Spilling (changes 137-140).
- Scan and filter paths (change 135.10 F4; the next full checkpoint re-measures them).

## Capabilities

### Modified Capabilities

- `processor/order-by` (top-k), `processor/hash-table`, `processor/hash-aggregate`,
  `processor/id-hash-join`: per-row work of the touched loops.
- `benchmark/perf-harness`: instructions per input row of top-k and distinct as recorded facts,
  as change 135.3 added them for grouping.

## Impact

- `processor` (OrderBySink, OrderKeys, HashTable, HashAggregate, HashJoinProbe),
  `function/kernel` (OrderKeyDefinitions), `function/row` (order-key encoding), `benchmark`, the
  remote kit (gate cells).
