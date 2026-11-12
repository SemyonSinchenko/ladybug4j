# Design

## Context

Change 117 (P2) left native's two count-chain rewrites as placeholder sub-rules of
`CountRelTableOptimizer`. Change 124.1 measured LSQB q1 (1,477x) and q9 (842x) against native,
where these rewrites run. This change ports both rewrites and their operators. Native source
citations are to tag `v0.22.1` under `ladybug/`.

Ladybug4j's `COUNT_REL_TABLE` is a logical rewrite only: the physical mapper rejects it with
`LBJ-processor-count-rel-table`. That stays as it is. The two chain operators get real physical
operators.

## Native facts (task 1.1)

### Pass order and transaction gate

`CountRelTableOptimizer::visitAggregateReplace` (`src/optimizer/count_rel_table_optimizer.cpp:1150`)
tries `tryRewriteAntiEdgeChainCount`, then `tryRewriteExtendChainCount`, then the reachable,
grouped-reachable, sorted-offset, active-bound and basic `canOptimize` rewrites. Both chain
rewrites decline inside a write transaction (`:100`, `:651`). Ladybug4j is read-only, so the gate
never fires. The pass runs in the first `CountRelTableOptimizer` slot. That slot comes before
filter and projection push-down, so filters are still `FILTER` operators and scans have no
pushed predicates yet.

### Extend chain match (`tryRewriteExtendChainCount`, `:628-851`)

- The aggregate has no keys and no dependent keys. It has exactly one aggregate, which is a
  non-distinct `COUNT_STAR` with no children (`:632-648`).
- Below the aggregate, only these operators may appear (`:656-711`):
  - `PROJECTION`, whose expressions are not inspected;
  - `SCAN_NODE_TABLE`, which must not be a primary-key scan and must not have property
    predicates;
  - `EXTEND` / `PACKED_EXTEND`;
  - an `INNER` `HASH_JOIN` with exactly one condition. Both sides of the condition must be the
    internal ID of the same variable.

  Any other operator declines the rewrite, filters included.
- The chain needs at least two extends (`:715`). A single hop is left to `COUNT_REL_TABLE`.
- Each extend must meet four conditions (`:731-756`):
  - it is `NON_RECURSIVE` and not `BOTH`;
  - its relationship has exactly one rel group entry, native storage, and no scan function;
  - its bound and neighbour nodes each have exactly one table and are not multi-labelled;
  - both node tables are native.
- The extends must form a simple path (`:757-807`):
  - every node has degree at most 2;
  - `#edges == #nodes - 1`;
  - a walk from a degree-1 endpoint uses every edge.
- Hop direction (`:811-845`): the walk order fixes from-node `x` and to-node `y` for each hop.
  The scan direction is `FWD` when `x` is the relationship's source side, and `BWD` otherwise.
  A hop keeps every rel entry info whose (from, to) table pair equals (`x`, `y`). Without such an
  info, the rewrite declines.
- Properties of scans and extends are not checked. Any projected property has to sit below a
  keyless `COUNT(*)`, so it cannot change the count.

### Extend chain operator (`CountExtendChain`, `src/processor/operator/scan/count_extend_chain.cpp`)

- `c_0[v] = 1` for every offset of the first from-table, over the full node-group grid
  (`:150-158`).
- `c_{j+1}[w] += c_j[v]` for every visible row `(v, w)` of hop `j`, scanned in the hop's scan
  direction (`:67-104`, `:160-189`).
- The last hop adds `c_{N-1}[u] * childCount(u)` to the total instead of materializing
  `c_N` (`:66-89`).
- Multi-edges count once per visible CSR row. A self-loop row `(v, v)` is one row. An empty hop
  gives 0.
- Every rel table iterates offsets `[0, (groups-1)*NODE_GROUP_SIZE + rowsInLastGroup)`
  (`:13-20`). That is the committed offset space, deleted rows included. Deleted offsets carry no
  visible edges.
- Counts are `int64_t`, added and multiplied without overflow checks (`:80`, `:86`, `:102`).
- The result is one row with the count, as `INT64` or `INT128` by the output type (`:194-205`).
  There is never a null, and an empty graph gives `0`.
- The operator is a single-threaded source: `isParallel()` is false (`count_extend_chain.h:69`).
- EXPLAIN prints `COUNT_EXTEND_CHAIN` with `Tables: <rel names in hop order>, Hops: <n>`
  (`logical_count_extend_chain.h:39-50`).

### Anti-edge chain match (`tryRewriteAntiEdgeChainCount`, `:70-626`)

- The aggregate condition is the same as for the extend chain (`:83-99`).
- Below the aggregate, only these operators may appear (`:103-139`): `PROJECTION`, plain or
  unfiltered `SCAN_NODE_TABLE`, `EXTEND`, `HASH_JOIN`, and `FILTER`.
