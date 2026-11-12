# Spec Delta

## MODIFIED Requirements

### Requirement: Aggregation and DISTINCT in WITH
Aggregates, implicit grouping with internal-ID extension of node and relationship keys, and `DISTINCT` in a `WITH` SHALL bind as in `RETURN`. In a later clause, an expression that is a projected aggregate SHALL resolve to that projected column. An aggregate in the `WITH … WHERE` that is not a projected aggregate MUST fail with the native message recorded in the binder corpus, or with `LBJ-binder-unsupported-expressions` where native accepts it.

#### Scenario: Grouped count carried
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a, COUNT(*) AS c WHERE c > 1 RETURN a.ID, c` is bound
- **THEN** the first part groups by `a` and `a._ID`, its predicate compares the projected `COUNT_STAR()`, and the result columns are `a.ID:INT64, c:INT64`

#### Scenario: Projected aggregate in WHERE
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a, b, COUNT(b) AS c WHERE COUNT(b) > 1 RETURN a.ID` is bound
- **THEN** the predicate's operand is the projected aggregate, and no second aggregate is bound

#### Scenario: Aggregate over a dropped variable in WHERE
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a, COUNT(b) AS c WHERE COUNT(b) > 1 RETURN a.ID` is bound
- **THEN** binding fails with `Binder exception: Variable b is not in scope.` and the span of `b` in the WHERE, because the WHERE binds after the scope reset

#### Scenario: Aggregate not projected in WHERE
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a, COUNT(b) AS c WHERE COUNT(a) > 1 RETURN a.ID` is bound
- **THEN** binding fails with `Cannot evaluate expression with type AGGREGATE_FUNCTION.`, the message native raises while executing

#### Scenario: Fresh aggregate in a later projection
- **WHEN** `MATCH (a:Person)-[:knows]->(b:Person) WITH a, b, COUNT(*) AS c RETURN a.ID, c, COUNT(b)` is bound
- **THEN** the final part binds a new aggregate `COUNT(b)` grouped by `a.ID` and `c`, as native gives it a fresh unique name

#### Scenario: Carried aggregate in a later ORDER BY
- **WHEN** `MATCH (a:Person) WITH a, COUNT(*) AS c RETURN a.ID ORDER BY c` is bound
- **THEN** it binds, and the order key resolves to the first part's projected aggregate column instead of failing with "Cannot evaluate expression with type AGGREGATE_FUNCTION."

#### Scenario: Expression over a carried aggregate
- **WHEN** `MATCH (a:Person) WITH a, COUNT(*) AS c WITH a, c + 1 AS d RETURN a.ID ORDER BY d` is bound
- **THEN** it binds, and `d` resolves to the second part's projected column

#### Scenario: Carried aggregate in a later WHERE
- **WHEN** `MATCH (a:Person) WITH a, COUNT(*) AS c WITH a, c WHERE c > 1 RETURN a.ID` is bound
- **THEN** it binds, and the predicate reads the carried column

#### Scenario: Aggregate that is not carried
- **WHEN** `MATCH (a:Person) RETURN a.ID ORDER BY COUNT(*)` is bound
- **THEN** binding fails with "Cannot evaluate expression with type AGGREGATE_FUNCTION.", as native does
