# Proposal

Depends on: 135-run-fourth-performance-checkpoint (findings, recordings and the offline analysis of
hash grouping); 124-7 (aggregate entry layout). It cuts the interpreted path that the generated
hash and aggregate stages of change 136 will borrow.

## Why

Change 135 measured hash grouping at 2.2x native (typed `large` `group`, one worker, interpreted;
2.4x eager) at IPC 3.6: too many instructions per input row, not stalls. The offline analysis
(change 135.1 design D1, `group` part) puts native at about 14 ns per input row (27 ns with a sum)
and Ladybug4j at 39-57 ns, with three causes:

| Cause | Share of `group` samples | Code |
|---|---|---|
| G1 stored-key compare not inlined ("hot method too big"); per row a null check on a null-free key column, a chunk walk, a type switch and memory-segment checks that cannot be hoisted (about 20 ns per row; native about 3.5) | 41-49 % | `HashTable.storedKeyEquals`, `findOrAppend` |
| G2 aggregate update not inlined; per row the four-array entry indirection, a seen bit and a multiply by multiplicity even when it is 1 | 14-34 % | `AggregateFunction.offerEach` |
| G3 entry lookup with two GC-barriered reference stores per row | 6-9 % | `AggregateEntries.set` |

## What Changes

- **Key compare (G1):** a compare variant chosen per batch from exact batch facts (key types, a
  has-nulls flag per key column), per-type methods small enough to inline into the probe, the
  chunk resolved once per batch.
- **Aggregate update (G2):** per-type update methods small enough to inline; a batch variant for
  multiplicity 1 without nulls.
- **Entry lookup (G3):** entries held as primitive offsets instead of references.
- **Evidence:** instructions per input row for Ladybug4j and native on the typed `group` shape,
  before and after (spec delta); allocation-budget tests for the touched hot paths.

## Non-goals

- Generated hash and aggregate stages (change 136). Spilling (changes 137-140).

## Capabilities

### Modified Capabilities

- `processor/hash-table`, `processor/hash-aggregate`: per-row work of probe and update.
- `benchmark/perf-harness`: instructions per input row of grouping as a recorded fact.

## Impact

- `processor` (HashTable, HashAggregate, AggregateFunction, AggregateEntries),
  `function/hash`, `benchmark`, the remote kit (gate cells).
