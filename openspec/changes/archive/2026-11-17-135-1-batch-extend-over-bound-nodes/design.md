# Design

## Context

Change 135 session report, "Where the time goes", item 5, and the thesis tables. Hash grouping,
analysed together, moved to change 135.3; the pushed predicate (E3) to change 135.2. Diagnostic
recordings for the typed `extend` and `group` queries (per query: JIT recording with compilation
log, async-profiler CPU, native `PROFILE` and `perf record`) and per-shape `perf stat` are listed
in the session's diagnostic index. The offline analysis started on 2026-11-17 is summarised in
D1 when it completes.

## Decisions

### D1. Attribution

Per edge (extend) and per input row (group): the Ladybug4j steady-state CPU samples of the query
threads, split by operator and by function inside the operator, against native's per-operator
times and flat profile for the same query; the inlining trees of the hot loops from the compilation
logs; the instruction counts per edge and per row where `perf stat` is available. Result: a ranked
list of causes, each with its share and the code it points to.

**Offline analysis (2026-11-17).** Extension loses per bound node, not per edge. Native takes up
to 2,048 bound nodes per call, decodes the relationship rows of many of them in one pass and
serves each node as a selection range over the decoded block (`csr_node_group.cpp` `refillCache`
and `tryScanCachedTuples`, `scan_rel_table.cpp:283-326`). Ladybug4j flattens the bound side to one
node per call and decodes and re-validates that node's rows each time.

| Unit (AWS, 1 worker, warm medians) | Native | Ladybug4j interpreted |
|---|---|---|
| Typed `extend`, per bound node | 74 ns | about 420 ns (`es-extend` 1,440 ns) |
| Fan-out ladder, per bound node | 58-67 ns | 229-356 ns |

Inferred, not counted (no per-query instruction counter in the recordings): about 5,900
instructions per bound node. Eager does not help because the generated
region covers only the count above the extend; the extend is interpreted in both modes.

