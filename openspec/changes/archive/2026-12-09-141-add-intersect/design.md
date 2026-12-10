# Design

## Context

The planner already ports native `planWCOJoin` (`JoinOrderEnumerator.planWorstCaseOptimalJoin`) and
the logical `Intersect` with its schema (`OperatorSchemas.intersect`): the intersect node and every
build expression other than the build's key go into one new unflat group, the probe's key groups
and each build's key group are flattened. Cost-based retention hides intersections
(`CostBasedRetention.offersIntersections()` returns false, change 124.5 design D4), so q30 closes
its triangle through a two-key hash join; statistics-free enumeration still offers them, and
mapping an intersection fails with `LBJ-processor-intersect`.

Native `v0.22.1` (`src/processor/operator/intersect`, `map_intersect.cpp`): one `IntersectBuild`
per key, a `HashJoinBuild` whose single flat key is the bound node and whose first payload is the
intersect node's unflat neighbour list, sorted per appended tuple (`appendVectorWithSorting`). The
probe reads the flat keys, collects every build tuple of each key (a long adjacency list arrives
as several tuples), forms the cartesian product of those tuples across builds, and per combination
intersects the lists smallest first with a merge, galloping when one side is at least 8 times
larger and has 64 entries or more.

## Decisions

### D1. The intersect build is the hash-join build in intersect mode

`HashJoinBuild` already stores one flat node-ID key with one list payload group per batch, spills
partition runs (change 140), and has a generated key hash stage (change 136). An intersect build is
that operator with two differences, chosen at mapping time:

- the list group holds the intersect node's ID as its first column, and each batch's selected list
  positions are sorted by `(tableId, offset)`, native `internalID_t::operator<`, before they are
  stored;
- it reports type `INTERSECT_BUILD` and names its intersect probe.

The sort runs over the batch's positions in reused heap scratch: a linear check first (CSR
adjacency is usually ascending already), otherwise an in-place quicksort with an insertion-sort
cutoff. It allocates nothing per batch. A build whose intersect node is in a flat group (a list of
one) needs no sort. A build with more than one unflat non-key group is a planner invariant
violation: native's build plan is a node scan plus one extension.

### D2. Intersection semantics: every pair of equal IDs, not native's one-to-one merge

Native's merge advances both lists on a match, so a run of `n` equal neighbour IDs in one list and
`m` in another yields `min(n, m)` matches. Parallel edges are distinct relationships, and the same
pattern planned as a hash-join closure yields `n × m`, the Cypher result. The maintainer decided on
2026-12-09 that Ladybug4j does not reproduce this native defect (reported upstream by the
maintainer). Reproduction against the released `v0.22.1` CLI, three nodes, `1→2` once, `2→3` twice,
`1→3` twice:

| query | native `v0.22.1` | Ladybug4j |
|---|---|---|
| `MATCH (a)-[e1]->(b)-[e2]->(c), (a)-[e3]->(c) RETURN count(*)` (an `INTERSECT` plan) | 2 | 4 |
| the same count with `WITH a, c, count(*) AS n` before the closing match (no intersect) | 4 | 4 |

The probe therefore intersects by runs: for each run of equal IDs in the smallest list it finds the
run of that ID in every other list and emits the cross product of the runs' positions. On lists
without duplicates this is exactly native's output. Build multiplicity is stored as repeated build
tuples (`HashJoinBuild`), so it reaches the result through the cartesian product of build tuples,
as in native.

### D3. Galloping lower bound from the current position

Each non-smallest list keeps a cursor. Finding the next run of an ID is an exponential search from
the cursor (steps 1, 2, 4, …) followed by a binary search in the last step's range. On balanced
lists the first probe usually lands, so it costs what a merge costs; on skewed lists it is
native's galloping. One kernel serves both, which keeps one hot loop per method and avoids native's
per-pair choice between three kernels. IDs are compared as `(tableId, offset)`; the values are read
in place from the build's list store, never copied into a scratch list.

### D4. Output: one batch per build-tuple combination, resumable

The output group is the logical intersect group: the intersect ID plus each build's list and flat
payload columns, in vectors the intersect owns in that chunk. A combination's rows go into batches
of at most the chunk's capacity; the run cursors and the product odometer persist across
`getNextTuple` calls, so a cross product larger than one batch continues in the next batch.
Payload columns are gathered by row references through `RowBuffer.copyRows(long[] …)`, which gains
per-worker nested readers and skips absent vectors, so concurrent workers never share the store's
nested scratch; the intersect ID is gathered from the first build only. Flat payloads of a build's
key group repeat their one row. Combinations without a common ID emit nothing; a probe tuple with a
null key, or a key without build tuples in some build, emits nothing.

### D5. Spilling: builds spill as join builds, the intersect never runs passes