- The plan needs exactly one `MARK` join, one or two inner joins, and at least four extends
  (`:146-180`). With two inner joins, the one that contains the mark join is the top join, and
  the other is a bushy "triangle" join inside the mark probe. The top join has one key
  (`:181-184`).
- Exactly one filter is `NOT(mark)` (`:186-204`). Every other filter must be `NOT_EQUALS`
  between two internal-ID properties (`:207-220`).
- The mark keys are two distinct internal IDs (`:234-247`). One mark child, below projections,
  must meet three conditions (`:248-283`):
  - it is an extend whose endpoints are the two keys;
  - its relationship has a single, native rel group entry;
  - it sits over a node scan.

  That extend is the anti-edge. Native takes its `ExtendDirection` unchanged, and names
  `keyNames[0]` `n0` and `keyNames[1]` `n2`.
- The prefix is the other mark child (`:285-470`). It is either a linear chain or the bushy
  join on the middle node. In both shapes, exactly two extends of the anti rel group share the
  middle node `n1` as an endpoint, and their other endpoints are `n0` and `n2`. Above them, only
  `NOT_EQUALS(n0._ID, n2._ID)` filters may sit. Native records each extend's `ExtendDirection`
  for `n0` and for `n2`.
- The suffix is the top join child that does not contain the anti filter (`:472-575`). It is a
  linear chain of non-`BOTH` extends over a scan of the top key node. The chain is walked
  outwards from that node. Each hop takes the group's `getRelEntryInfos()[0]` and declines unless
  that info's table pair matches the hop's node tables.
- `n0`, `n1` and `n2` are single-table nodes of one native table (`:578-592`).
- `hasNotEquals` is passed as `true` whether or not an ID inequality was seen (`:597`).

### Anti-edge chain operator (`CountAntiEdgeChain`, `src/processor/operator/scan/count_anti_edge_chain.cpp`)

- `D[v]` is the number of suffix paths that start at `v`. It is computed backwards: the far end
  holds ones, and `B_k[v] += B_{k+1}[w]` over the rows of hop `k`, keyed by `v` (`:149-183`).
- `outAdj` and `inAdj` are in-memory CSR copies of the anti rel's FWD and BWD rows over the mid
  table (`:195-226`). A `BOTH` direction enumerates the FWD rows, then the BWD rows, without
  deduplication.
- `T = Σ_{n1} deg_{n0Dir}(n1) · Σ_{n2 ∈ list_{n2Dir}(n1)} D[n2]` (`:245-263`).
- `S = Σ_{n1} Σ_p mult_{n2Dir}(n1, p) · mult_{n0Dir}(n1, p) · D[p]`. These are the tuples with
  `n0 = n2`, subtracted when `hasNotEquals` is set (`:265-297`).
- `A`: for each `n2` with `D[n2] > 0`, every distinct anti-edge partner `n0` subtracts
  `numPaths(n0, n2) · D[n2]` (`:299-363`). `numPaths` counts the middle nodes that reach both
  ends. The mark is a boolean per `(n0, n2)` pair, so partners are deduplicated.
- The result is `T - S - A` as one `INT64` row (`:365-372`), with no overflow checks. The
  operator is single-threaded.
- EXPLAIN prints `COUNT_ANTI_EDGE_CHAIN` with `Anti-edge rel: <name>, suffix hops: <n>`
  (`logical_count_anti_edge_chain.h:24-26`).

### Native captures at LSQB SF1 (`sf1.lbdb`, released `lbug` 0.22.1)

| Query | Native plan | Count |
|---|---|---|
| q1 | `COUNT_EXTEND_CHAIN` (7 hops) | 221,636,419 |
| q9 | `COUNT_ANTI_EDGE_CHAIN` (`Person_knows_Person`, 1 suffix hop) | 1,596,153,418 |
| q1 with `WHERE p.PersonId > 100` on the middle `Person` | `FILTER` over a scan, chain of `SCAN_REL_TABLE`, `AGGREGATE` | not run |
| q9 with `AND tag.TagId > 100` | `FILTER` over `SCAN_NODE_TABLE(Tag)`, mark join, `AGGREGATE` | not run |

The negative q9 shape loses its top inner join: the planner starts from the filtered `Tag`
scan. Native would also decline it on the filter, which is not an ID inequality.

## Decisions

### D1 Matching follows native, with three corrections

The Java pass ports both match procedures over the Ladybug4j logical operators (`Extend`,
`ScanNodeTable`, `HashJoin`, `Filter`, `Projection`). An `Extend` or a scan with pushed
predicates declines, because a pushed predicate is a filter. A hash join with value conditions
also declines. Three native behaviors are corrected:

