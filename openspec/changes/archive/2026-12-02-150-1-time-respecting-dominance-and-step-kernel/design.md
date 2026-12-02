# Design

## Context

Change 150 left these facts in the code (see proposal.md for the motivation):

- `RecursiveExtend.searchTimeRespecting` calls `TimeRespectingSearch.start(table, offset)` once
  per source on the coordinator. Each source opens its own bound batch, neighbour scans and level
  sort. `emitTimeRespecting` then appends one row per walk (`for copy < multiplicity`).
- A level entry is six longs: table, offset, first, last, multiplicity and flags. The next level
  is heap-sorted by (table, offset, first, last, flags), and equal states merge.
- `TemporalAdjacency.rangePositions(node, bounds, out)` exists (change 149's "Per-node range
  search for recursive expansion"), but no recursive extend calls it. `RelTableScanState` takes one
  `TemporalAdjacencyWindow` per scan, so every bound node of the scan shares one fixed range.
- `IntervalMath.compare` orders intervals by the normalized key (one month = 30 days, one day =
  24 h). `timestampDifference*` returns a zero-month interval of the exact microsecond difference.
  A difference test against a bound `W` is therefore exactly `last - first <op> norm(W)` in
  microseconds, and `first + norm(W)` is an exact range bound, saturated at the `long` range.
- Change 150's gate (temporal medium: 1 M accounts, 10 M transfers): every all-source form took
  10.5–11 s, the same as the length-2 control (11.0 s). The same forms over 1 000 sources (c03,
  c06, c09) took 21–23 ms. Change 150 read this as a fixed per-source cost of about 10 µs, not
  level work. Code-generation modes were within 2 %.

## Goals / Non-Goals

**Goals:**
- Remove the per-source fixed cost by sharing levels and neighbour scans across sources.
- Use dominance and early stops wherever a proven consumer property allows them, and otherwise
  change no row.
- Measure every mechanism by itself against change 150's search, and remove each one that loses.

**Non-Goals:**
- Parallel source batches on workers. The search stays on the coordinator. A follow-up may take
  this up after the gate: row order needs per-batch output buffers merged in batch order.
- Dominance across levels: it needs per-(source, node) state across levels, a data-sized hash.
- Two-property conditions, a node predicate inside the pattern, and `TRAIL`/`ACYCLIC` stay
  declined.
- Changes to the adjacency's build policy (`AUTO`, `T` = 1/32) for class A extends.

## Decisions

### D1. Order of parts, and one switch per mechanism

The parts are built and gated in this order. Each step builds on the ones kept before it:

1. **A:** source batches.
2. **B:** result forms (the consumer analysis, one row per entry, early stop per source).
3. **C:** dominance (needs B's marks).
4. **D:** ordered steps.
5. **E:** step-kernel attribution, then the kernel only if the attribution leaves room for it
   (D6).
6. **F:** wider forms. This is coverage, not speed, so it has no performance gate.

Each of A–D has an internal engine option, so that one jar can run the ablation and the
differential tests can run every mechanism on and off:
- `graph.timeRespecting.sourceBatch`: an integer, where 1 is change 150's behaviour;
- `graph.timeRespecting.resultForms`, `graph.timeRespecting.dominance` and
  `graph.timeRespecting.orderedSteps`: booleans.

These options are internal: they are not CLI options and get no `--help` text. A mechanism that
loses its gate is removed together with its option, its counters and its tests, within this
change. (The maintainer narrowed this rule after the gate; see "Maintainer decision on the gate".)

Alternative: one jar per mechanism, built from separate trees. It was rejected because commits
cannot be made inside the container, and per-tree builds tripled the build time of change 151.4's
gate.

### D2. Source batches (A)

- Entries get a seventh column, `SOURCE`: the source's index within its batch. The batch keeps
  the source's table and offset in two primitive arrays of the batch size.
- A level is sorted by (table, offset, source, first, last, flags):
  - every entry at one node forms one group, whatever its source, so a level reads each node's
    neighbours once for the whole batch;
  - equal states merge only within one source.
- The pairwise test of an edge runs against every entry of its parent group, as before. A target
  inherits the entry's source.
- **Emission order.** Change 150 emits by source, level, then entry order (node, first, last).
  Under A, the search copies each level's emitting entries into an emission buffer of (source,
  table, offset, multiplicity, level), leased like the levels. At the end of the batch, the buffer
  is stable-sorted by counting sort on the source index (O(n + S)). Within one source this keeps
  level order and node order, so the rows are byte-identical to change 150's.
- **Batch size.** `S` starts at the extend's vector capacity. When a batch's largest level passes
  the entry cap of 2^20 entries (56 MiB of entry columns), the next batch takes half as many
  sources, down to 1. A batch whose largest level stays below a quarter of the cap doubles `S`,
  up to the capacity again. This rule reads only exact counts of the finished batch, never an
  estimate. A level that still fails its lease fails the query with the managed memory error, as
  change 150 does.
- **Limit.** When the extend carries a pushed-down limit, batches start at 1 source and double
  (this makes the start of a limited search cost about what change 150's does). The first
  emission that reaches the limit completes the operator, and no further batch starts.
- **Input masks and deleted nodes.** `forEachSource` already yields the masked, visible sources
  in ascending order. A batch takes the next `S` of them.

Alternative: run the frontier runtime's multi-source dense levels. It was rejected because they
carry no per-entry state columns, and the time-respecting state is the entry's (first, last).

### D3. Result forms (B): the consumer analysis

**Where the analysis runs.** In the optimizer, after column pruning, so that the columns each
operator reads are final. It walks up from each time-respecting `RECURSIVE_EXTEND`:
- **Pass-through operators.** These are operators whose output, as a set of rows, is a function of
  their input as a set: `FILTER`, `PROJECTION`, node property reads (`SCAN_NODE_TABLE` lookups by
  ID), `FLATTEN`, and the probe side of an inner or left hash join.
- **Consumers.** `DISTINCT` (a distinct projection), or an aggregate whose functions are all
  `DISTINCT` aggregates, `min` or `max`. The analysis stops at the first consumer.
- **Anything else** leaves the extend unmarked: `LIMIT`, `SKIP`, `ORDER BY`, `UNWIND`, non-distinct
  aggregates, path reads, the build side of a join, and any operator added later.
  `ORDER BY` is set-preserving, but it is listed so that a future `ORDER BY` with a limit inside
  it stays safe.

**Why it is exact.** Each pass-through operator `f` satisfies `set(f(R)) = f(set(R))`. A
consumer `g` satisfies `g(R) = g(set(R))`. So a marked extend may emit any multiset with the same
set of rows over the columns read above it, and the query result does not change. The columns
read above it decide the mark:
- neither the neighbour node nor the length is read: `distinct-sources`;
- otherwise: `distinct-endpoints`. Every passing entry carries its real neighbour and its level as
  the length, so one row per entry keeps the set of (bound, neighbour, length) rows exactly; reading
  the length (`length(p)` is the extend's own column, not a path read) does not block the mark.

**Runtime.**
- `distinct-endpoints` emits one row per passing entry, multiplicity ignored.
- `distinct-sources` emits one row for a source's first passing entry, then marks the source
  done. The next merge drops the entries of done sources. When every source of a batch is done,
  the batch ends early.
- `EXPLAIN` shows `form=distinct-sources` or `form=distinct-endpoints` on the `RECURSIVE_EXTEND`
  line, and the profile counts `TIME_RESPECTING_SOURCES_COMPLETED_EARLY`.

Alternative: a seen-set per source for `distinct-endpoints`, so that each pair is emitted once.
It was rejected because the set is data-sized and the consumer deduplicates anyway.

### D4. Dominance (C)

**Preference directions.** Each state coordinate gets a preferred direction from the conjuncts
that read it. The walk compares in path order; a reversed walk swaps operands, as
`Condition.reversed` does, and this flips every direction below.

| Conjunct | reads | prefers |
|---|---|---|
| order `next > prev` or `>=` | last | LOW |
| order `next < prev` or `<=` | last | HIGH |
| gap upper (`next - prev < G`, `<=`) | last | HIGH |
| gap lower (`>`, `>=`) | last | LOW |
| window upper, at emission | last | LOW |
| window lower, at emission | last | HIGH |
| window upper, now and for every extension | first | HIGH |
| window lower, now and for every extension | first | LOW |

A coordinate with two opposite preferences is `EQUAL`. A coordinate that no conjunct reads is
normalized to 0 on entry, so states that differ only there merge. Without a window, that is the
first value. This normalization is exact for unmarked extends too, so it also applies to them.

**The rule.** Entry `e'` dominates `e` (same level, source and node, both values non-null) when
`e'` is at least as good as `e` in every coordinate under its direction, and equal in the `EQUAL`
coordinates.

**Exactness.** Every test of a future edge is monotone in the coordinate it reads, in the
direction given above. So every edge sequence that extends `e` into a passing walk also extends
`e'` into a passing walk, through the same nodes. Emission at the current level is monotone the
same way. A marked extend's emitted set over the columns it reads therefore keeps every row.
Equal levels make the length conditions identical.

**Algorithm.** Under marking, the level sort orders by the preferred direction, with `first`
before `last`. One sweep per (node, source) group then keeps a 2D skyline: an entry is kept only
when its `last` is strictly better than every entry kept before it in the group. When one
coordinate is `EQUAL`, it joins the group key and the sweep becomes one-dimensional. This costs
O(n log n) for the sort, which the merge already pays, plus O(n) for the sweep. It allocates
nothing. The profile counts `TIME_RESPECTING_DOMINATED_ENTRIES`.

### D5. Ordered steps (D)

**When.** The condition has an order or a gap, and the temporal adjacency of (relationship table,
direction, property) is available. The adjacency option must not be `OFF`. Under `AUTO`, the
first use builds the adjacency, exactly as a class A extend's does; the gate reports the first
execution separately.

**Range per bound node.** For each entry `e` at node `n`, the passing next values form one
interval:
- the order gives `(last, +inf)`, or `(-inf, last)` when decreasing;
- a gap gives `last ± norm(G)`;
- under `windowPrunes`, the window gives `first + norm(W)`.

All of this is saturating `long` arithmetic, and inclusiveness follows the operator. The node's
range is the hull of its entries' intervals. Every read edge is still tested against every entry
of the group, so a hull that is too wide costs time, never rows.

**Edges the range skips.**
- **Nulls.** A null next value fails every pairwise test (D3 of change 150), and the range search
  never returns nulls (change 149).
- **Level 0** reads every edge: the first edge has no previous value, and a length-1 path with a
  null value passes a pairwise-only condition.
- **Under a window-only condition**, a middle edge is unconstrained, which is why D requires a
  pairwise conjunct.

**Scan wiring.**
- `RelTableScanState` gets per-bound-position range arrays (low, high, inclusiveness), which the
  caller fills before each bound batch. They are reused primitive arrays, growing only with the
  capacity.
- The state calls `rangePositions(node, bounds, out)` per bound node and reads the requested
  columns at those positions. Class A's fixed window serves positions the same way. The fixed
  window becomes the special case where every node has the same range.
- The adjacency is pinned when the search opens and unpinned when it closes. If the adjacency is
  unavailable at open, the whole search reads every edge, and the profile reports `SCAN` with the
  reason (the existing "Run-time fallback and disclosure").

**Profile.** `RECURSIVE_EDGES_SCANNED` counts the edges read. The access path is `REBUILT` or
`SCAN`.

### D6. Step kernel (E): attribution before code

Change 150's gate already shows the generated modes within 2 % of interpreted. Change 135.2's
generated extend kernel was reverted after it lost. So E starts with attribution:
- **Profile.** After A–D, take JFR and async-profiler profiles on c02, c05 and c08 at temporal
  medium, interpreted, one worker. Measure the share of search time in the relationship
  predicate (`r.amount >= 15000.00`, a `DECIMAL` compare on the build-time kernel) plus the
  pairwise test.
- **Ceiling.** If that share is below 25 %, a free kernel would give at most 1.33×, and a
  realistic 2× kernel less than 1.14×. The kernel is then not built, and this design records the
  share and the decision.
- **Kernel and gate.** Otherwise the kernel is emitted by the kernel emitter from the existing
  definitions. It is one fused loop per neighbour batch: the predicate over the batch, then the
  pairwise test per (edge, parent entry). It runs only in eager and adaptive modes. Its gate is
  eager over interpreted at or below 0.90 on the geometric mean of c02, c05 and c08, with no query
  above 1.03. A kept kernel gets its decision record in `docs/not-for-humans/kernel-decisions.md`
  and a `support-matrix.json` entry.

### D7. Wider forms (F)

- **`range(2, length(p))` with `X[i]` and `X[i - 1]`.** It normalizes to the same pairs as the
  `range(1, length(p) - 1)` form, and the recognizer maps it onto the same `Condition`. The index
  form is also error-free: with a lower bound of at least 1, `i - 1` stays in `1..length(p) - 1`.
- **Parameter bounds.**
  - The bound is a bound parameter expression of type `INTERVAL`, recorded on the condition as a
    parameter slot. `RecursiveExtend` reads it once per execution from the execution's parameter
    values.
  - A null value makes every gap or window test null, so no walk passes; the search runs no source
    and emits nothing.
  - A parameter of another type is rejected by binding, as today, before execution.
  - The plan cache key already includes the parameter signature, not values, so one plan serves
    every value.
  - Ordered-step ranges use the execution's value.
- **`INT32`.** Order only: values widen to `long` in the entries, and the search reads 4-byte
  columns widened. A gap or window over `INT32` with an `INT32` bound declines, as `INT64` does,
  because the subtraction may overflow. With an `INT64` literal the binder casts the `INT32`
  difference, so the conjunct is not a recognized form at all and stays a plain filter.
- **`DATE`.** Order is always taken. Task 6.1 checked `DATE - DATE`:
  - at the tag, `date_t::operator-` returns `int64_t` days (`(*this).days - rhs.days`);
  - in Ladybug4j, `IntervalDefinitions.subtractDates` is registered as `DATE_DIFF` with
    `ErrorBehavior.NEVER`, returning `INT64` days.

  The difference is total, so gaps and windows over `DATE` are taken. Their bound is an `INT64`
  day count, a literal or a parameter, and the search compares `last - first` (widened 32-bit
  days, so it cannot overflow) with it directly. `IntervalBound` carries the day count in its
  `micros` field with `word0` 0, and ordered-step ranges use days as the value unit.

### D8. Gate

`benchmark/harness/remote/gate150-1.sh`, on one c7i.4xlarge host, temporal medium, C1E/C6
disabled, every fork capped at 600 s, all in one session.

**Ladybug4j runs.** One jar, interpreted, one worker, two forks, over the nine class C queries.
Each configuration adds one mechanism to the previous one:
1. base: `sourceBatch=1`, all three switches off, which is change 150's search;
2. +A;
3. +A+B;
4. +A+B+C;
5. +A+B+C+D (warm, plus the first execution with an `AUTO` build);
6. the kept configuration in eager mode, which is also E's gate if the kernel is built;
7. the kept configuration with eight workers, as a check that nothing regressed.

**Controls.** The nine controls, base and kept, interpreted, one fork.

**Native v0.22.1.**
- c01–c03, c06 and c09 run with 600 s caps.
- c04, c05, c07 and c08 exceeded 600 s on two hosts in change 150's session, so they are cited
  from it and not rerun. This saves 40 minutes of known timeouts. It is the one exception to the
  same-session rule, and the table marks it.

**Keep rule.** A mechanism is kept when, over the queries it changes, the geometric mean against
the previous configuration is at most 0.95, and no query exceeds 1.05. 1.05 is the kit's per-cell
noise rule. The queries each mechanism changes:
- A: all nine;
- B and C: c01, c03, c04, c06, c07 and c09;
- D: all nine.

Every checksum must equal base and native.

### D9. Safety and visibility

- **Memory.** The source arrays, the emission buffer and the range arrays are leased in the
  search's child scope and grown geometrically. Nothing is allocated per entry, edge or batch in
  steady state. The allocation test of the modified "State-carrying walk search" measures source
  batches.
- **Size budget.** `TimeRespectingSearch` and `RelTableScanState` stay in the hot-method list and
  within the 1,000-byte method budget, so the sweep, the emission sort and the range fill are
  separate methods.
- **Cancellation.** It is checked per bound batch and per neighbour batch, as before, and also
  between source batches.
- **New profile metrics.** `TIME_RESPECTING_SOURCE_BATCHES`, `TIME_RESPECTING_BATCH_SPLITS`,
  `TIME_RESPECTING_SOURCES_COMPLETED_EARLY` and `TIME_RESPECTING_DOMINATED_ENTRIES`.

## Gate results

**Session.** AWS host C (c7i.4xlarge), 2026-12-01 22:01Z to 2026-12-02 00:33Z;
`benchmark/harness/remote/gate150-1.sh <tree> medium`; one jar; C1E/C6 disabled; every fork
capped at 600 s. Every checksum is equal across all seven configurations, base and the five native
queries. The controls are unchanged between base and kept (0.92–1.04), as expected, since they
take no time-respecting path.

Medians in ms, interpreted, one worker, two forks:

| Query | base | +A | +B | +C | +D | kept eager | kept 8 workers | native |
|---|---|---|---|---|---|---|---|---|
| c01 k2 exists | 9,863 | 3,035 | 3,090 | 3,091 | 3,562 | 3,421 | 3,349 | 92,805 |
| c02 k2 count | 9,800 | 3,053 | 3,012 | 3,025 | 3,504 | 3,427 | 3,252 | 93,686 |
| c03 k2 endpoints | 21.0 | 23.4 | 26.2 | 11.4 | 20.7 | 17.3 | 17.3 | 266.1 |
| c04 k3 exists | 9,973 | 3,207 | 3,083 | 3,161 | 3,445 | 3,205 | 3,295 | > 600 s (150) |
| c05 k3 count | 9,906 | 3,169 | 3,126 | 3,396 | 3,563 | 3,257 | 3,227 | > 600 s (150) |
| c06 k3 endpoints | 20.7 | 11.4 | 11.6 | 15.6 | 13.2 | 13.8 | 13.2 | 525.1 |
| c07 k4 exists | 9,919 | 3,263 | 3,055 | 3,490 | 3,515 | 3,215 | 3,240 | > 600 s (150) |
| c08 k4 count | 9,940 | 3,134 | 3,127 | 3,441 | 3,434 | 3,257 | 3,519 | > 600 s (150) |
| c09 k4 endpoints | 17.8 | 13.9 | 11.7 | 13.2 | 15.7 | 19.1 | 13.1 | 915.2 |

Each mechanism against the configuration before it, over the queries it changes (D8):

| Mechanism | geomean | worst query | long queries only | verdict |
|---|---|---|---|---|
| A source batches | 0.429 | c03 1.113 | 0.31–0.33 | **kept** |
| B result forms | 0.978 | c03 1.121 | c01 1.018, c04 0.961, c07 0.936 | **loses** |
| C dominance | 0.958 | c06 1.344 | c01 1.000, c04 1.025, c07 1.142 | **loses** |
| D ordered steps | 1.122 | c03 1.820 | 0.998–1.159 | **loses** |

**Readings.**
- The endpoint cells (c03, c06, c09: 11–30 ms) are bimodal between forks (for example c03 under
  +A: fork medians 16.5 and 24.0 ms, minimum 11.6 ms) and noisy by the kit's per-cell rule. A's
  c03 outlier is that noise; A wins 3.0–3.3× on every long query.
- A brings the all-source forms to 0.033 of native (c01, c02), from change 150's 0.111.
- B and C find nothing to cut: under A, the cost is the relationship decode of the first levels
  over all 1 M sources (task 7.3's profile), which distinct forms and dominance do not reduce.
- D loses: the temporal medium lists are short (about 10 edges), so the window reads most nodes
  plainly, and the per-node range bookkeeping and pinned scan cost more than the edges they skip.
- Eight workers do not help (the search stays on the coordinator); eager is 0.97 of interpreted.



**Profile.** AWS host B (c7i.4xlarge), 2026-12-01 22:02–22:07Z; temporal medium; the kept
configuration (every mechanism on); interpreted; one worker; one fork per query; async-profiler 4.6
CPU sampling at 1 ms through `JAVA_TOOL_OPTIONS`. 60–65 k samples per query fork. Under the
profiler, c02, c05 and c08 took 2.79 s, 2.95 s and 3.03 s (median of 10 runs). These timings are
not gate numbers.

| Share of samples (inclusive) | c02 | c05 | c08 |
|---|---|---|---|
| relationship predicate (`EdgeStep.refine`) | 1.6 % | 1.6 % | 1.7 % |
| pairwise and window test (`step`, with `pairPasses` and `windowPasses`) | 1.5 % | 1.3 % | 1.5 % |
| relationship scan (`RelTableScanState.next`): decode of the neighbour and property columns | 57.1 % | 58.9 % | 59.7 % |
| level heapsort (`Level.sort` in `merge`) | 17.7 % | 18.3 % | 16.7 % |

The top leaves are `Codecs$IntegerBitpacking.unpack`/`unpackTail` (19–21 %), segment accessors
and page pins.

**Decision: the generated step kernel is not built.** The predicate and the pairwise test together
take under 4 % of samples, far below the 25 % ceiling of D6: even a free kernel would gain at most
about 4 %. The time is in decoding the relationship columns and in sorting levels, which
a fused step cannot remove. The step stays on the build-time kernels in every mode
(`theStepRunsBuildTimeKernelsInEveryMode`). Inputs for later work: decode of the step's columns
(change 151.5's decode-share question) and the level sort (a radix or counting sort by node).

## Risks / Trade-offs

- [Batches hold more entries than one source did, so memory peaks rise] → the entry cap halves
  the batch, and the managed memory error stays the only failure. The differential test runs with
  batch size 1 to compare.
- [The consumer analysis misses an operator that is not set-preserving] → an allow-list, never a
  deny-list; the differential test covers every consumer shape in the optimizer delta; any new
  operator kind is unmarked by default.
- [Ordered steps do not pay on the temporal workload's average degree of 10] → D's gate decides,
  and D is removed if it loses. High-degree planted bursts are where it should show.
- [The emission buffer of a batch whose sources emit many walks grows large] → under unmarked
  forms it holds one record per emitting entry, not per walk; the multiplicity expands only at
  emission into the `Emitter`, as in change 150.
- [The keep rule's 0.95 is too strict for mechanisms that help only the large scale] → this gate
  measures medium only. A mechanism removed here can return with a large-scale gate in a later
  change.

## Open Questions

- Should the session also measure temporal large for the endpoint forms (c03, c06, c09)? It
  needs no spec or task change, only time on the host. The agent's default is no, as in change
  150.
