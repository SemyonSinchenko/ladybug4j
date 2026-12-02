# graph/time-respecting-expansion Specification

## Purpose
Evaluates the time-respecting conditions of variable-length paths (an order, a gap or a total window over one relationship property) while the walks are expanded, instead of enumerating every path and filtering it, with exactly the rows of enumerate-then-filter.

## Requirements

### Requirement: Recognized time-respecting forms
The planner SHALL recognize, over a path `p` of exactly one recursive relationship and one relationship property `x`, the pairwise conjunct `all(i IN range(1, length(p) - 1) WHERE ...)` of at most one order `X[i + 1] <op> X[i]` and at most one gap `X[i + 1] - X[i] <op> <INTERVAL literal>`, and the window conjunct `X[length(p)] - X[1] <op> <INTERVAL literal>`, each in either operand order, where `X[k]` is `properties(rels(p), 'x')[k]`.

#### Scenario: Class C forms are recognized
- **WHEN** a class C query with an increasing `ts` order and a 24-hour window is explained
- **THEN** its `RECURSIVE_EXTEND` line shows `timeRespecting=[ts: next > prev window < 24:00:00]`, tracks no path, and no `FILTER` over `rels(p)` remains

#### Scenario: Other conjuncts keep native order
- **WHEN** a predicate holds a second pairwise conjunct, a window over another property, or a bound that is neither a literal nor a parameter
- **THEN** those conjuncts stay in the post-filter

### Requirement: Error-free rewrite only
The rewrite SHALL take only conjuncts that cannot raise: comparisons of `TIMESTAMP`, `DATE`, `INT64` or `INT32` values, in-range list extracts, `TIMESTAMP` differences, and `DATE` differences only where they cannot fail. It SHALL decline, keeping the conjuncts, for `TRAIL` or `ACYCLIC`, a node predicate, a lower bound of 0, another property type, an integer gap or window, a relationship table without the property, or a path value read elsewhere.

#### Scenario: A declined form says why
- **WHEN** a `TRAIL` pattern, a lower bound of 0, a node predicate, a `STRING` property, an `INT64` window, or a query that also returns `p` carries a recognized form
- **THEN** its `RECURSIVE_EXTEND` line keeps `trackPath`, shows `declined: <reason>`, and the post-filter stays

#### Scenario: Integer and date orders are rewritten
- **WHEN** an increasing order over an `INT32` property and an increasing order over a `DATE` property are explained
- **THEN** each `RECURSIVE_EXTEND` line shows its applied condition and tracks no path

### Requirement: Time-respecting results equal enumerate-then-filter
A rewritten query SHALL return the rows, multiplicities and order of the same query evaluated by enumerating the paths and filtering them. A null property value passes only where no conjunct reads it. A search from the pattern's right node SHALL compare in path order.

#### Scenario: Differential over random graphs
- **WHEN** every recognized form at bounds 1..1, 1..3, 2..4 with a relationship predicate, and a backward 3..3 runs as counts, distinct counts, endpoint rows and ordered distinct endpoints over seeded graphs with cycles, parallel edges, equal timestamps and nulls, interpreted and eager, with one and four workers
- **THEN** each result equals the query's enumerate-then-filter result

#### Scenario: Differential across search mechanisms
- **WHEN** the same queries run with source batches of 1, 3 and the default, with dominance on and off, with ordered steps on and off, and with `TIMESTAMP`, `DATE`, `INT32` and `INT64` properties, parameter bounds and the `range(2, length(p))` form
- **THEN** each result equals the query's enumerate-then-filter result, rows in the same order

### Requirement: State-carrying walk search
A rewritten extend SHALL search with level entries of (source, node, first value, last value, multiplicity), follow only edges that keep a walk passing, prune a prefix by the window only where the values increase under an upper-bound window, and merge entries of equal source, node and state by adding multiplicities.

#### Scenario: Merged and rejected walks are counted
- **WHEN** a windowed increasing form runs over a graph with parallel edges
- **THEN** the profile reports merged entries and rejected steps above zero, and the frontier entries of every level

#### Scenario: No per-entry allocation
- **WHEN** a warm source batch reaches 16 times more level entries
- **THEN** its per-thread heap allocation stays within the allocation tolerance of the smaller batch's

### Requirement: Additional time-respecting forms
The planner SHALL also recognize the pairwise conjunct written `all(i IN range(2, length(p)) WHERE ...)` over `X[i]` and `X[i - 1]`, and an order, gap or window bound given as a query parameter of type `INTERVAL`. A parameter bound SHALL be read once per execution; a null parameter makes its conjunct null, so the query returns no row.

