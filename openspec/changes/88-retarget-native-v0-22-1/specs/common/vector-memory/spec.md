# Spec Delta

## MODIFIED Requirements

### Requirement: Native layout of MAP and UNION types
A `MAP(K, V)` type SHALL have physical type `LIST` with child `STRUCT(KEY K, VALUE V)`. A `UNION` type SHALL have physical type `STRUCT` with a first field `tag` of type `UINT16`, followed by its members in declaration order. Both follow native `v0.22.1`.

#### Scenario: MAP children
- **WHEN** `MAP(STRING, INT64)` is built
- **THEN** its physical type is `LIST` and its child is `STRUCT(KEY STRING, VALUE INT64)`

#### Scenario: UNION tag field
- **WHEN** `UNION(x INT64, y STRING)` is built
- **THEN** its physical type is `STRUCT`, its fields are `tag UINT16`, `x INT64`, `y STRING`, and its rendered name omits the tag

### Requirement: Native type names
A logical type SHALL render its name as native `v0.22.1` `LogicalType::toString` does: `DECIMAL(p, s)`, `child[]`, `child[n]`, `STRUCT(name type, ...)`, `MAP(K, V)`, `UNION(name type, ...)` without the tag field, and the bare name for every other type.

#### Scenario: Rendered names
- **WHEN** the types of the extra-info shape scenario are rendered
- **THEN** they read `DECIMAL(18, 3)`, `INT64[]`, `STRING[3]`, `STRUCT(a INT64, b STRING)`, `MAP(STRING, INT64)`, and `UNION(x INT64, y STRING)`
