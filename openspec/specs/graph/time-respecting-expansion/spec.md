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
- **WHEN** a predicate holds a second pairwise conjunct, a window over another property, or a non-literal bound
- **THEN** those conjuncts stay in the post-filter

### Requirement: Error-free rewrite only
The rewrite SHALL take only conjuncts that cannot raise: comparisons of `TIMESTAMP` or `INT64` values, in-range list extracts, and `TIMESTAMP` differences. It SHALL decline, keeping the conjuncts, for `TRAIL` or `ACYCLIC`, a node predicate, a lower bound of 0, another property type, an `INT64` gap or window, a relationship table without the property, or a path value read elsewhere.

#### Scenario: A declined form says why
- **WHEN** a `TRAIL` pattern, a lower bound of 0, a node predicate, a `DATE` property, or a query that also returns `p` carries a recognized form
- **THEN** its `RECURSIVE_EXTEND` line keeps `trackPath`, shows `declined: <reason>`, and the post-filter stays

### Requirement: Time-respecting results equal enumerate-then-filter
A rewritten query SHALL return the rows, multiplicities and order of the same query evaluated by enumerating the paths and filtering them. A null property value passes only where no conjunct reads it. A search from the pattern's right node SHALL compare in path order.

#### Scenario: Differential over random graphs
- **WHEN** every recognized form at bounds 1..1, 1..3, 2..4 with a relationship predicate, and a backward 3..3 runs as counts, distinct counts, endpoint rows and ordered distinct endpoints over seeded graphs with cycles, parallel edges, equal timestamps and nulls, interpreted and eager, with one and four workers
- **THEN** each result equals the query's enumerate-then-filter result

### Requirement: State-carrying walk search
A rewritten extend SHALL search with level entries of (node, first value, last value, multiplicity), follow only edges that keep a walk passing, prune a prefix by the window only where the values increase under an upper-bound window, and merge entries of equal node and state by adding multiplicities.

#### Scenario: Merged and rejected walks are counted
- **WHEN** a windowed increasing form runs over a graph with parallel edges
- **THEN** the profile reports merged entries and rejected steps above zero, and the frontier entries of every level

#### Scenario: No per-entry allocation
- **WHEN** a warm source run reaches 16 times more level entries
- **THEN** its per-thread heap allocation stays within the allocation tolerance of the smaller run's
