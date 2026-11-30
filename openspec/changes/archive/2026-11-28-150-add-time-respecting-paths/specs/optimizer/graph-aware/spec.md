## ADDED Requirements

### Requirement: Time-respecting path rewrite
Before planning, the planner SHALL move each recognized, error-free time-respecting conjunct of a `MATCH` predicate onto its recursive relationship's extend, so a path read only by those conjuncts is not tracked. The rewrite SHALL leave the bound statement unchanged and every other conjunct in place.

#### Scenario: The path-property probe disappears
- **WHEN** c01 is planned
- **THEN** the plan has no `PATH_PROPERTY_PROBE`, no path build sides and no `FILTER` over the path, and its `RECURSIVE_EXTEND` carries the condition

#### Scenario: Endpoint filters stay
- **WHEN** c03 (`a.id < 1000`) is planned
- **THEN** the `a.id` conjunct is still applied to the scan of `a`, and the extend carries the time-respecting condition
