# time-respecting-expansion Specification

## Purpose

Evaluates the time-respecting conditions of variable-length paths (an order, a gap, or a total window over one relationship property) while the walks are expanded, with exactly the rows of enumerate-then-filter.

## Requirements

### Requirement: Recognized time-respecting forms
Over a path `p` of one recursive relationship and one property `x` (`X[k]` = `properties(rels(p), 'x')[k]`), the planner SHALL recognize the pairwise conjunct `all(i IN range(1, length(p) - 1) WHERE ...)` or `all(i IN range(2, length(p)) WHERE ...)` with at most one order and one gap, and the window `X[length(p)] - X[1] <op> <bound>`, in either operand order. `size(rels(p))` and `size(properties(rels(p), 'y'))` SHALL count as `length(p)`. The conjuncts SHALL be recognized in the predicate of a non-optional `MATCH`, and in the predicate of the `WITH` that closes the match's query part when that `WITH` neither deduplicates, aggregates, orders, skips nor limits; there `X` may be read through an alias of `properties(rels(p), 'x')` that the `WITH` projects. When a condition applies, an item of a `WITH` that reads the path value (the carried path or such an alias) and that no later part and no remaining predicate reads SHALL be dropped; a later `length(p)` reads the carried length. Bounds are `INTERVAL` literals or parameters, read once per execution; a null parameter makes its conjunct null.

#### Scenario: Windowed increasing order is recognized
- **WHEN** a query with an increasing `ts` order and a 24-hour window is explained, also in the `range(2, length(p))` index form
- **THEN** its `RECURSIVE_EXTEND` line shows `timeRespecting=[ts: next > prev window < 24:00:00]` in both forms, tracks no path, and no `FILTER` over `rels(p)` remains

#### Scenario: Unrecognized conjuncts stay in the post-filter
- **WHEN** a predicate holds a second pairwise conjunct, a window over another property, or a bound that is neither a literal nor a parameter
- **THEN** those conjuncts stay in the post-filter

#### Scenario: Forms in the next WITH
- **WHEN** `MATCH p = (a)-[:T* TRAIL 1..3]->(b) WITH p, b, properties(rels(p), 'ts') AS ts WHERE all(i IN range(1, size(ts) - 1) WHERE ts[i] < ts[i + 1]) WITH DISTINCT b, length(p) AS d RETURN b.id, d`, a backward form with the `range(2, size(ts))` index and a window over the alias, and a carried path read through `size(rels(p))` are explained and run over seeded graphs, interpreted and eager, with one and four workers
- **THEN** each `RECURSIVE_EXTEND` line shows its applied condition and tracks no path, and each result equals the query's enumerate-then-filter result

#### Scenario: WITH forms that are not moved
- **WHEN** the same predicate follows a `WITH DISTINCT`, a `WITH ... ORDER BY ... LIMIT`, or an `OPTIONAL MATCH`, or a later part reads `nodes(p)`
- **THEN** no condition applies and the `FILTER` stays

#### Scenario: Parameter window
- **WHEN** a prepared query with an increasing order and window `< $window` runs with 24 hours, 1 hour and a null `$window`
- **THEN** the first two results equal enumerate-then-filter with those literals, and the third is empty

### Requirement: Error-free rewrite only
The rewrite SHALL take only conjuncts that cannot raise: comparisons of `TIMESTAMP`, `DATE`, `INT64` or `INT32` values, in-range list extracts, `TIMESTAMP` differences, and `DATE` differences only where they cannot fail. A `TRAIL` pattern SHALL be rewritten, and searched as a walk, when the condition holds a strict order (`<` or `>`): every relationship of a passing path then has a distinct value, so no relationship repeats. It SHALL decline, keeping the conjuncts, for `ACYCLIC`, for `TRAIL` without a strict order, a node predicate, a lower bound of 0, another property type, an integer gap or window, a relationship table without the property, or a path value read elsewhere.

#### Scenario: A declined form says why
- **WHEN** a `TRAIL` pattern with a non-strict order or only a window, an `ACYCLIC` pattern, a lower bound of 0, a node predicate, a `STRING` property, an `INT64` window, or a query that also returns `p` carries a recognized form
- **THEN** its `RECURSIVE_EXTEND` line keeps `trackPath`, shows `declined: <reason>`, and the post-filter stays

#### Scenario: A strict order rewrites a trail
- **WHEN** `TRAIL` patterns with an increasing order, and with a decreasing order and a window, run over seeded graphs, interpreted and eager, with one and four workers
- **THEN** each `RECURSIVE_EXTEND` line shows `semantic=WALK` with its applied condition and tracks no path, and each result equals the query's enumerate-then-filter result

#### Scenario: Integer and date orders are rewritten
- **WHEN** an increasing order over an `INT32` property and an increasing order over a `DATE` property are explained
- **THEN** each `RECURSIVE_EXTEND` line shows its applied condition and tracks no path

### Requirement: Time-respecting results equal enumerate-then-filter
A rewritten query SHALL return the rows, multiplicities, and order of the same query evaluated by enumerating the paths and filtering them. A null property value passes only where no conjunct reads it. A search from the pattern's right node SHALL compare in path order.

#### Scenario: Differential over random graphs
- **WHEN** every recognized form at bounds 1..1, 1..3, 2..4 with a relationship predicate, and a backward 3..3 runs as counts, distinct counts, endpoint rows and ordered distinct endpoints over seeded graphs with cycles, parallel edges, equal timestamps and nulls, interpreted and eager, with one and four workers
- **THEN** each result equals the query's enumerate-then-filter result

