## MODIFIED Requirements

### Requirement: Projection body operators
The projection body SHALL be planned with explicit native-ordered operators:
- aggregate-input projection, then aggregate, when the projection aggregates;
- projection and distinct for `DISTINCT`;
- projection and order-by for `ORDER BY`;
- a final projection;
- multiplicity reducer and limit for `SKIP`/`LIMIT`.

A statement without a reading clause SHALL start from a dummy scan. The aggregate SHALL compute each aggregate unique name once, however often the projection repeats it.

#### Scenario: Implicit grouping with order and limit
- **WHEN** benchmark query 11 is planned
- **THEN** the plan aggregates `COUNT(DISTINCT p.ID)` grouped by exactly `o.name` (the binder adds internal-ID keys only for grouped node or relationship variables, and query 11 groups by neither), then orders by `num_e` descending, projects, and applies limit 1

#### Scenario: Result distinct with limit
- **WHEN** benchmark query 5 is planned
- **THEN** the plan applies distinct over `p.firstName, p.lastName`, then a multiplicity reducer and limit 10

#### Scenario: Boolean aggregate comparison
- **WHEN** benchmark query 30 is planned
- **THEN** an aggregate computes `COUNT(DISTINCT c.ID)` without grouping keys and a projection above it computes `GREATER_THAN(COUNT(DISTINCT c.ID), 0)` as `has_self_reply`

#### Scenario: No reading clause
- **WHEN** `RETURN 1 < 2` is planned
- **THEN** the plan is a projection over a dummy scan

#### Scenario: Repeated aggregate
- **WHEN** `MATCH (p:Person) RETURN count(p.ID), count(p.ID), count(*), count(*) AS c` is planned
- **THEN** the aggregate computes `COUNT(p.ID)` and `COUNT_STAR()` once each, and the final projection reads each of them for two columns

## ADDED Requirements

### Requirement: Mixed exact comparisons are no key equalities
An equality bound as an exact comparison of mismatched exact types (binder/query-binding requirement "Exact comparisons of mismatched exact types") SHALL NOT be a primary-key lookup candidate, a primary-key lookup of an optional leg, the key of a secondary index scan, or a pushed column predicate, because its operands are not of the key's type. The filter SHALL apply it.

#### Scenario: No primary-key lookup for a mixed equality
- **WHEN** `MATCH (n:P) WHERE n.k = -1 RETURN n.x` and `MATCH (n:P) WHERE n.k = 340282366920938463463374607431768211455 RETURN n.x` are planned with `k` a `UINT128` primary key
- **THEN** the first plan has no primary-key lookup candidate and a filter applies the equality, and the second, whose constant is a `UINT128`, has the lookup candidate
