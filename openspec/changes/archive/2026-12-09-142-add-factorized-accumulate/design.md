# Design

## Context

Change 115 (its design, I9) made a regular accumulate map when its payloads lie in unflat groups,
and change 116 did the same for an unmarked optional one. Execution still flattens:

- The accumulate's `ResultCollector` expands every input batch through its `Expansion`: the cross
  product of the selected rows of every group in scope, `multiplicity` times, appended as flat rows
  into one worker-local `RowBuffer`. Every expanded row is counted as `FLATTENED_ROWS`.
- `PhysicalMapper.accumulate` gives the accumulate's output one chunk per unflat input group, plus
  one single-state chunk for the flat payloads (`OperatorSchemas.mergeSchema`). When the payloads go
  to more than one output chunk, `FactorizedTableScan` emits one accumulated row per batch, at row 0
  of every chunk. The factorization domains the output schema declares are therefore rebuilt one
  row at a time: one batch per row of the cross product.

Native `v0.22.1` keeps the factorization:

- `FactorizedTableUtils::createFTableSchema` marks a column unflat when its group is unflat in the
  accumulate's input schema.
- `FactorizedTable::append` appends one tuple per input batch. Flat columns hold the flat value;
  each unflat column holds its group's selected values as one overflow list
  (`appendVectorToUnflatTupleBlocks`).
- `ResultCollector::executeInternal` appends the tuple `multiplicity` times.
- `mapAccumulate` scans a table with an unflat column in morsels of one tuple
  (`maxMorselSize = hasUnflatCol ? 1 : DEFAULT_VECTOR_CAPACITY`). Each batch is one stored tuple:
  flat columns in their single-state chunk, and each unflat column as its whole list in its group's
  chunk.

The plans that reach this path are the probe-to-build SIP accumulates above a carried part or an
extension. LDBC q30 is one: its probe side accumulates `creator` (flat) and `post` (unflat) before
the intersect (the `work-savings` golden shows `ACCUMULATE` above `SEMI_MASKER` and `EXTEND`).

The proposal also asks that the change 47 compatibility check be extended to q30. That is already
true. `benchmark/harness/datasets/datasets-manifest.json` holds q30 with its native rows
(`[["True"]]`), and `datasets.py` excludes no query (`EXCLUDED` and `KNOWN_FAILURES` are empty).
Before change 141, q30 closed its triangle through a hash join; since then it runs through
intersect. This change keeps that check and re-runs it as part of its gate.

## Goals / Non-Goals

**Goals:**

- An accumulate whose payloads lie in several output chunks stores factorized tuples and never
  expands the cross product.
- Its scan emits each stored tuple as one batch with its lists intact, as native does.
- The accumulate counts no flattened rows. The root collector remains the only place a cross
  product is expanded into rows, and it still counts every expanded row.

**Non-Goals:**

- Planner changes other than D4's flat expressions of an accumulate.

- Spilling the accumulated table. The accumulate was not a spillable consumer before this change
  (changes 137-140 cover aggregates, distinct, order-by and hash-join builds), and it stays one.
  Probe-to-build SIP accumulates hold the probe side in memory, as change 141's design notes.
- The one-group accumulate. Payloads in one group, flat or unflat, are already stored as that
  group's selected rows and scanned densely into that group's chunk. That is a copy, not a cross
  product, and it stays as is.
- New factorization rewrites.

## Decisions

### D1. One stored tuple per input batch: a tuple buffer and one list buffer per unflat group

Each worker of a factorized accumulate fills one `FactorizedTable`:

- **Tuple buffer** (`RowBuffer`): the flat payload columns in payload order, then for each list
  group `g` two `INT64` columns, its list's first row and its row count in `g`'s list buffer.
- **List buffers** (one `RowBuffer` per list group): that group's payload columns in payload order.

A list group is an output chunk that is not single-state. Each one corresponds to exactly one unflat
input group. The flat payloads are the payloads of the single-state output chunk, and each comes
from a flat or single-state input group. `PhysicalMapper` checks both correspondences and fails with
a planner invariant violation otherwise.

Per input batch, the collector:

1. reads every in-scope group's selected positions, as `Expansion.start` does;
2. appends each list group's selected rows once to its list buffer;
3. appends the tuple row: the flat payloads at their one selected position, and each list's first
   row and count.

The list references are written through a worker-local scratch chunk of `INT64` vectors with one
row, so the tuple row goes through the ordinary `RowBuffer.append`. A batch in which any in-scope
group has no selected row holds no tuple and appends nothing.

