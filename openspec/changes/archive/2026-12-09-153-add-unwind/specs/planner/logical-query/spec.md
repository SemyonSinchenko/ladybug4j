## MODIFIED Requirements

### Requirement: Unsupported constructs fail before planning output
The planner SHALL have one unsupported-plan support entry. The following constructs SHALL fail through it, naming the construct: the optional-match primary-key lookup leg, grouped reachable counts, `UNION`, table functions, DDL, DML, and write plans. Planning a statement that contains one MUST throw `UnsupportedFeatureException` before a plan is produced.

#### Scenario: Optional match placeholder
- **WHEN** the planner is given a bound statement whose optional leg native would plan as a primary-key lookup
- **THEN** planning fails with the unsupported-plan diagnostic naming the optional-match primary-key lookup, and any other optional leg produces a plan

#### Scenario: Subqueries are planned
- **WHEN** the planner is given a bound statement with an `EXISTS` or `COUNT` subquery
- **THEN** it produces a plan, where it previously failed through the unsupported-plan entry

#### Scenario: Placeholder audit
- **WHEN** the proposal placeholder audit runs
- **THEN** the planner placeholder resolves to one support entry and every listed construct fails through `UnsupportedFeatureException`

## ADDED Requirements

### Requirement: UNWIND plans
An unwind clause SHALL plan as native `planUnwindClause`: over a dummy scan when it opens the query, otherwise over the plan before it, with every group its list depends on flattened first, and its alias in a new unflat group. Optimizer passes SHALL treat it as native does: filters, limits and distinct removal do not pass it, projection push-down keeps the properties its list reads, and its cardinality is its child's.

#### Scenario: Unwind over a match
- **WHEN** `MATCH (a:N) UNWIND [a.id, a.id * 10] AS x RETURN a.name, x` is planned
- **THEN** the unwind's child flattens the group of `a`, and the alias `x` is the only expression of a new unflat group
