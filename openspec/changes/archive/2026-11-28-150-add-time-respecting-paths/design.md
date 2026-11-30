# Design

## Context

Change 150.0's campaign measured the class C queries before this change (Q8, temporal medium, one
worker). Plain enumeration was 3.5–5× faster than native. The time-respecting predicate forms were
6.6–21× slower, and the length-3 and length-4 forms timed out on both engines. Every class C query
planned as a path-tracking `RECURSIVE_EXTEND`, a `PATH_PROPERTY_PROBE` with node and relationship
build sides, and `FILTER`s over `properties(rels(p), 'ts')` lists.

The scope points raised in 150.0's design ("Open Questions → Change 150 scope") were settled as
follows. The maintainer's go on 2026-11-27 took each default.

1. The `properties()` form is required. The `rels(p)[i].x` form of the proposal does not parse at
   the tag (`Invalid input <... rels(p)[i].>`), so it is not a form at all.
2. Only error-free forms are rewritten (D2).
3. Window forms use multiplicity merging, not two-dimensional dominance (D5).
4. A build-time step test ships. The generated step kernel moves to a follow-up (D7).
5. The stale text is dropped: change 114 is archived, and native is measured in the same session.

## Goals / Non-Goals

**Goals:**
- Recognize the pairwise, gap and window conjuncts of a path over one recursive relationship.
- Move them out of the post-filter and into the recursive extend, so the path is not tracked.
- Return exactly the rows of enumerate-then-filter, and measure it against native.

**Non-goals:** the generated step kernel, dominance pruning, the use of change 149's ordered
adjacency, and parameter bounds (D7).

## Decisions

### D1. Recognized forms

The forms are written over one relationship property `x`, with `X[k]` standing for
`properties(rels(p), 'x')[k]`. `p` must be `(a)-[*l..u]-(b)` with exactly one recursive
relationship.

- **Pairwise:** `all(i IN range(1, length(p) - 1) WHERE <atoms>)`. The atoms are an `AND` of at
  most one order and at most one gap, each in either operand order:
  - order: `X[i + 1] <op> X[i]`, where `<op>` is `<`, `<=`, `>` or `>=`, and `i + 1` may be
    written `1 + i`;
  - gap: `X[i + 1] - X[i] <op> <INTERVAL literal>`.
- **Window:** `X[length(p)] - X[1] <op> <INTERVAL literal>`, in either operand order.

The forms match on the bound tree, which the binder produces natively:
- `length(p)` is the relationship's `_LENGTH` property;
- `INTERVAL('24 hours')` folds to a literal.

The bound statement keeps native shape: the binder's golden fixtures compare it with native, so
the recognition runs in the planner (`TimeRespectingRewrite`, when `Planner.supportedQuery` reads
the statement). The rewrite removes the recognized conjuncts from the match predicate and records
a `TimeRespectingCondition` on the clause. `PlanBuilder` attaches the condition to the
relationship's `RECURSIVE_EXTEND`.

Every other conjunct keeps native evaluation order. This includes a second pairwise conjunct, a
window over another property, and a parameter or non-literal bound.

### D2. Error-free conjuncts only

