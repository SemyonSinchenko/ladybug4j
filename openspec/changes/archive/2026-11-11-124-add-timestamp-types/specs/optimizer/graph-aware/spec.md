# Spec Delta

## ADDED Requirements

### Requirement: Timestamp zone-map hints
A comparison of a timestamp property with a timestamp constant of the same type, including a constant folded from `timestamp('…')` or a cast of a string constant, SHALL become a pushed predicate under "Zone-map predicate hints", as native converts it. A comparison whose property side carries a cast SHALL get no pushed predicate.

#### Scenario: Window on an extension
- **WHEN** `MATCH (a:Account)-[t:Transfer]->(:Account) WHERE t.ts >= timestamp('2024-06-01 00:00:00') AND t.ts < timestamp('2024-06-02 00:00:00') RETURN count(*)` is optimized
- **THEN** the extension carries both pushed predicates over `t.ts`, and filters still apply them

#### Scenario: Cast property side
- **WHEN** a filter compares a `DATE` property with a `TIMESTAMP` constant
- **THEN** no pushed predicate is attached for it, because the property is cast to `TIMESTAMP`
