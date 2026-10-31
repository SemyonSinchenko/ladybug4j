## ADDED Requirements

### Requirement: Implemented aggregate overloads
The binder SHALL bind `SUM` and `AVG` over `INT64`, and `MIN` and `MAX` over `BOOL`, `INT64`, `DATE`, and `STRING`, each with and without `DISTINCT`, to overloads with the native `v0.21.1` result types: `INT128` for `SUM`, `DOUBLE` for `AVG`, and the argument type for `MIN` and `MAX`. Their results SHALL be nullable. `COUNT` and `COUNT_STAR` results SHALL stay non-nullable.

#### Scenario: Result types and nullability
- **WHEN** `RETURN SUM(p.ID), AVG(p.ID), MIN(p.birthday), MAX(p.firstName), COUNT(p.ID)` is bound over `MATCH (p:Person)`
- **THEN** the item types are `INT128`, `DOUBLE`, `DATE`, `STRING`, and `INT64`, and only `COUNT` is non-nullable

#### Scenario: No native overload
- **WHEN** `SUM(p.firstName)` or `MIN(p)` is bound
- **THEN** binding fails with the native argument-mismatch message

#### Scenario: Native overload over a type that is not QUERY
- **WHEN** `SUM` or `MIN` is bound over an argument of a type whose support class is not `QUERY`
- **THEN** binding fails with the stable unsupported-types diagnostic