The rewrite skips evaluations that could raise, so it takes only conjuncts that cannot raise
(change 135.15's rule):
- comparisons of `TIMESTAMP` or `INT64` values;
- list extracts at positions `1..length(p)`, which are in range when the lower bound is at least 1;
- `TIMESTAMP - TIMESTAMP`, whose difference never fails (`IntervalDefinitions`, "Differences,
  which never fail");
- `INTERVAL` comparisons.

The rewrite declines, keeps the conjuncts and records why in these cases:

| Case | Reason |
|---|---|
| `TRAIL`, `ACYCLIC` | the uniqueness check needs the enumerated path |
| node predicate | path-node masking needs recording |
| lower bound 0 | `X[0]` of a length-0 path |
| property type other than `TIMESTAMP`/`INT64` | not covered |
| gap or window over `INT64` | `INT64` subtraction may overflow |
| a relationship table without the property | not covered |
| the path value read elsewhere | the extend must still track the path |

`EXPLAIN` shows a declined condition on the `RECURSIVE_EXTEND` line as
`timeRespecting=[<property>: … declined: <reason>]`, next to the unchanged `trackPath` and filters.
An applied condition shows as `timeRespecting=[ts: next > prev window < 24:00:00]`.

The last decline repeats until nothing changes: declining one condition can expose another path
use.

### D3. Exact semantics

`WHERE` keeps a row only when its predicate is true, so a path passes only when every conjunct
evaluates to true:

- **Pairwise:** every pair `(X[i], X[i+1])` compares true. A null value makes its pair null, and
  `all` is then not true. With the lower bound at least 1, every edge of a path of length at
  least 2 is in a pair. A null value therefore passes only on a length-1 path, where `range(1, 0)`
  is empty and `all([])` is true.
- **Window:** `X[1]` and `X[len]` are non-null and their difference compares true. A middle value
  is read by no conjunct, so it may be null under a window-only condition. Length 1 compares the
  zero interval.

The search evaluates through the same per-value definitions as the expressions it replaces:
- signed 64-bit comparisons;
- `IntervalMath.timestampDifferenceWord0/Micros` with `IntervalMath.compare`, which is what
  `subtractTimestamps*` and `lessThanInterval` call.

### D4. The search

`graph.TimeRespectingSearch` runs one source at a time on the coordinator, as the walk mode does.
- A level entry is (node, first value, last value, multiplicity, flags), stored as off-heap
  struct-of-arrays scratch leased from the execution governor and grown geometrically.
- A level groups the current entries by node and scans their neighbours in bound batches of the
  vector capacity. The step predicate refines each neighbour batch first.
- Each passing edge is tested against every entry of its parent node. A passing step appends
  (target, first, edge value, multiplicity).
- The next level is heap-sorted by (node, first, last, flags), and equal states merge by adding
  multiplicities, with the checked walk-count overflow.
- At each level from the lower bound, every entry that passes the whole condition is emitted once
  per walk, as the walk mode emits.

Pruning while extending is exact for three reasons:
- the pairwise test of a new edge depends only on the previous edge;
- a null last value never extends under a pairwise condition;
- with an increasing order and an upper-bound window, `last - first` only grows along a passing
  walk, so a prefix that fails the window can never pass it.

In every other combination the window is tested only at emission.

A search from the pattern's right node walks `rels(p)` in reverse. The condition then takes every
comparison and difference with swapped operands (`Condition.reversed`). The backward pattern of the
differential test found this.

### D5. Result forms: multiplicity merging everywhere

Counting, endpoint, `DISTINCT` and existence forms all use the merged multiplicities. The extend
emits the rows of enumerate-then-filter, so every consumer stays exact without any
multiplicity-insensitivity analysis.

Dominance pruning was not built:
- the window forms of c01, c04 and c07 need the two-dimensional rule (scope point 3);
- the pure increasing form needs a consumer analysis proving that multiplicities and lengths are
  not read.

A `LIMIT` above the extend still completes the search early through the existing limit push-down
(test `aLimitStopsTheSearchAtTheLimit`).

### D6. Visibility and safety

- **Profile:**
  - `RECURSIVE_SOURCE_RUNS`, `RECURSIVE_LEVELS`, `FRONTIER_ENTRIES`, `RECURSIVE_EDGES_SCANNED`
    and the `EDGE_STEP_*` counters;
  - new: `TIME_RESPECTING_MERGED_ENTRIES` and `TIME_RESPECTING_REJECTED_STEPS`.
- **Frontier sizes per level:** the JFR `RecursiveLevelEvent`.
- **Memory:** level buffers and scans are leased from the execution's governor in a child scope
  and closed with the search.
- **Allocation:** `TimeRespectingSearchTest.aWarmRunAllocatesNothingPerEntry` shows a warm source
  run's heap independent of a 16× larger frontier. `TimeRespectingSearch` is in the hot-method
  list.
- **Cancellation:** the stop signal is checked per bound batch and neighbour batch.

### D7. Deferred, for a follow-up draft (150.1)

- the generated step kernel (scope point 4: no measured gate yet);
- two-dimensional dominance for existence forms;
- step reads through change 149's ordered adjacency by per-node binary search: the adjacency's scan
  API takes one fixed window per scan, not a per-entry lower bound;
- parameter bounds, `DATE` and `INT32` properties, and `range(2, length(p))` index forms.

### D8. Measurement

`benchmark/harness/remote/gate150.sh` runs on one c7i.4xlarge host, temporal medium, in one
session:
- Ladybug4j:
  - the nine class C queries, interpreted, eager and adaptive, one worker, two forks;
  - the same nine, interpreted with eight workers;
  - the nine controls, interpreted;
- native v0.22.1: the nine queries once, with 600 s fork timeouts.

### Found defect (fixed here)

`ValueWriter.copy` set a validity bit on layouts without one. A list lambda captures every input
column, including the non-nullable internal IDs. The enumerate-then-filter plan of every class C
query then failed in-memory with `IndexOutOfBoundsException` on a `NULL` segment, once a range had
an element.

150.0's AWS runs over native storage completed, so the defect shows only where an ID column is
non-nullable, as in the in-memory test storage (not traced further). The fix marks values valid
only for nullable layouts. `ValueWriterTest` covers it, and the differential oracle
exercises it.

## Risks / Trade-offs

- Multiplicity merging alone may leave existence forms over high-degree data slower than dominance
  would. The gate shows whether it matters.
- The heapsort per level is O(n log n) in entries. Entries are bounded by the time-respecting walk
  prefixes, which the condition already restricts.

## Gate results

AWS, 2026-11-27/28, c7i.4xlarge, temporal medium, `benchmark/harness/remote/gate150.sh`:
- host C, Ladybug4j: one worker on one CPU, two forks per mode, eight workers one fork, controls one
  fork;
- host B, native v0.22.1 (`gate150.sh <tree> medium native`): the same type, the same hour, run in
  parallel to save the native timeouts' hour. Host C also ran native after its Ladybug4j part.
- C1E/C6 disabled; every fork capped at 600 s.

Every checksum is equal across modes, worker counts and native, where native finished.

Native on host C itself, after its Ladybug4j part, gives the same picture: c01 102.0 s and c02
102.5 s (ratio 0.103–0.104); c03 291 ms, c06 575 ms, c09 998 ms (0.071, 0.041, 0.024); lengths
3 and 4 time out at 600 s. The table below uses host B's native.

| Query | interpreted | eager | adaptive | 8 workers | native | interpreted / native |
|---|---|---|---|---|---|---|
| c01 k2 exists | 10,597 ms | 10,494 | 10,556 | 11,049 | 95,400 | 0.111 |
| c02 k2 count | 10,500 | 10,428 | 10,562 | 10,931 | 94,503 | 0.111 |
| c03 k2 endpoints | 20.8 | 19.1 | 24.1 | 24.2 | 264.8 | 0.079 |
| c04 k3 exists | 10,673 | 10,718 | 10,588 | 10,759 | timeout | < 0.018 |
| c05 k3 count | 10,695 | 10,588 | 10,715 | 10,970 | timeout | < 0.018 |
| c06 k3 endpoints | 23.4 | 23.0 | 24.2 | 22.3 | 575.9 | 0.041 |
| c07 k4 exists | 10,956 | 10,836 | 11,016 | 10,880 | timeout | < 0.018 |
| c08 k4 count | 11,036 | 10,901 | 10,877 | 10,962 | timeout | < 0.018 |
| c09 k4 endpoints | 23.4 | 23.2 | 29.4 | 42.6 | 990.4 | 0.024 |

Against 150.0's Q8, before this change:
- the `all(...)` forms timed out at 600 s, at least 6.6× slower than native; they now take 10.5–11 s;
- the endpoint forms took 5.2–9.2 s, 10–21× slower than native; they now take 21–23 ms.

**Readings.**
- The rewrite is an algorithmic win, not a code-generation one: interpreted, eager and adaptive
  are within 2 % of each other.
- The 10.5–11 s of the all-source forms is nearly constant across lengths 2–4. It is about the
  time of the length-2 control (c01_ctl 11.0 s; c04_ctl 22.2 s, c07_ctl 46.5 s). It is therefore
  the per-source walk over every account with the amount predicate, not the time-respecting
  levels. A multi-source search that batches sources per level, as the frontier runtime does, is
  recorded as an input to change 150.1.
- Eight workers do not help. The search runs on the coordinator (D4), as expected.
- Native's lengths 3 and 4 exceed 600 s, so those ratios are upper bounds.