Ranked causes (shares of the query threads' samples on AWS; savings inferred, they overlap):

| Cause | Share | Code | Fix direction | Inferred saving |
|---|---|---|---|---|
| E1 per-bound-node decode of the node's rows (neighbour IDs and property column, each with column, codec, page-pin and validity setup) | about 37 % | `RelTableScanState.java:593,880,965`, `Column.java:1165,1950` | a decoded row window across bound nodes; each node served as a slice and selection of it (no copy, no compaction, the page-pin window rule unchanged) | 100-140 ns per node |
| E2 per-batch bookkeeping paid per bound node (separate flatten, per-node init, chunk reset, view re-validation, packed-slice publish, profile counters, the aggregate's per-batch path) | about 37 % (67 % for count) | `ScanRelTable`, `common/vector` | the scan takes the whole bound batch and flattens in place as native does; validation once per bound batch | 80-110 ns per node |
| E3 the pushed predicate evaluated on each node's two-row batch | about 26 % | filter region over the extend output | change 135.2: once per window, as an extend-step kernel | 70-90 ns per node |
| E4 UTF-8 offsets zeroed to capacity on every reset, twice per batch | 46.6 % of `es-extend`; 35 % of LDBC SF1 q17 | `ValueVector.java:2602` | a written-offsets end, as validity has | about -45 % on `es-extend` |
| E5 three passes per edge at degree 1024 | about 1.3 ns per edge (laptop) | `RelTableScanState.expandRun` | a fast path without visibility tracking or mask | small |

E1-E3 together are native's model; a rough inferred target for typed `extend` is 2-2.5x native.
Below native per bound node would need multi-parent output batches (change 129 D4's follow-up),
which this change does not propose.

Data gaps: no per-query instruction counts (the container has no hardware counters, the session's
`perf stat` covers whole runs); the types-medium and types-large interpreted CPU profiles were
being re-recorded and the analysis used the per-shape profiles and types-large eager (they agree
within about one point); the fan-out attribution comes from one laptop run with a 40-50 s
warm-up, and the AWS degree-1024 sum and filter cells look not steady; native operator shares come
from the flat profile because `PROFILE` timers inflate them; whether every downstream operator
accepts a non-zero vector base offset, which E1's no-copy serving needs, is unchecked.

Full analysis: `.agents-memory/135/analysis/extend-group.md` (scratch, not authoritative).

**Working choice while the maintainer is away (2026-11-17, task 1.2 still open):** the maintainer
asked to continue with the next change; the agent proceeds with E1, E2 and E5, which conflict with
no archived decision, keeps E4 out until the maintainer decides (below), and uses the analysis'
suggested targets as provisional. The maintainer may change all three.

**Open for the maintainer (task 1.2):**
- E4 conflicts with archived results: change 132's offsets dirty end (X1) made q17 2.15x slower
  and was reverted, and change 132.1's lazy offset tails measured neutral (t1 1.006, q17 1.03) and
  were reverted. The new recordings put the reset at 46.6 % of `es-extend`. Whether E4 is in scope,
  and how it differs from X1 and 132.1, is the maintainer's decision.
- The targets: the analysis suggests typed `extend` at most 3x native, `es-extend` at most 4x, the
  fan-out ladder per bound node at most 2.5x (with change 135.2's predicate step on top).

### D2. Steps and their gate

Steps E1, E2, E5 (and E4 if chosen). Each becomes one step, applied and measured separately on AWS against HEAD in the same
session (fan-out ladder and typed `medium` and `large` `extend`, 1 and 4 workers,
long warm-up per change 135's warm-up finding), with an allocation-budget test for any hot path it
touches. A step is kept when it lowers the median time of its target shape by more than the noise
rule and changes no result; otherwise it is reverted and recorded.

### D3. Acceptance of the change

The change reports, per shape, Ladybug4j / native before and after, and instructions per bound
node and per edge before and after. Target set by the maintainer after D1.

### D4. Implementation plan (2026-11-17)

Code study before implementation found that the decoded window already exists: with an unflat
bound batch, `RelTableScanState.next` (`:432-528`) decodes headers once, sorts bound nodes by
offset, packs the lists of many parents into one validated batch of up to 2,048 children, decodes
neighbour IDs and properties once per batch, runs the error-free scan predicates once per batch
and resumes hub lists. Ladybug4j loses it because the planner places an explicit `FLATTEN` below
the extend (`OperatorSchemas.java:74-82`, mapped at `PhysicalMapper.java:971-979`), so
`ScanRelTable` calls `init` once per bound node. Native has no flatten there
(`LogicalExtend::getGroupsPosToFlatten` returns `{}`), sorts unsorted bound batches by offset
(`rel_table.cpp:250-263`) and serves each node with `setRange` and `setNodeIDVectorToFlat`
(`csr_node_group.cpp:44-85`). Downstream batches stay single-parent, so this is not change 124.12
D4's rejected multi-parent model.

Serving a node: as a range selection `ALL(start, n)` over the batch's vectors (S1), not by
shifting each vector's base (S2), which `common/vector-memory` ("unused bits beyond the logical
capacity or exposed value count MUST be zero", spec line 43) and `ArrowVectorView`'s tail check
forbid.

Steps, each a separate measured and revertible unit:

1. **Range selection on a chunk** (prerequisite): `SelectionVector.declareRange`,
   `DataChunkState.selectRange`, `DataChunk.selectRange`; `SavedSelection.restore` keeps the
   `ALL(start, count)` form (today it rewrites it as INDEXED, which breaks
   `processor/pipeline-runtime` "The restore keeps the input's selection form", spec line 627 -
   a latent defect no production producer has hit yet); `SelectionEdits` keeps the range form;
   a conformance test runs every streaming operator and sink on `ALL(s, n)` against a dense copy.
2. **In-place flatten of the bound group inside `ScanRelTable`** (E2a): the physical mapper fuses
   a logical `Flatten` of the bound group directly below an extend; `ScanRelTable` flattens per
   node with Flatten's own protocol and restores the bound selection before pulling.
3. **One storage batch per window, each node served as a range** (E1a and the rest of E2):
   single-table single-direction extends capture the whole bound batch once
   (`BoundCapture { STRICT, MATCHING_NON_NULL }`), call storage `next` once per window and serve
   each parent with `boundChunk.setFlatSingleValue`, `output.selectRange` and a single-parent
   packed descriptor. The window is the output chunk's own vectors: no new buffer, lease, copy or
   compaction; page pins keep change 129.2's window rule.
4. **Per-edge fast path** (E5) in `RelTableScanState.expandRun` when no visibility tracking or
   mask applies.
5. **Native span refill** (E1b, optional, later): decoding gap rows across lists needs a
   redefinition of what is validated and counted; not in the first cut.

**Escalated to the maintainer before steps 2 and 3 (AGENTS.md "Stop on contradiction"):**
- `planner/logical-query/spec.md:393` "Every flat transition SHALL be an explicit `Flatten`
  operator": the plan keeps the logical `Flatten` and fuses it only in the physical mapper
  (logical plans and their goldens unchanged).
- `processor/pipeline-runtime/spec.md:10` (every logical operator has a native physical
  counterpart): the fused flatten's counterpart is native's in-place flatten inside its
  `ScanRelTable`; a delta would state this.
- Scope: in step 3 the existing error-free scan predicates run once per window (part of E3 lands
  here rather than in change 135.2).
- Row order: one-worker output order for unsorted bound batches changes to node-offset order, as
  native's; deterministic still, but tests with ordered expectations would change.

Steps 1 and 4 touch none of these and proceed first.

### D5. Results so far

- Step 1 (range selection): `common` and `processor` suites pass; the range-selection conformance
  run (`LADYBUG4J_TEST_RANGE_SHIFT=17`, every fitting `NumberSource` batch served as `ALL(17, n)`
  after garbage rows) passes the whole processor suite, so the operators those tests drive honour
  a selection start. `SavedSelection` and `SelectionEdits` now keep the range form in O(1).
- Step 4 (E5): `CsrFastPathDifferentialTest` (seeded graph with empty lists and lists longer than
  one batch) shows identical batches, served parents, prefix offsets and counters with and
  without the fast path; all CSR tests pass, including the out-of-range negative.
- Gate of steps 1 and 4 on AWS (2026-11-17, c7i, shallow idle, base = HEAD engine files, same
  session, one worker unless noted; head / base, geometric mean over the cell's queries): fan-out
  ladder 0.975 (medians) / 0.959 (minimums), second round 0.966 / 0.966, four workers 0.944 /
  0.946; `d1024-count` 0.74-0.78 in all three runs (the per-edge fast path), `d1024-sum` 1.34 then
  0.91 and 0.90 (the non-steady cell the analysis flagged); LDBC SF0.1 0.989 / 1.032 (neutral,
  within the noise rule on medians). Kept. The typed `extend` cells could not run on that host (no
  typed dataset) and move to the gate of steps 2 and 3.
- Steps 2 and 3: `ExtendWindowDifferentialTest` (seeded graph of 3,000 nodes with hubs of 2,047,
  2,048, 2,049 and 5,000 edges and a nullable edge property; both directions, two hops, scan
  predicate, grouping, optional match, limit) agrees with a row-by-row reference;
  `BenchmarkFragmentEquivalenceTest` green.
- Gate of steps 2 and 3 on AWS (2026-11-17, c7i, shallow idle, base = the tree with steps 1 and 4,
  head = all four steps, same session, long warm-up, one worker unless noted; native `lbug`
  v0.22.1 beside; geometric means over the cell's queries; checksums equal):

  | Cell | head / base | head / native | base / native |
  |---|---|---|---|
  | typed `medium` `extend` (4 queries) | 0.225 | 1.38 | 6.1 |
  | typed `large` `extend` (4 queries) | 0.219 | 1.39 | 6.1 |
  | `es-extend` medium / large | 0.12 / 0.13 | 1.04 / 1.10 | 8.6 / 8.4 |
  | fan-out ladder, round 1 / round 2 | 0.649 / 0.675 | 2.30 | 3.6 |
  | fan-out ladder, four workers | 0.644 | - | - |
  | typed `medium` core (90 queries) | 0.942 (non-extend rows 0.89-1.23, geomean about 1.0) | - | - |
  | LDBC SF0.1, one / four workers | 0.977 / 0.976 | - | - |
  | LDBC SF1, one worker | 0.971 | - | - |

  Fan-out per shape, one worker, head / native: `d0001` count 2.12, sum 2.25, filter 1.36,
  two-hop 2.46; `d0016` 2.02-2.95; `d0256` and `d1024` count 2.5-2.6, sum 1.3-1.6, filter-10
  4.0-4.3, two-hop 1.9-2.1. The low-degree shapes, where the per-bound-node cost dominates, gained
  most (head / base 0.25-0.75); the hub shapes are bound by the per-edge cost (`d1024` count
  unchanged at 1.0-1.05 after step 4) and are change 135.2's target.

  LDBC SF0.1 one worker showed single-fork medians of q01 1.37, q20 1.26 and q26 1.12 head / base;
  q20 has no extend. A recheck of the three queries (three interleaved rounds, 200 runs each)
  gave medians 0.96-1.05 (q01), 1.01-1.06 (q20) and 0.96-1.16 (q26): noise. Kept.
- Targets (D6): typed `extend` at most 3x native - met (1.38-1.39x); `es-extend` at most 4x -
  met (1.04-1.10x), so E4 needs no step of its own; the fan-out ladder per bound node at most
  2.5x - met on the low-degree shapes whose time is per bound node (`d0001` count 2.12x, sum
  2.25x), with the per-edge-bound hub filters still at 4.0-4.3x. Instructions per bound node and
  per edge for the final tree are in D7.

### D6. Maintainer's answers (task 1.2, 2026-11-17)

- The four D4 escalations: yes to all. The physical mapper may fuse a logical `Flatten` of the
  bound group into `ScanRelTable` (logical plans and their goldens unchanged); the fused flatten's
  native counterpart is native's in-place flatten inside its `ScanRelTable`; the existing
  error-free scan predicates run once per decoded window in this change; one-worker row order for
  unsorted bound batches becomes native's node-offset order.
- Targets: typed `extend` at most 3x native, `es-extend` at most 4x, the fan-out ladder per bound
  node at most 2.5x; a smaller win is acceptable to the maintainer.
- E4: the maintainer asked what would differ from changes 132 and 132.1 (below).

**E4 against the 132.x records.** Change 132's X1 (an offsets dirty end for the reset) failed
because every UTF-8 append rewrote the offsets tail to capacity (F5), so the dirty end was always
the capacity, and q17 became 2.15x slower; change 132.1's lazy tails measured neutral because
q17's lookup writes each value into a flat vector whose window spans the whole 2,048-row domain,
so every view exposes all 2,049 entries (the cost is the domain-wide window of a flat value). On
`es-extend` the zeroing has a different cause: `ValueVector.resetRows` runs twice per output batch
(`RelTableScanState.java:474` and the filter slot's `resetForBatch`, `:965-970`), and today an
output batch is one bound node of two rows, so each bound node pays about two 8 KB memsets. Steps
2 and 3 publish one batch per decoded window of up to 2,048 rows (about 1,000 bound nodes on the
typed graphs), which spreads the same resets over the window. Decision (agent, after the
maintainer's question): no separate E4 step; `es-extend` is re-measured after step 3, and only
what then remains would be weighed against the 132.1 follow-up (a flat value without a
domain-wide window), which is outside this change.

### D7. Instruction counts (task 2.2)

`benchmark/harness/remote/instructions.py` runs each query in its own runner invocation under
`perf stat --delay=-1 --control fifo:...`; the benchmark worker enables the counters around its
measured executions only (`PerfControl`, system property `ladybug4j.bench.perfControl`; the native
runner through `LADYBUG4J_PERF_CONTROL`; perf terminates each acknowledgement with a NUL). First
measurement (AWS c7i, one worker, the tree with steps 1-4): fan-out `d0001-count` native 664
instructions per bound node (IPC 3.47), Ladybug4j 2,119 (IPC 5.09), 3.2x; `d1024-count` per edge
native 26 (IPC 4.52), Ladybug4j 59 (IPC 4.31), 2.3x. These are the "after" figures of D3. No
counted "before" exists: the counter hook is part of this change and the base trees lack it, so
the before figure is D1's inferred one (about 5,900 instructions per bound node); the gate's
`d0001-count` time ratio (base 3.73x native, head 2.12x) bounds the change in the same direction.