Alternatives considered:

- *Native's row layout with overflow lists inside the tuple.* `RowBuffer` is struct-of-arrays by
  column, and a list per row inside it would need a nested list column per payload: a second
  offsets buffer per column, and nested-store reads on the scan path. One list buffer per group
  holds the same data in the scalar layouts the scan already copies from. The hash-join build
  stores its list payload groups the same way (`HashTable` list buffers with per-entry start and
  count).
- *Keep expanding.* Rejected. This is the flattening the proposal removes. It stores the cross
  product and scans one batch per row of it.

### D2. Multiplicity: the tuple row is repeated, its lists are stored once

A batch with multiplicity `m` appends its tuple row `m` times; every copy references the same lists.
An in-scope group that carries no payload has no output chunk, but its selected count still
multiplies the tuples, so it multiplies the repeats too. The scan then emits each copy as its own
batch, with multiplicity one, as native's `m` appended tuples do.

Alternative considered: store `m` once and emit the tuple with result-set multiplicity `m`.
Rejected. `Limit` and `Skip` cannot cut inside a batch whose multiplicity is above one, and fail
there ("limit boundary inside a batch with multiplicity"). Today an accumulate's scan never emits
such a batch, and native's does not either. Production plans reach an accumulate with multiplicity
one, so a repeated tuple row costs nothing there.

### D3. The scan emits one stored tuple per batch and splits a list only to fit its chunk

