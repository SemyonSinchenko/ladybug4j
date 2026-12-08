# Spec Delta

## MODIFIED Requirements

### Requirement: One rule interface
An optimizer rule SHALL have a unique name, a placement, and a rewrite from a logical plan root to a logical plan root that reads only the plan and a read-only rule context. Built-in opt-in rules and user rules SHALL use this one interface. The built-in opt-in rules SHALL be exactly `TimeRespectingOrderedSteps` and `GeneratedTopK`, in that order.

#### Scenario: Opt-in rules are listed
- **WHEN** the built-in opt-in rules are listed
- **THEN** the list is `TimeRespectingOrderedSteps`, then `GeneratedTopK`, each with its placement, and no pass of the default sequence appears in it

## ADDED Requirements

### Requirement: Generated top-k rule
The built-in opt-in rule `GeneratedTopK`, placed after `TimeRespectingResultForm`, SHALL mark every top-k order-by, and the physical top-k sink of a marked order-by SHALL show `generatedStage` on its `EXPLAIN` line in every compilation mode. The mark SHALL choose only whether code generation builds the top-k stage, never the rows.

#### Scenario: Top-k marked
- **WHEN** `MATCH (t:T) RETURN t.id ORDER BY t.d DESC, t.id LIMIT 25` is optimized with `GeneratedTopK` enabled
- **THEN** the trace lists the rule as changed with a reason line for the order-by, the sink's explain line ends with `generatedStage`, and the rows equal those without the rule