1. **Anti-edge endpoints.** Native names `n0` and `n2` by mark-key order. It reads the anti-edge
   direction as if the extend's bound node were `n0`. Ladybug4j instead takes `n2` to be the
   top-join key node, which must be one of the mark keys, and `n0` to be the other key. It reads
   every direction relative to the named node: hop directions from `n1`, and the anti-edge
   direction from `n0`. On q9 both readings agree.
2. **ID inequality required.** Native always subtracts `S`, even when no `id(n0) <> id(n2)`
   filter exists. The Ladybug4j rewrite requires at least one such filter, and every filter other
   than the anti filter must be one. Without it, the rewrite declines.
3. **Self-loop anti-edges.** When the inequality holds, `A` skips the partner `n0 == n2`. Native
   subtracts the tuples `(p, x, p)` twice, once in `S` and once in `A`, when the anti rel has a
   self-loop on `p`. Native's unrewritten plan counts them once, and that is the query's
   semantics. The divergence needs a self-loop in the anti relationship. LSQB's
   `Person_knows_Person` has none, so q9 is unaffected.

A fourth difference widens the match rather than correcting a count. Native requires the
suffix's node scan to be `n2`'s. Ladybug4j accepts a suffix stack scanned from either end and
walks it as a path from `n2`. The count is the same; see Verification.

The suffix hop takes the info whose table pair matches, not `infos[0]`. In a rel group, a table
pair occurs at most once, so a hop has exactly one relationship table. Native's
`CountChainHop.relScans` list therefore always has one entry. Ladybug4j stores one relationship
table per hop.

### D2 Logical operators

`LogicalOperator.CountExtendChain` and `LogicalOperator.CountAntiEdgeChain` are leaves. They hold
three things:

- the hop specification: relationship table ID, scan direction, from and to node table IDs,
  and relationship name;
- the replaced relationships and nodes, as `CountRelTable` does, so the plan validator still sees
  the pattern covered;
- the count expression.

The anti-edge chain also holds the predicates it absorbs: the `NOT(mark)` conjunct and the ID
inequalities. The validator therefore counts them as applied. Both schemas are one single-state
group holding the count expression, as for `COUNT_REL_TABLE`. Explain prints the count
expression.

### D3 Extend chain: backward suffix counts, parallel by source offsets

Native propagates forward. Ladybug4j propagates backward, as native's own anti-edge suffix does:

- `B_N[w] = 1` over the far table;
- `B_j[v] = Σ B_{j+1}[w]` over the visible rows `(v, w)` of hop `j`, scanned in native's
  direction for that hop and keyed by the from-node `v`;
- `count = Σ_v B_0[v]`.

Every hop then writes only `B_j[v]` for the bound offsets `v` it scans. Morsels are ranges of
2,048 from-table offsets, taken from a per-hop cursor, and the workers' writes never overlap.
There is no atomic per edge, no partitioning, and no private vector per worker. The last hop
does not materialize `B_0`: each worker adds its partial sum, and the coordinator merges the
sums. The hop with `j = N-1` reads no vector, because `B_N` is all ones, so it adds each served
parent's child count.

The count is the same walk count native computes. Only the order of the additions changes, and
the arithmetic is exact. The operator scans the same relationship directions as native, so it
needs nothing the native operator does not.

The operator is an `IterativeSink` driven through `LevelRunner`, with one level per hop. A
level of one morsel runs inline on the coordinator. Larger levels are dispatched as scheduler
jobs, as the iterative-pipeline requirements ask. The run join gives happens-before between hops.
Stop checks run before each level, once per morsel, and once per neighbour batch. When the operator finishes, it writes one row into a
leased `RowBuffer`. A `FactorizedTableScan` then feeds that row to the plan's next pipeline, as
`RecursiveExtend` does.

### D4 Vectors and memory

The operator holds at most two count vectors at a time, `B_{j+1}` and `B_j`. Each vector has 8
bytes per node offset of its table's `cardinality()`, which is the committed offset space with
deleted rows included. Each is leased through `ScratchBuffers.allocate` from the execution's
governor, which draws on the database memory manager. A vector is released as soon as the next
hop has consumed it. The scans and bound batches are opened once per worker and hop.

### D5 Overflow and bounds

Counts are non-negative. A sum of two values below 2^63 wraps negative exactly when it
overflows, so each add ORs its result into a worker-local sign accumulator. The accumulator is
checked after every batch. A multiply by a child count uses `Math.multiplyHigh`, once per parent,
not per edge. Overflow fails with `AggregateOverflowException("count overflow: ...")`, which
matches the existing aggregate's behavior for counts outside the signed 64-bit range. Native
wraps silently instead.

Before a neighbour offset indexes a vector, it is compared against the target table's
cardinality. The input is hostile, so an out-of-range offset fails the query deterministically.

### D6 Anti-edge chain execution