#### Scenario: Differential across search mechanisms
- **WHEN** the same queries run with source batches of 1, 3 and the default, with dominance on and off, with ordered steps on and off, and with `TIMESTAMP`, `DATE`, `INT32` and `INT64` properties, parameter bounds and the `range(2, length(p))` form
- **THEN** each result equals the query's enumerate-then-filter result, rows in the same order

### Requirement: State-carrying walk search
A rewritten extend SHALL search with level entries of (source, node, first value, last value, multiplicity), follow only edges that keep a walk passing, prune a prefix by the window only where the values increase under an upper-bound window, and merge entries of equal source, node, and state by adding multiplicities.

#### Scenario: Merged and rejected walks are counted
- **WHEN** a windowed increasing form runs over a graph with parallel edges
- **THEN** the profile reports merged entries and rejected steps above zero, and the frontier entries of every level

#### Scenario: No per-entry allocation
- **WHEN** a warm source batch reaches 16 times more level entries
- **THEN** its per-thread heap allocation stays within the allocation tolerance of the smaller batch's

### Requirement: Source batches and distinct result forms
A rewritten extend SHALL search sources in batches sharing one level, emitting a batch's rows by source in order, then level, then entry order, with results independent of batch size; a batch whose largest level passes the entry cap makes the next take fewer sources. An extend marked distinct-sources SHALL emit at most one row per source and stop its search at the first passing entry; one marked distinct-endpoints one row per passing entry; unmarked extends one row per walk.

#### Scenario: Batch size does not change rows
- **WHEN** a windowed increasing-order query runs over a seeded graph with source batches of 1, 3 and the default size, including a batch whose largest level passes the entry cap
- **THEN** the results are identical, rows in the same order, the profile reports one source batch per batch of sources, and the dense batch makes the next take fewer sources with the split reported

#### Scenario: Existence stops a source early
- **WHEN** a `count(DISTINCT a)` time-respecting query runs over a graph where a source has passing walks at its first level of the lower bound
- **THEN** the source emits one row, the profile reports the source as completed early, and `count(DISTINCT a)` equals enumerate-then-filter

#### Scenario: Endpoints without walk copies
- **WHEN** a distinct-endpoint time-respecting query runs over a graph whose passing walks reach one endpoint by many parallel edges
- **THEN** the extend emits that endpoint once per passing entry, fewer rows than walks, and the result equals enumerate-then-filter

### Requirement: Dominance pruning
In a marked extend, an entry SHALL be dropped when another entry of the same level, source, and node dominates it: every state value at least as good for every conjunct that reads it, and equal where those conjuncts prefer opposite directions. Entries with a null value SHALL neither dominate nor be dominated.

#### Scenario: Window states dominate
- **WHEN** a marked increasing form with a 24-hour window reaches one node with states (first 10, last 20) and (first 12, last 18)
- **THEN** the first entry is dropped, the profile counts one dominated entry, and the result equals enumerate-then-filter

#### Scenario: Conflicting preferences need equality
- **WHEN** an increasing order with an upper gap reaches one node with lasts 18 and 20 and equal firsts
- **THEN** neither entry is dropped

### Requirement: Ordered steps and step implementation
Ordered steps SHALL be off unless the opt-in rule `TimeRespectingOrderedSteps` marks the extend. Marked, with an order or gap and the property's temporal adjacency available, a step from level 1 on SHALL read per bound node only edges that can pass the pairwise test against one of its entries, testing each read edge against every entry; level 0 reads every edge. Steps SHALL use the build-time predicate and pairwise test in every mode; a generated step kernel would come from the kernel emitter.

#### Scenario: Fewer edges read
- **WHEN** an increasing-order query runs with ordered steps on and off over a graph whose nodes have many edges before their entries' last values
- **THEN** both results are equal, and the run with ordered steps reports fewer relationship edges scanned

#### Scenario: Off by default or unavailable
- **WHEN** the same query runs over a database whose temporal adjacency is enabled but whose rules leave the opt-in rule off, and over one whose temporal adjacency option is `OFF`
- **THEN** the search reads every edge, the profile reports no adjacency access path, and the `RECURSIVE_EXTEND` line shows no ordered steps

#### Scenario: Build-time step in every mode
- **WHEN** a rewritten query runs in interpreted, eager and adaptive modes
- **THEN** the code-generation explain output reports the time-respecting step on build-time kernels in each mode, and the results and rejected-step counts are equal

### Requirement: Level order
Before equal states merge, a time-respecting level SHALL be ordered by table, node offset, source, and state values. A level of at least 256 entries whose packed (table, offset, source) key fits 63 bits SHALL be ordered by a stable radix sort of that key and a comparison sort within runs of equal keys; smaller levels SHALL use an in-place comparison sort. Both SHALL give the same order, and the radix sort SHALL allocate no heap per entry or level.

#### Scenario: Both level sorts agree
- **WHEN** a seeded graph with hubs of parallel edges is searched under a window condition, with and without dominance, once with every level radix-sorted and once with every level comparison-sorted
- **THEN** the emissions are identical, in the same order

#### Scenario: Radix-sorted levels allocate nothing per entry
- **WHEN** a warm search repeats a source whose levels pass 256 entries, and one whose levels stay below
- **THEN** the per-thread heap allocation per run stays within the allocation tolerance of each other