`FactorizedTableScan` over a factorized table emits one stored tuple per batch, as native's
one-tuple morsels do. A morsel, however, is a run of consecutive tuples holding about one vector
capacity of rows: the capacity divided by the average tuple size, which is the product over list
groups of that group's stored list rows divided by the tuple count, and at least one tuple. The
dense path's ranges of one vector of rows have the same granularity. With one tuple per morsel, the
first gate (`BenchmarkShapesTest` on q30's shape with 4 workers) showed per-operator output counts
below q30's `LIMIT 1` that varied between runs and tiers. The small test table, which used to be
one range, became dozens of morsels that the workers race through before the limit completes. For
each tuple the scan:

- copies the flat payloads into the single-state chunk, keeping the flat single value as before;
- copies each list into its group's chunk, as one dense window.

A list is at most the capacity of the collector pipeline's chunk. The scan's pipeline may have
smaller chunks (change 151.4), so a list longer than its chunk goes out in pieces of that chunk's
capacity. When several lists are split, the scan emits every combination of their pieces, through
an odometer. The union of those batches is the tuple's cross product, each combination once.

The range dispenser no longer keeps arrays of size per range. It keeps one cumulative count per
worker table and resolves a global range index against those counts. Its heap use therefore
follows the worker count, not the number of tuples or ranges. The dense path's ranges use the same
dispenser.

Alternative considered: pack several tuples into one batch. That is impossible whenever the tuples
differ in a flat payload, because the single-state chunk holds one value. With two unflat groups
and no flat payload, packing would merge two cross products into one. So one tuple per batch it is,
as in native.

### D4. An expressions scan reads the tuple buffer's flat columns; the accumulate keeps its flat expressions

Change 116 links an expressions scan to the outer accumulate of a correlated subquery or optional
leg. Native `appendAccumulate(flatExprs)` flattens the groups of the correlated expressions below
that accumulate. `LogicalAccumulate` keeps `flatExprs`, and `FactorizationRewriter::visitAccumulate`
flattens them again after the optimizer strips every flatten. Ladybug4j's logical accumulate kept
no flat expressions, and its flatten rule for an accumulate was empty. The planner's flatten was
therefore lost in the optimizer's strip and reconstruction. In a chain of optional legs
(`OptionalMatchQueriesTest.chainedLegs`), the second leg's accumulate then received `b` unflat, and
its expressions scan read `b._ID` as a list column. The expanding accumulate had hidden this.

Decision, taken by the maintainer on 2026-12-09 (option A over option B): the logical `Accumulate`
carries its flat expressions, as native does, and `FlattenRules` flattens their groups with
`FlattenAll`, as native `getGroupPositionsToFlatten` does. `Subqueries` and `Planner` build the
correlated accumulate with the correlated expressions and let the flatten rule insert the flattens.
The rejected option B kept the planner as it was and let an expressions scan expand the lists it
reads, a processor workaround for a planner gap. The `planner/optimizable-plan` delta adds the
round-trip scenario, and the deferred-accumulate scenario of `pipeline-runtime` now lists the flat
expressions. Explain output does not print them, as native's `getExpressionsForPrinting` does not.

With that, every column such a scan reads is a flat payload. In a factorized table it reads those columns from the tuple buffer densely: one row
per stored tuple, with repeats. That is what native's `mapExpressionsScan` does: it scans the flat
columns of the tuples in morsels of `DEFAULT_VECTOR_CAPACITY`.

Every expressions scan is followed by a `DISTINCT` on the expressions it reads
(`PlanBuilder.correlatedBase`, `Planner`), so emitting one row per stored tuple instead of one per
expanded row does not change results. An expressions scan that reads a list column is a planner
invariant violation at mapping.

### D5. Counting

Each accumulated tuple still counts as `OUTPUT_ROWS`: the cross product of the batch, times its
multiplicity, as before. The accumulate no longer adds `FLATTENED_ROWS`, either for a factorized
table or for a one-group table (which copies selected rows and expands no cross product). Copied
bytes stay `RESULT` copies. The scan counts `SELECTED_ROWS` and `OUTPUT_ROWS` per batch, as before.

This changes the flattened-row column of the `work-savings` optimizer golden wherever a plan has an
accumulate.

### D6. Support entries

`FACTORIZED_ACCUMULATE` remains `PARTIAL`: a payload type without a vector layout still fails at
mapping with `LBJ-processor-accumulate-factorized`. Its scope text now says that payloads in several
groups are stored as factorized tuples, one per input batch. `FACTORIZED_TABLE_SCAN`'s scope text
now says "one stored tuple per batch" instead of "one row per batch".

## Risks / Trade-offs

- [A small list per batch] With many short lists, for example an extension that yields one
  neighbour per bound node, one batch per tuple has native's per-batch cost. That is the same
  number of batches the expanding scan emitted, one per row, so it is never worse than today. →
  None needed. Packing is impossible (D3).
- [Plans that move] Correlated optional legs and subqueries regain a flatten below their outer
  accumulate after optimization. → Plan goldens with such legs move; native plans the same flatten.
- [Planner shapes that break the chunk correspondence] An output chunk fed by two input groups would
  break D1. → `PhysicalMapper` checks it, and the change 115 scenarios (two unflat groups, a flat
  group plus an unflat one) run in every tier with 1 and 3 workers.
- [Hot path] The collector's append and the scan's batch loop are hot. → An allocation-budget test
  (`@Tag("allocation")`) covers both, and `FactorizedTable` joins `HotMethodSizeArchitectureTest`.

## Gate (task 4.2)

`benchmark/harness/remote/gate142.sh` ran on one c7i.4xlarge host on 2026-12-09, with C1E/C6
disabled, one worker on one CPU, 2 forks per cell, and two rounds of interleaved base and change
cells. The base tree is this change's tree with the pre-change versions of the files the change
touched, that is change 141's state. The capacity-constrained host plan (host C could not start)
put both trees on host B. Native cells first failed for a missing liblbug archive in the change
tree's build cache. They were re-run after the Java cells on the same host and settings, not
interleaved. Warm medians in ms; every cell returned the same checksum:

| q30 | base (141) | change (142) | native v0.22.1 |
|---|---|---|---|
| SF0.1 interpreted | 17.0 / 17.5 | 16.7 / 15.2 | 21.2 / 20.9 |
| SF0.1 eager | 23.7 / 23.3 | 17.2 / 16.9 | |
| SF1 interpreted | 237.8 / 224.4 | 238.6 / 243.5 | 394.0 / 390.0 |
| SF1 eager | 246.8 / 247.5 | 245.8 / 253.3 | |

q30 at SF1 is unchanged within noise. Its probe side's lists are short, so the per-batch work
after the `FLATTEN` above the scan, which neither form changes, dominates. At SF0.1, eager
execution is 28 % faster. Native ran slower on this host than in change 141's session (342-350 ms
at SF1), so the ratios to native are not compared across the two sessions.

The change 47 compatibility check on SF0.1 with 1 and 4 workers passed: 130 passed, 0 failed,
0 excluded, 0 known failures, q30 included.

`check` on the same host passed except for `checkDatasetManifest` (which fails at HEAD too),
`ResultDrainTest` (a known load-sensitive allocation test that passes alone), and `pythonTest`
(the host's Python environment). The Python suite ran in the container against the host's
vendored jar: 838 passed, 1 skipped.
