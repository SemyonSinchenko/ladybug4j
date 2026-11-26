## MODIFIED Requirements

### Requirement: Query-part planning over a previous plan
The planner SHALL plan a normalized single query by planning its parts in order into one plan, as native `planSingleQuery` and `planQueryPart` do. Each part plans its reading clauses on top of the previous plan, then its projection body, then a filter for its projection-body predicate. A single-part query SHALL produce the same plan as before.

#### Scenario: Benchmark plans unchanged
- **WHEN** the 30 benchmark queries are planned
- **THEN** every logical-plan golden and every reference plan is unchanged

#### Scenario: Two parts thread the previous plan
- **WHEN** a hand-built single query with two parts is planned, where the first part matches `(a:Person)` and projects `a`, and the second matches `(b:Person)` and returns `b.ID`
- **THEN** the second part's graph is planned in a new context and combined with the first part's projection by a cross product, and the first part's projection precedes it in the plan

#### Scenario: Projection-body predicate
- **WHEN** a part carries a projection-body predicate
- **THEN** a filter for it is placed directly above that part's projection body and below the next part's operators; the body's last operator is its `LIMIT` when the body has `SKIP` or `LIMIT`, else its `DISTINCT` when it is `DISTINCT` without `ORDER BY`, else its projection

#### Scenario: Predicate after SKIP or LIMIT
- **WHEN** `MATCH (a:Person) WITH a ORDER BY a.ID LIMIT 10 WHERE a.ID > 5 RETURN a.ID` is planned with and without optimization, and run over people with the IDs 1 to 20
- **THEN** the filter reads the `LIMIT` in both plans, and the result is the IDs 6 to 10

#### Scenario: Predicate after DISTINCT
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH DISTINCT b WHERE b.ID > 2 RETURN b.ID` is planned
- **THEN** the filter reads the `DISTINCT`, and the plan validates
