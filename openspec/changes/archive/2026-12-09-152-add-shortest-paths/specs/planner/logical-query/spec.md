## MODIFIED Requirements

### Requirement: Unsupported constructs fail before planning output
The planner SHALL have one unsupported-plan support entry. The following constructs SHALL fail through it, naming the construct: the optional-match primary-key lookup leg, grouped reachable counts, `UNWIND`, `UNION`, table functions, DDL, DML, and write plans. Planning a statement that contains one MUST throw `UnsupportedFeatureException` before a plan is produced.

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

### Requirement: Shortest-path recursive extends
A shortest-path relationship SHALL plan as a recursive extend whose bound pattern carries its search kind, and a weighted one its weight; explain SHALL print the kind, and the weight property in parentheses, in place of the path semantic. A weighted extend's schema SHALL hold the cost after the length and the tracked path's element IDs.

#### Scenario: Explain shows the kind
- **WHEN** `MATCH (a)-[e:E* ALL WSHORTEST(w) 1..3]->(b) RETURN b` is explained
- **THEN** the recursive extend prints `*1..3 ALL_WEIGHTED_SHORTEST(w)` and its schema holds the cost of `e`