AGENTS.md requires a blocking operator to spill from the start once its operator class supports
spilling, and after change 140 the hash-join build does. Since D1 makes the intersect build that
operator, it registers its spillable consumer and spills partition runs unchanged. The proposal's
non-goal stays: an intersect never drives probe passes (its builds are keyed by different nodes, so
one partition filter cannot split them). At its pipeline's start, every spilled intersect build is
read back whole, like a hash-join probe that does not drive passes (id-hash-join "Joins without
passes read their table back"); a table that does not fit fails with `LBJ-processor-memory-limit`.
The proposal's "spilling stays a placeholder" sentence is corrected accordingly.

Measured (`IntersectQueriesTest`, 200,000 nodes, a 600,000-edge build next to a 20,000-edge one,
no SIP): with 2 workers the builds spill 173, 48, 29 and 6 runs at 12, 20, 24 and 28 MiB and the
read-back then fails with the memory diagnostic; at 32 and 34 MiB nothing spills and the probe
fails next to the full tables; from 36 MiB the query runs without spilling; 4 workers behave the
same. A spilled intersect build needs its bytes back at read-back, so spilling lets an intersect
finish only when memory frees between its builds and its probe, as when another query of the
database ends. The spec scenario therefore requires the same rows or the stable diagnostic and
nothing left behind, not success under a limit.

The same hooks (`Task.planJoinPasses`, `StreamingTask.loadSpilledJoins`) gain
`PathPropertyProbe`, whose builds have spilled since change 140 but which read its tables without
loading them: a change 140 defect found while adding the intersect.

### D6. Cost-based enumeration offers intersections

`CostBasedRetention.offersIntersections()` is removed together with its only caller's gate, and the
`optimizer/graph-aware` requirement "Native join-order transitions" loses its exception.

- `hj-two-key-cycle` now plans as native `v0.22.1` does (checked with the released CLI on
  `benchmark-small-db`): an intersection on `b` over builds keyed by `a` and `o`, then hash joins on
  `b` and `o`. Its oracle rows are unchanged; the shape assertions accept an intersection.
- q30 intersects on native's node `c` over builds keyed by `creator` and `post`, but its probe
  starts at `creator` (scan 250, extend 300: cost 550 under the native formulas) where native's
  recorded plan starts at `post` (300 and 300: 600). Native's plan table keeps both probe plans
  (they differ in flatness) and keeps the cheaper intersection, so native's choice comes from an
  estimate or tie order this change could not reproduce from the recorded plan, which carries
  cardinalities but no costs; the divergence predates this change (change 124.5 design, "Effect on
  existing goldens"). `BenchmarkNativePlanTest` keeps q30 out of the exact-shape comparison with
  that reason and checks the intersect node and build keys instead.
- Other goldens move only where q30's or the two-key cycle's plan moves.

### D7. Intersection build-to-probe SIP stays a disclosed divergence

Java resolves mask targets from plan structure, so a build masker covers every plain scan of its
key on the probe side; when native would mask only the scans no other masker targets, Java declines
the masker and says so in the trace. Masking fewer scans changes no result, only work. Closing it
needs target lists on the logical masker, which no other change needs; the divergence moves from
an archived design into the `optimizer/graph-aware` requirement.

## Risks

- A long adjacency list split over many build batches gives many build tuples per key, and the
  cartesian product of tuples multiplies; native has the same cost. Lists are as long as the CSR
  scan's batch, so this matters only for hub nodes.
- Payload gathering per row reference is slower than native's per-selection lookup for wide
  payloads; benchmark builds carry the intersect ID and a relationship ID.

## Gate (task 4.2)

`benchmark/harness/remote/gate141.sh` on one c7i.4xlarge host (C1E/C6 off), 2026-12-09: the base
tree (HEAD `4f4d99a4`), this change and native `v0.22.1`, one worker on one CPU, two forks per
cell, two interleaved rounds; medians of warm runs, both rounds. Every cell's checksum equals
native's.

| cell | base interpreted | change interpreted | base eager | change eager | native |
|---|---|---|---|---|---|
| LDBC q30 SF0.1 | 29.5 / 31.5 ms | 15.4 / 16.7 ms | 32.5 / 34.7 ms | 33.7 / 20.1 ms | 19.2 / 20.5 ms |
| LDBC q30 SF1 | 345 / 382 ms | 222 / 224 ms | 366 / 394 ms | 238 / 238 ms | 350 / 342 ms |
| LSQB SF1 q2 | 2,835 / 2,791 ms | 2,731 / 2,900 ms | 2,916 / 2,798 ms | 2,866 / 2,869 ms | 1,653 / 1,740 ms |
| LSQB SF1 q3 | 4,394 / 4,403 ms | 4,289 / 4,393 ms | 4,442 / 4,398 ms | 4,362 / 4,397 ms | 4,027 / 4,313 ms |
| LSQB SF1 q4 | 248 / 242 ms | 245 / 255 ms | 250 / 248 ms | 251 / 255 ms | 96 / 95 ms |

- q30 runs about 0.6 of the base tree's time at SF1 and below native's (0.64 at SF1, 0.8 at
  SF0.1 interpreted). The eager SF0.1 first round (33.7 ms) is a fork outlier against its second
  round (20.1 ms). The small-graph work count of `work-savings.txt` (75 rows against 23) does not
  carry over to these datasets.
- LSQB q2 and q3 plan no intersection, in Ladybug4j as in native (`EXPLAIN` with the released CLI
  on the same database: hash joins only), so their times are the base tree's within noise; the
  6.2x LSQB gap of change 124.15 is not an intersection gap. q4 is a star, not a cycle.

