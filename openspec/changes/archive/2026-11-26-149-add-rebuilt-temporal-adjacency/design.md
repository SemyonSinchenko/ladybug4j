# Design

## Context

See proposal.md (Why) and the spec deltas. The current state, read from the tree on 2026-11-25:

- **Extend read path.**
  - `RelTableScanState.expand` (storage) reads each bound node's contiguous CSR rows
    `[parentStart, parentStart + parentLength)` from the decoded headers.
  - `expandRun` decodes neighbour IDs into `rowScratch` (group-local CSR data rows) and drops
    invisible rows (`CommittedVisibility`) and semi-mask misses.
  - `applyRowFilter` runs the owned predicate stages. `decodeBatch` decodes the projected property
    slots at the surviving rows through `Column.scan(long[] rows, ...)`, which assumes ascending
    positions.
  - No hook narrows a node's list. A time-sorted window is a permuted, non-contiguous set of native
    rows.
- **Owned predicates.** `PhysicalMapper.collectScanPredicates` gives an extend its error-free
  conjuncts (`graph-aware` "only error-free conjuncts move"). `ScanPredicateEstimates` already
  groups ordered comparisons on one property against literals (`rangeGroupKey`,
  `rangeGroupPassFraction`). Relationship ranges come from chunk min/max (`RelTable.valueRange`)
  and are used only to order stages.
- **Derived structures.**
  - Rebuilt node indexes live in `IndexStore` and `IndexSlot` (storage): lazy build under a load
    lock, validation before publication, cancellation, eviction through the `DERIVED`-pool evictor,
    and reader pins (`RebuiltIndexResidency`).
  - `MemoryManager.registerEvictor` accepts several evictors per pool.
  - Rebuilt indexes reach the mapper through `NodeTable.attachIndexStore`; relationship tables
    have no such hook.
- **Workload.**
  - Temporal transfers carry random timestamps over 2024 with Zipf out-degrees: small has 1M edges,
    medium 10M, large 100M.
  - Class A windows: a01 (2 days), a02 (18 days), a03 (69 days), a06 and a08 (31 days), a07 (2 days)
    and a04 (the whole year), each with a `_ctl` control that drops the window.

## Goals / Non-Goals

**Goals:**
- A window inside the data's range reads only its edges, with identical rows and order.
- The structure follows the derived-memory rules of rebuilt indexes and never makes a query fail.
- Measured on AWS against the plain extend and native.

**Non-Goals:** reading a node's edges in property order (`ORDER BY ... LIMIT` per node); class B
pair windows (change 159); concurrent multi-threaded builds.

## Decisions

### D1. Entries are (value, native position), sorted by (value, position); nulls last

Each structure holds, per bound node in the direction's bound table:
- `long[] offsets` (off-heap `LongStore`, one entry per bound node plus one);
- per entry the property's physical value as `long`;
- per entry the edge's native position, the group-local CSR data row as a `long`. Rows may exceed
  the `int` range, and the node group follows from the bound offset.

That makes 16 bytes per edge and 8 per node: about 160 MB per direction for temporal medium. The
neighbour ID is not stored, because it decodes from the native neighbour column at the in-range
positions, as the plain extend decodes it. Values are the physical `long` of `INT64`, `INT32`,
`DATE` and every timestamp unit, so range bounds compare in the column's own unit. The planner
converts literals with the existing `rangeBound` path.

The sort is stable by (value, position) with nulls after every value, which also orders ties by
native adjacency order. A null never satisfies a range conjunct, so nulls are never read through
the structure.

Alternative: also storing neighbour IDs (24 bytes per edge). Rejected, because the plain path
decodes neighbours anyway and the extra 50 % of memory buys only the skipped neighbour decode.

### D2. The read path re-sorts in-range positions ascending; the owned predicates still run

