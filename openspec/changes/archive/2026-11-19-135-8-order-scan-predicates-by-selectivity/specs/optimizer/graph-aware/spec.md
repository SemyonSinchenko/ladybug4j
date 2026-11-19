# Spec Delta

## ADDED Requirements

### Requirement: Timestamp range selectivity
An ordered comparison of a timestamp property with a folded timestamp literal of the same type SHALL be estimated from the column's persisted range under "Native cardinality estimation", with the literal converted to the column's physical unit (microseconds for `TIMESTAMP` and `TIMESTAMP_TZ`, the type's own unit for `TIMESTAMP_SEC`, `TIMESTAMP_MS` and `TIMESTAMP_NS`), as native `v0.22.1` `literalToDouble` does.

#### Scenario: Window on a timestamp node property
- **WHEN** a filter `p.createdAt >= timestamp('2024-06-01 00:00:00')` is estimated and `createdAt` has a persisted range
- **THEN** the selectivity is the fraction of that range at or above the literal's microseconds, and the estimate equals native's for the same query

#### Scenario: Cast property side
- **WHEN** a filter compares a `DATE` property with a `TIMESTAMP` literal
- **THEN** the estimate equals native's, which strips the cast and compares the column's days with the literal's microseconds, as the optimizer fixture's `range-date-timestamp-literal` case records