#### Scenario: Index form from 2
- **WHEN** `all(i IN range(2, length(p)) WHERE X[i] > X[i - 1])` is explained
- **THEN** the `RECURSIVE_EXTEND` line shows the same applied condition as the `range(1, length(p) - 1)` form

#### Scenario: Parameter window
- **WHEN** a prepared class C query with window `< $window` runs with 24 hours, 1 hour and a null `$window`
- **THEN** the first two results equal enumerate-then-filter with those literals, and the third is empty

### Requirement: Source batches
A rewritten extend SHALL search its sources in batches, all sources of a batch sharing one level, and SHALL emit the rows of a batch by source in source order, then by level, then in entry order. Results SHALL NOT depend on the batch size.

#### Scenario: Batch size does not change rows
- **WHEN** a class C query runs over a seeded graph with source batches of 1, 3 and the default size
- **THEN** the three results are identical, rows in the same order, and the profile reports one source batch per batch of sources

#### Scenario: A dense batch is split
- **WHEN** a batch's largest level passes the entry cap
- **THEN** the next batch takes fewer sources, the results are unchanged, and the profile reports the split

### Requirement: Distinct result forms
A rewritten extend marked distinct-sources SHALL emit at most one row per source, and stop that source's search at its first passing entry. An extend marked distinct-endpoints SHALL emit one row per passing entry instead of one per walk. Unmarked extends SHALL emit one row per walk.

#### Scenario: Existence stops a source early
- **WHEN** c01 runs over a graph where a source has passing walks at its first level of the lower bound
- **THEN** the source emits one row, the profile reports the source as completed early, and `count(DISTINCT a)` equals enumerate-then-filter

#### Scenario: Endpoints without walk copies
- **WHEN** c03 runs over a graph whose passing walks reach one endpoint by many parallel edges
- **THEN** the extend emits that endpoint once per passing entry, fewer rows than walks, and the result equals enumerate-then-filter

### Requirement: Dominance pruning
In a marked extend, an entry SHALL be dropped when another entry of the same level, source and node dominates it: every state value at least as good for every conjunct that reads it, and equal where those conjuncts prefer opposite directions. Entries with a null value SHALL neither dominate nor be dominated.

#### Scenario: Window states dominate
- **WHEN** a marked increasing form with a 24-hour window reaches one node with states (first 10, last 20) and (first 12, last 18)
- **THEN** the first entry is dropped, the profile counts one dominated entry, and the result equals enumerate-then-filter

#### Scenario: Conflicting preferences need equality
- **WHEN** an increasing order with an upper gap reaches one node with lasts 18 and 20 and equal firsts
- **THEN** neither entry is dropped

### Requirement: Ordered steps
Ordered steps SHALL be off unless the opt-in optimizer rule `TimeRespectingOrderedSteps` marks the extend. When it is marked, a rewritten condition has an order or a gap, and the temporal adjacency for the relationship property is available, a step from level 1 on SHALL read from each bound node only the edges whose value can pass the pairwise test against at least one of that node's entries, and SHALL still test every read edge against every entry. Level 0 SHALL read every edge.

#### Scenario: Fewer edges read
- **WHEN** c02 runs with ordered steps on and off over a graph whose nodes have many edges before their entries' last values
- **THEN** both results are equal, and the run with ordered steps reports fewer relationship edges scanned

#### Scenario: Off by default
- **WHEN** c02 runs over a database whose temporal adjacency is enabled and whose rules leave the opt-in rule off
- **THEN** the search reads every edge and the profile reports no adjacency access path

#### Scenario: Adjacency unavailable
- **WHEN** the temporal adjacency option is `OFF`
- **THEN** the search reads every edge and the `RECURSIVE_EXTEND` line shows no ordered steps

### Requirement: Step implementation decided by its gate
The step SHALL use the build-time relationship predicate and the build-time pairwise test unless a generated step kernel has won its recorded gate. A kept generated kernel SHALL come from the kernel emitter's definitions and agree with the build-time step on values, rejected steps and errors.

#### Scenario: Generated and build-time steps agree
- **WHEN** a generated step kernel is kept and the differential queries run in interpreted and eager modes
- **THEN** both modes return equal results and equal rejected-step counts

#### Scenario: No kept kernel
- **WHEN** no generated step kernel has won its gate and a rewritten query runs in interpreted, eager and adaptive modes
- **THEN** the code-generation explain output reports the time-respecting step on build-time kernels in each mode
