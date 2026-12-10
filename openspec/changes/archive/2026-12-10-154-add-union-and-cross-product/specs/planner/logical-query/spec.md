## MODIFIED Requirements

### Requirement: Unsupported constructs fail before planning output
The planner SHALL have one unsupported-plan support entry. The following constructs SHALL fail through it, naming the construct: the optional-match primary-key lookup leg, grouped reachable counts, table functions, DDL, DML, and write plans. Planning a statement that contains one MUST throw `UnsupportedFeatureException` before a plan is produced.

#### Scenario: Optional match placeholder
- **WHEN** the planner is given a bound statement whose optional leg native would plan as a primary-key lookup
- **THEN** planning fails with the unsupported-plan diagnostic naming the optional-match primary-key lookup, and any other optional leg produces a plan

#### Scenario: Subqueries are planned
- **WHEN** the planner is given a bound statement with an `EXISTS` or `COUNT` subquery
- **THEN** it produces a plan, where it previously failed through the unsupported-plan entry

#### Scenario: Placeholder audit
- **WHEN** the proposal placeholder audit runs
- **THEN** the planner placeholder resolves to one support entry and every listed construct fails through `UnsupportedFeatureException`

### Requirement: Regular queries plan as a list of single queries
The planner SHALL plan every single query of a regular query. Several single queries SHALL be joined by a union under the first single query's columns, as native `createUnionPlan` does, with a distinct over the columns for `UNION`. Each arm SHALL be validated against its own single query.

#### Scenario: Hand-built union
- **WHEN** a bound regular query with two single-part single queries joined by `UNION` is planned
- **THEN** the plan is a distinct over a union of both single queries' plans