The anti-edge operator is also an `IterativeSink`. `D` comes from the same parallel backward
routine as D3. The anti rel's FWD and BWD rows over the mid table become two leased CSR copies
(offsets and neighbours), in one pass each. `RelTableSource.count` sizes each copy exactly
before the pass. Together, the two copies and the `T`, `S` and `A` arithmetic form one level. It runs inline when
the mid table is one morsel. Otherwise it runs as one dispatched job that the coordinator awaits.
The arithmetic makes one pass over the mid table, with leased stamp arrays as in native, and
applies the D1 correction. At q9 scale, native
spends 85 ms single-threaded, so parallelizing the arithmetic is left to a measured need.

### D7 Trace

When a rewrite applies, the pass reports `COUNT_EXTEND_CHAIN of <n> hops` or
`COUNT_ANTI_EDGE_CHAIN of <rel> with <n> suffix hops`. When a keyless `COUNT(*)` keeps its
aggregate, the trace names the condition that declined each chain rewrite that the plan's shape
reaches:

- the extend chain, when the input holds at least two extends;
- the anti-edge chain, when it holds a negated mark join.

A filter is named by its predicate, for example
`COUNT_EXTEND_CHAIN declined, the filter GREATER_THAN(p.PersonId,100) is in the chain`. The
anti-edge check classifies filters before join structure, so a property filter is the reason
reported even when the plan's joins also do not match.

### D8 Placeholders and support matrix

The `CountRelTableOptimizer` entry stays `PARTIAL`. Its placeholder sub-rules lose
`anti-edge count` and `extend-chain count`. Reachable, active-bound, sorted-offset, constant
`SUM` and degree top-k remain.

The proposal says the operator entries for the two operators "move from placeholder to
implemented", but `support-matrix.json` has no processor entry for either operator. This change
adds two `IMPLEMENTED` processor entries, `CountExtendChain` and `CountAntiEdgeChain`. The
optimizer pass entry changes its scope text.

### D9 Reuse within an execution, not across executions (task 2.2)

The count vectors are leased per execution and reused across hops; they are not cached across
executions of a prepared statement. Caching would conflict with the memory contract:

- a prepared plan is immutable (`IMMUTABLE_PLAN`);
- data-sized memory is leased per execution under the query scope;
- `AGENTS.md` forbids storing a `MemorySegment` or lease in caches.

It would also save little. Every execution must zero its vectors anyway, so caching would remove
only the allocation and the arena close.

Change 124.8 does not change this. Its execution region is one arena per execution. Buffers of
1 MiB or more stay outside the region, and data-sized count vectors are that large. Reusing
chunks across executions is that change's deferred follow-up (its design D9). It would be a pool
at the governor level, so it would serve every operator without any change here.

The maintainer accepted this reading of task 2.2 on 2026-11-12, and the task text says so.
`CountChainAllocationTest` asserts three things:

- with eight times the edges, a warmed execution adds no more than 128 bytes per extra neighbour
  batch;
- every warmed execution leases the same number of native owners, whatever the edge count;
- the governor is back at zero after every execution.

## Verification

LSQB SF1 correctness (task 4.1) was run once per query through `Database` on `sf1.lbdb`, on
the maintainer's laptop with 12 workers. These are correctness runs, not measurements.

| Query | Ladybug4j plan | Ladybug4j count | Native count |
|---|---|---|---|
| q1 | `COUNT_EXTEND_CHAIN`, 7 hops | 221,636,419 | 221,636,419 |
| q9 | `COUNT_ANTI_EDGE_CHAIN`, `Person_knows_Person`, 1 suffix hop | 1,596,153,418 | 1,596,153,418 |

The in-memory tests compare every rewritten count with the count of the same query planned
without the rewrite, at one and three workers. They cover:

- the hand graphs;
- a 7,000-node graph with several morsels per hop;
- random graphs for each direction variant of the anti-edge shape (`BOTH`, a reversed prefix
  hop, a reversed negated edge, and a suffix over the same relationship).

The anti-edge hand graph has a self-loop and the negated edge in both directions. Its count is
5. Native's arithmetic would give 3 there, because of the double subtraction that D1 corrects.

On the small hand graph, the statistics-driven join order scanned the q9 suffix from its far end
(`t`) instead of from `n2`. Native's suffix parse requires the scan to be `n2`'s. Ladybug4j walks
the suffix as a path from `n2`, whichever end the planner scans. The path, and therefore the
count, is the same. This extends D1. On SF1, the plan has native's shape.

## Archive

Archived on 2026-11-12. The two MODIFIED deltas were synced into `optimizer/graph-aware` and
`processor/pipeline-runtime`. Syncing pushed the "Direct relationship count" text over the
500-character limit, so it was shortened in both places. Its last sentence said that degree and
reachable count rewrites are placeholders; that status is still recorded in the support matrix's
placeholder sub-rules. Strict spec validation reports only warnings that existed before this
change.
