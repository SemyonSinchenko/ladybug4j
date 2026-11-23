# Design

## D1. Hot classes and their method sizes

The check lists 80 hand-written hot classes, with their nest members: selection, validity and view
classes in `common`; aggregate, hash, key, nested-value and string kernel classes in `function`;
the operators, hash table, order-by, sort and gather classes in `processor`; and the codecs,
columns, indexes, CSR groups and scans in `storage`. Not listed: `storage.BlockUnpack` (generated
by `unpackGen`, with its own JIT guard), interfaces without code, and planning and mapping classes.

Before the splits, 2,578 methods of those classes (constructors included): 189 above 325 bytes,
45 above 500, 14 above 750, 5 above 1,000 (`AggregateFunction.offerAll` 2,120 bytes with 12 loops,
`NestedValues.compareLeaves` 1,928 with 18, the generated `BlockUnpack.unpack` 1,603,
`OrderBySink$LocalState.<init>` 1,048 and `CountAntiEdgeChain.count` 1,029 with 13). 207 methods had
more than one backward-branch target.

## D2. The budget: 1,000 bytes

- HotSpot never compiles a method above `HugeMethodLimit` (8,000 bytes); the budget is 8x below.
- Change 135.13 measured a 2,500-byte, ten-loop order-key method that made `ts-group` 2.4x slower
  and a per-type split that did not; the budget is 2.5x below it.
- Every single-loop hot method is at most 553 bytes (`Codecs$WideBitpacking.decode`), and change
  135.18's per-area loops are 181-446 bytes: they fit with room.
- `FreqInlineSize` (325) bounds what a caller inlines; a per-batch loop method is compiled on its
  own, so 325 is not the budget. 750 would force 9 more splits and 500 would force 41, mostly
  per-batch dispatchers and cold setup, without JIT evidence.
- The budget does not bound compiled size: `HashTable$WorkerPartitions.appendEntries` is 390 bytes
  and had 58-94 KB OSR versions in change 135.6 (inlining, guarded by `HotLoopJitTest`). It bounds
  how many loops one compilation unit holds.
- Constructors and class initializers run once per worker, query or class and are not checked.

## D3. Splits

- `AggregateFunction.offerAll` (2,120 to 480 bytes): the value-type switch stays and each case body
  moved verbatim to one loop method per type (80-169 bytes).
- `NestedValues.compareLeaves` (1,928 to 520 bytes, no loop): the dispatch stays; 15 per-type loop
  methods; the identical INT64 and INT32 loops share one method each.
- `CountAntiEdgeChain.count` (1,029 to 343 bytes): per-node bodies moved to small helpers.

Same reads, writes and order; the pinned dispatch sites are unchanged. After the splits the largest
checked method is `AggregateFunction.sumAll` at 987 bytes.

## D4. Left for later (maintainer)

- The one-loop rule is guidance in AGENTS.md; the check enforces size only. Multi-loop methods under
  the budget remain, for example `AggregateFunction.sumAll` (987 bytes, 9 loops),
  `NestedValues.expandPairs` (933, 9), `AggregateMerge.applyDistinct` (844, 9),
  `KeyHashing.hashInto` (801, 10); several are per-batch dispatchers over per-column loops.
- The `graph` module is not listed (the proposal names `processor`, `storage` and `common`);
  listing `graph.FrontierRuntime` would need `expandBound` (1,245 bytes, 11 loops) split.

## D5. AGENTS.md

The maintainer authorized the agent (2026-11-20) to apply the sentence: a new bullet in "Loop shape
the JIT can optimize" (one hot loop per hand-written hot method; the listed hot classes stay within
the 1,000-byte budget; a new hot class joins the list).

## D6. Measurement and the fixes it caused

AWS c7i.4xlarge, 2026-11-21, one host, the tree before this change against the change, each run
twice in the order before, change, change, before; JMH `smoke` preset with the GC profiler (median
of the runs); the two new benchmark files were copied into the earlier tree. Smoke scope.

First round:

| Case | Change / before |
|---|---|
| `FloatingMinMaxBenchmark.offerBatch` `perRow`, `DOUBLE`/`FLOAT` x `MIN`/`MAX` | 0.75-0.79 (geo 0.768) |
| `OneEntryMinMaxBenchmark` `MAX` `INT32`/`INT64`/`DOUBLE`, `MIN` `DOUBLE` | 0.76-0.89 |
| `OneEntryMinMaxBenchmark` `MIN` `INT32` / `INT64` | 1.199 / 1.171 |
| LSQB `lsqb-q9` (`CountAntiEdgeChain`), interpreted, 1 and 4 workers, two forks | 0.513 at both (250 to 128 ms; identical checksums) |

The split `MIN` integer loops kept too many values live (entry, index, seen and changed flags) and
spilled the extreme, the base and the counter on every iteration. Fix: the entry is read once, an
unseen entry is seeded from its first valid row, the loop is a static method over plain values that
returns the extreme, and the entry is written once. Second round: `OneEntryMinMaxBenchmark` geo
0.808 (`MIN INT32` 0.82, `MIN INT64` 0.86, `MAX` 0.79-0.82); `FloatingMinMaxBenchmark` 0.768.

`NestedCompareBenchmark.compareBatch` (2,048 pairs of 8-element lists over 4 values) in the second
round: `DOUBLE` 1.155, `INT64` 1.066, `INT32` 0.945. The per-element `?: -1/1/0` branch chain
mispredicted on random leaves, and the split changed only how C2 laid those branches out. Fix: every
fixed-width ordered leaf loop computes `2 * greater + equal - 1` from the `GreaterThan` and `Equals`
definitions, native's own composition of a nested comparison, which for `DOUBLE` and `FLOAT` is
exactly the earlier NaN rule (NaN orders first in both directions); the loops have no data-dependent
branch. Third round: `INT64` 0.74, `DOUBLE` 0.77, `INT32` 1.04 (the earlier tree's own runs were
180 and 208 us, the change's 200 and 202 us: within that spread).

Allocation per operation was equal in every case. Every split is kept. The local `check` passes
except `checkDatasetManifest` (the LSQB pins, as at HEAD) and, once, `graph` `FrontierRuntimeTest` (a known load-sensitive allocation test; it passed 3 of 3 alone, and `FrontierRuntime` is unchanged).
