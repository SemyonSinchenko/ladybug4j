# Spec Delta

## ADDED Requirements

### Requirement: Group-key predicate pushdown
For a filter above zero or more projections above an aggregate with grouping keys, the optimizer SHALL move every conjunct that reads only grouping keys and calls no random function to filters below the aggregate, and SHALL keep the other conjuncts above it, as native `GroupKeyPredicatePushDownOptimizer` does. A keyless aggregate MUST NOT receive a conjunct.

#### Scenario: Key conjunct moves below the aggregate
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a.firstName AS name, COUNT(*) AS c WHERE name = 'Jan' AND c > 1 RETURN name, c` is optimized
- **THEN** a filter `a.firstName = 'Jan'` applies below the aggregate, filter pushdown then moves it to the scan of `a`, the filter `c > 1` stays above the projection, and results are unchanged

#### Scenario: Keyless aggregate keeps its filter
- **WHEN** `MATCH (a:Person) WITH COUNT(*) AS c WHERE c > 100 RETURN c` is optimized over a table of fewer than 100 rows
- **THEN** the filter stays above the aggregate and the result is empty, not one row

### Requirement: Filters stay above a WITH projection
Filter pushdown MUST NOT move a filter from above a projection to below it; a projection starts a new pushdown, as native `FilterPushDownOptimizer` does. A `WITH … WHERE` conjunct reaches operators below its part only through the group-key predicate pushdown.

#### Scenario: Predicate over a plain carried value
- **WHEN** `MATCH (a:Person) WITH a.ID AS id WHERE id = 1 RETURN id` is optimized
- **THEN** the filter `id = 1` stays directly above the first part's projection, and the scan of `a` carries no pushed predicate from it

### Requirement: Nested limits
When a limit lies below another limit through operators the limit pushdown passes, the lower limit SHALL keep its own skip and SHALL cap its count at the upper limit's skip plus limit when that is smaller, as native `LimitPushDownOptimizer` does. A distinct below the lower limit SHALL be capped from the combined values. An unknown or overflowing upper demand leaves no cap.

#### Scenario: Return limit over a WITH limit
- **WHEN** `MATCH (a:Person) WITH DISTINCT a.firstName AS name LIMIT 10 RETURN name LIMIT 3` is optimized
- **THEN** the distinct carries limit 3, both limit operators remain, and the result has 3 rows

### Requirement: Semi masks stay above operators that keep rows by position
The hash-join semi-mask pass MUST NOT place a mask on a scan or extension below a limit, a skip, an order-by with a limit, or a distinct capped at a number of groups, because filtering their input changes which rows they keep. This diverges from native `v0.22.1`, whose pass masks a scan below a `WITH ... ORDER BY ... LIMIT` and returns other rows; the divergence is recorded in `fixtures/native-v49/provenance/with-clause-native-facts.md`.

#### Scenario: Top-k of a WITH followed by a join
- **WHEN** `MATCH (a:P) WITH a ORDER BY a.id LIMIT 30 MATCH (a)-[:LIKES]->(q:Q) RETURN a.id, q.id` runs on the graph-values fixture database
- **THEN** it returns the likes of the first 30 persons (6 rows), where native `v0.22.1` returns the first 30 persons that like a `Q` (30 rows)

#### Scenario: Skip and limit of a WITH followed by a join
- **WHEN** `MATCH (a:P) WITH a ORDER BY a.id SKIP 5 LIMIT 10 MATCH (a)-[:L]->(o:O) RETURN a.id` runs over an in-memory graph where only every fifth person has an `L` edge, with statistics that choose a build-to-probe semi mask
- **THEN** the result is the persons 5 and 10, with 1 and 3 workers

## MODIFIED Requirements

### Requirement: Placeholder passes are disclosed
A native pass not yet implemented SHALL be present in the sequence as a placeholder that returns its input unchanged. The optimizer support output SHALL list each placeholder by its native name. A placeholder MUST NOT be reported as implemented, and it MUST be used only where skipping the pass preserves query results.

#### Scenario: Placeholders listed
- **WHEN** the optimizer support entries are read
- **THEN** each native pass has exactly one entry, marked implemented, partial, or placeholder, matching the status the pass reports in the trace, where a partial entry lists its placeholder sub-rules, the placeholder entries include the correlated-subquery, unwind, foreign-join, order-by pushdown, and aggregate-key dependency passes, and the group-key predicate pass is implemented

#### Scenario: Placeholder preserves results
- **WHEN** a benchmark plan is optimized with every placeholder pass
- **THEN** the interpreter returns the reference result