For one bound node and bounds `[lo, hi)`, two binary searches find the entry range. The positions
in that range are copied into the scan's row scratch and sorted ascending with `Arrays.sort(long[],
from, to)` on a reused worker-local array, which allocates nothing. The existing pipeline then
continues unchanged: visibility, semi-mask, neighbour decode, `applyRowFilter` and `decodeBatch`.
Rows therefore keep native adjacency order. `Column.scanStrings` keeps its ascending-position
precondition, and output equals the plain extend (spec "Range-bounded expansion").

The owned range conjunct is not removed. It is still evaluated on in-range edges, so narrowing is a
pure optimization and the window semantics stay with the predicate. Because the conjunct is
error-free, reading only in-range edges may skip raising owned conjuncts written before it
(allowed by `graph-aware` "only error-free conjuncts move").

Alternatives:
- Reading in value order. Rejected: it breaks string-segment decode and adjacency-order
  guarantees.
- A per-node bitmap of in-range rows. Rejected: its cost is the node's whole list again.

### D3. One store per database, slots per (inner table, direction, property), DERIVED evictor

New `TemporalAdjacencyStore` (storage) is opened with the database next to `IndexStore`. It is
registered as a second `DERIVED` evictor and holds `TemporalAdjacencySlot`s keyed by (inner table
ID, direction, property ID).

A slot follows `IndexSlot`'s states: unbuilt, building, resident, or failed with its reason.
- Readers pin with a CAS word, as `RebuiltIndexResidency` does.
- Eviction frees only unpinned slots and puts a slot back to unbuilt with the reason "rebuilt after
  eviction".
- Memory comes from the derived governor through `RebuildMemory` stores, widened to `long`
  lengths, so 100M-edge builds fit.

The store reaches the mapper through `StorageView`, which gets an optional
`temporalAdjacency(innerTableId, direction, propertyId)` lookup, and reaches the scan through
`RelTableSource.scan`'s new optional range argument. In-memory relationship tables
(`InMemoryRelTable`) implement the same contract, so the tests run over both sources.

### D4. Build by the first user, never waited on

- **The build.** The first extend that finds a slot unbuilt claims it with a CAS and builds it on
  its own worker. It reads, for every bound node of every node group in the snapshot, the CSR
  headers and the property column at every committed row through the existing decode path,
  following `accumulateDegreeStatistics`. It then sorts each node's entries, validates offsets,
  counts and position bounds against the snapshot, and publishes.
- **Other requests.** Any other request that finds the slot building reads every edge for that
  execution. The wait limit of the spec is zero. This keeps latency bounded, and no query waits
  on a 100M-edge build.
- **Cancellation.** The building query checks its own cancellation and the database scope every
  4,096 bound nodes. On cancellation or failure it releases every byte, and the slot goes back to
  unbuilt.
- **Cost reporting.** The build time and bytes are reported in the building query's profile.

Alternatives:
- Waiting up to `Limits.INDEX_LOAD_WAIT_MILLIS` like indexes. Rejected for latency.
- A background build thread. Rejected: it needs its own cancellation authority and is not needed
  for the gate.

### D5. Run-time fallback, never a mapping failure

The plan records the choice: the physical extend carries the slot key and the bounds as typed
values. At run time the extend asks the store for a pinned structure once per morsel. If the
answer is no, it reads every edge and its profile records `SCAN` with the reason. The possible
answers are:
- off by option;
- memory denied;
- evicted and now being rebuilt by another query;
- failed.

This differs from primary-key scans, whose planned mode must match at mapping. Here the structure
is only an accelerator of an extend that is complete without it.

### D6. Choice in the physical mapper, threshold on the estimated pass fraction

`PhysicalMapper.extend` has the owned conjuncts. With temporal adjacency `AUTO` or `EAGER`, it
plans the structure for a direction when all four conditions hold:
- the owned conjuncts include at least one ordered comparison (`<`, `<=`, `>`, `>=`, or a `BETWEEN`
  rewritten to them) of one supported property against a literal or a parameter;
- the extend's relationship table stores that direction;
- the property is not `INTERVAL`;
- the estimated pass fraction of the range group is at most `T`, or a bound is a parameter, or no
  estimate exists.

`T` started at 0.5; the gate (task 6) measured it as 1/32 ("Gate results").

`EXPLAIN` prints `adjacency=REBUILT(<property>)` on the extend line. The choice is physical: the
logical plan, estimates and join order do not change, so `graph-aware` "native cost model" is
untouched.

Alternative: a cost model with the build cost. Rejected for this change: the build is paid once per
process and amortizes over queries, and the gate measures steady state and first use separately.

### D7. Option and ablation

`DatabaseOptions.withTemporalAdjacency(TemporalAdjacencyOptions)` takes the mode `OFF`, `AUTO` or
`EAGER`, plus the eager `table.property` list. The default is `AUTO`. The eager list is validated
at open. The benchmark runner gets the engine option `adjacency.temporal=off|auto|eager:<list>`
(perf-harness delta), so change 151 can switch the structure for its ablation.

### D8. Disclosure and accounting

- **Profile metrics.** `QueryProfile` gains per-operator metrics `ADJACENCY_EDGES_SKIPPED`
  (committed edges outside the range) and `ADJACENCY_BUILD_NANOS`, plus a per-operator
  access-path string `adjacency=REBUILT|SCAN(<reason>)`, as `indexMode=` does for
  primary-key scans.
- **Support matrix.** A new `StorageContracts` entry, `TEMPORAL_ADJACENCY`, reports `IMPLEMENTED`
  with the supported types.
- **Memory.** Bytes are accounted under the derived pool's "temporal adjacency" holder.

### D9. Tests

- **Differential.** Each case runs with the structure and with temporal adjacency `OFF`, over
  in-memory tables and the native CSR fixtures, with one worker comparing rows in order and four
  workers comparing multisets. Data covers ties, nulls, deleted edges, parallel edges, both
  directions, empty lists, windows below, inside, above and across the data, inclusive and
  exclusive bounds, every supported type, and parameter bounds.
- **Lifetime and concurrency.**
  - eviction and rebuild under pressure, with pins held;
  - two concurrent first users;
  - cancellation during the build;
  - memory denial, falling back to `SCAN`.
- **Allocation.** Steady-state allocation budget of a range-bounded extend (`allocation` tag).
- **Option and disclosure.** Option validation and `EXPLAIN` and profile disclosure.

### D10. Gate

On one AWS c7i.4xlarge, in one session, run temporal medium a01–a08 with their controls,
interleaved, under three engines: Ladybug4j `adjacency.temporal=off`, Ladybug4j `auto` (after a
warm-up that builds the structure), and native. Separately, measure the first-use build time and
bytes on medium and large.

The structure is kept, with default `AUTO`, if both hold:
- the narrow windows (a01, a07) improve beyond the noise rule;
- no control and no wide window (a04) regresses beyond it.

Otherwise the default becomes `OFF`, and the spec delta changes in this change. Numbers and the
measured `T` go into "Gate results" below.

### Apply notes (groups 1-2)

- **D2 sort.** On JDK 25, `Arrays.sort(long[], from, to)` allocates: its run merge takes an `int[127]`
  plus a merge buffer, about 540 B per hub batch. `TemporalAdjacency.sortAscending` is a small
  in-place sort that skips positions already ascending. Range-bounded batches allocate the same
  1,112 B per batch as plain batches.
- **Scratch cap.** A node with more than 16,384 in-range edges reads its whole CSR list, which
  caps the worker scratch at 128 KiB, below G1's humongous size. Rows do not change.
- **Nulls.** A null entry stores `Long.MAX_VALUE` with bit 62 set on its position, so the stable
  sort puts nulls last in native order without a bitmap.
- **Memory denial.**
  - Denial is permanent until the store closes, as with `IndexSlot`. The build retries once after
    evicting this store's idle structures, and never evicts rebuilt indexes.
  - A format error marks the slot failed and fails the building query.
  - Cancellation and other transient errors release every byte and return the slot to unbuilt.
- **Read checks.** Positions are checked against each node's CSR list on read. A structure that
  does not match the file fails as a native-format error.
- **Neighbour decode.** Neighbour IDs decode with one codec call per run of consecutive positions.
  This is a tuning point for the gate.
- **Profile text.** Morsels of one extend that took different access paths are joined with `|`,
  for example `SCAN(being built by another query)|REBUILT`.
- **Support entries.** `StorageContractsTest` requires a support entry per public storage type,
  so `StorageContracts` has five entries: `TEMPORAL_ADJACENCY`, `_BOUNDS`, `_KEY`, `_STORE` and
  `_WINDOW`.

### Apply notes (group 3)

- **Option.** `TemporalAdjacencyOptions` lives in `main` next to `DatabaseOptions`. An eager name
  builds every inner table of the group that stores the property, in each stored direction. An
  eager build that the derived pool denies does not fail the open: its extends fall back with the
  disclosed reason. Names compare case-insensitively, as catalog names do.
- **Store visibility.** `StorageView` carries the store as an optional fourth component. The
  mapper plans only when the store exists and is enabled, so `OFF` plans nothing and the explain
  line shows no adjacency.
- **`INT32`.** The binder compares an `INT32` property with an integer literal or parameter
  through `CAST(property, INT64)`. The mapper accepts exactly that widening cast, which is exact
  and keeps the order, and compares the bounds in `INT64`. No other cast qualifies.
- **Several properties.** When owned windows exist on more than one property, the property with
  the smallest estimate is chosen; a window without an estimate ranks last.
- **Parameters.** Parameter bounds resolve when the worker's extend state opens, from the
  execution's parameter values. A null value, or a value outside the planned constant forms, leaves
  its side open. The owned conjunct still decides each edge, so no row changes.

### Apply notes (per-node narrowing rule, local measurement)

A laptop attribution on temporal `small` (JFR, 1.35 GHz throttled CPU, ratios only) found the
narrowed read costing about ten times a plain read per in-range edge. a02 keeps about one edge per
bound node, so the per-node fixed cost dominates: two binary searches, the position sort, and one
codec call per scattered row against one contiguous call. Medians against `OFF`:
- a01 (0.5 % of edges): 0.71-0.87;
- a02 (5 %): 1.13;
- a03 (19 %): 1.24.

`TemporalAdjacencyWindow.beginNode` therefore narrows a node only when its list has at least
`MIN_NARROWED_LIST` = 64 edges and at most one in `MAX_KEPT_SHARE_DIVISOR` = 8 of them are in range.
Every other node reads its whole list, filtered by the owned predicates. Both conditions are exact
per-node facts. With the rule:
- a01: 0.79-0.87;
- a02: 1.02-1.04;
- a03: 1.01.

Tests narrow every node through the package-private window constructor (`0`, `1`). The native-CSR
delta's decode clause applies to narrowed nodes. The planner threshold `T` = 0.5 stays until the
gate.

## Risks / Trade-offs

- [Memory: 160 MB per direction on medium, 1.6 GB on large] → Accounted in `DERIVED`, evictable,
  and denied builds fall back.
- [The first query that uses a window pays the build] → Reported in its profile and measured
  separately. `EAGER` moves it to open.
- [Re-sorting positions costs O(k log k) per node] → k is the in-range count. Wide windows fall
  under the threshold rule.
- [Weak estimates from chunk min/max] → Only gate the choice. A wrong choice costs the
  binary-search overhead, never correctness.
- [Two builds in one process for both directions] → One per stored direction actually used.

## Gate results

AWS, 2026-11-26, c7i.4xlarge, `benchmark/harness/remote/gate149.sh`:
- one worker on one CPU, C1E/C6 disabled;
- interpreted and eager, two forks per round;
- rounds `off`, `auto`, `auto`, `off`, then native v0.22.1 once.

Ratios are medians of the warm fork medians. `auto`/`off` is in the same session; native is
from the same host and session. Every checksum is equal across `off`, `auto` and native.

**Noise.** Between the two `off` rounds, the drift is a median of 1 % and at most 5 % per cell.
The exception is a06 control interpreted in session 1, at 15 %, which is labelled noisy. The
acceptance rule: a ratio counts as a change only beyond the kit's 5 % spread
(`session.noise.spread`).

**Session 1, with the planning threshold `T` = 0.5 and the per-node rule's divisor of 8.** Hosts
A (a01–a04) and B (a05–a08), medium:

| Query | `auto`/`off` interpreted | `auto`/`off` eager | `auto`/native |
|---|---|---|---|
| a01 (2 days, about 0.5 % of edges) | 0.775 | 0.796 | 0.42–0.44 |
| a02 (18 days, about 10 %) | **1.168** | **1.211** | 0.63–0.64 |
| a03 (50 %) | 1.023 | 1.026 | 0.30–0.33 |
| a04 | 0.997 | 1.013 | 0.23–0.25 |
| a05 | 0.998 | 0.993 | 0.74–1.10 |
| a06 (31 days) | 1.024 | 1.020 | 0.27–0.46 |
| a07 (2 days) | 0.712 | 0.799 | 0.37–0.41 |
| a08 (31 days) | 1.025 | 1.031 | 0.42–0.52 |
| controls | 0.977–1.014 | 0.993–1.008 | — |

a02 regressed beyond the noise rule. Windows that keep about 10 % of a long list still took the
narrowed path, and its per-row cost (scattered decode calls) exceeds the plain contiguous read.
The 31-day windows were mostly rejected per node, but still paid the per-node search.

**Large (host C), session 1:**

| Query | `auto`/`off` interpreted | `auto`/`off` eager | `auto`/native |
|---|---|---|---|
| a01 | 0.769 | 0.694 | 0.38–0.40 |
| a07 | 0.718 | 0.797 | 0.35–0.38 |
| controls | 0.993–1.001 | 0.997–1.002 | — |

**Measured threshold.** `T` = 1/32 (`PhysicalMapper.TEMPORAL_ADJACENCY_MAX_PASS_FRACTION`), and
the per-node rule's divisor is 32 (`TemporalAdjacencyWindow.MAX_KEPT_SHARE_DIVISOR`). A window
of 0.5 % wins and a window of 10 % loses, so the cut lies between them, with margin on both
sides. Both thresholds are the same rule: the planner's applies to the estimate, the per-node one
to the exact list share, which also covers parameter bounds and missing estimates.

**Session 2 (confirmation), with `T` = 1/32 and divisor 32.** Host A, medium, a01, a02, a06, a07
and a08 with their controls:

| Query | `auto`/`off` interpreted | `auto`/`off` eager | `auto`/native |
|---|---|---|---|
| a01 | 0.782 | 0.838 | 0.42–0.45 |
| a02 | 1.018 | 0.992 | 0.52–0.55 |
| a06 | 1.010 | 1.004 | 0.27–0.45 |
| a07 | 0.800 | 0.835 | 0.39–0.43 |
| a08 | 1.008 | 1.005 | 0.40–0.51 |
| controls | 1.003–1.013 | 0.992–1.008 | — |

**First use.** The first execution builds the structure in line (D4):

| Scale | Cold first execution, a01/a07 | Structure (`DERIVED` high water) | Peak RSS | Break-even |
|---|---|---|---|---|
| medium (10M edges) | +1.1–1.8 s | 169 MB | 448 → 634 MB | about 40 warm executions |
| large (100M edges) | +12.5–12.9 s | 1.69 GB, about 17 B per edge | 1.86 → 3.55 GB | about 40 warm executions |

**Decision.** The narrow windows a01 and a07 improve by 16–31 % at medium and large, and nothing
else moves beyond the noise rule with `T` = 1/32. The default stays `AUTO`; the spec deltas are
unchanged. The cold build cost is disclosed through `ADJACENCY_BUILD_NANOS`. It is the reason
`EAGER` exists for databases opened for a long session.
