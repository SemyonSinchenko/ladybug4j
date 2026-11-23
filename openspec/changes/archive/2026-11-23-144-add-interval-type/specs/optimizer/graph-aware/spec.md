# Spec Delta

## ADDED Requirements

### Requirement: Interval predicates use no statistics
A comparison over an `INTERVAL` property SHALL get no pushed zone-map predicate and no range-based selectivity estimate, because native `v0.22.1` stores placeholder statistics for the type. The filter SHALL stay in the plan.

#### Scenario: No pushed predicate
- **WHEN** `MATCH (a)-[t:R]->(b) WHERE t.i > interval('1 day') RETURN count(*)` is optimized
- **THEN** the extension carries no pushed predicate over `t.i`, and a filter applies the comparison

#### Scenario: No range estimate
- **WHEN** a filter `n.i >= interval('1 day')` is estimated
- **THEN** the estimate uses the default selectivity for a comparison without a range, and reads no persisted minimum or maximum
