## MODIFIED Requirements

### Requirement: Unsupported constructs fail before planning output
The planner SHALL have one unsupported-plan support entry. The following constructs SHALL fail through it, naming the construct: the optional-match primary-key lookup leg, grouped reachable counts, DDL, DML, and write plans. Planning a statement that contains one MUST throw `UnsupportedFeatureException` before a plan is produced.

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

### Requirement: Table function call plan
A bound call clause SHALL plan as a `TABLE_FUNCTION_CALL` leaf holding the bound rows, with one unflat group of its output variables in column order. A call after earlier reading clauses SHALL join their plan by a cross product, and the clause's predicate SHALL apply as filters of its conjuncts above it.

#### Scenario: Call after a match
- **WHEN** `MATCH (p:Person) CALL show_tables() RETURN count(*)` is planned
- **THEN** the plan crosses the match plan with the table function call, and over an empty `Person` table the count is 0, as natively
