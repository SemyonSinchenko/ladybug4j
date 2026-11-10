# Spec Delta

## ADDED Requirements

### Requirement: Parameters are execution constants
A query parameter in a generated region SHALL read its value from a typed constant slot filled for each execution. The cache key SHALL contain the parameter's slot type and never its value, and a parameter node SHALL NOT be merged with a literal or another parameter. Parameter values MUST NOT appear in generated source.

#### Scenario: Values share a class across executions
- **WHEN** a prepared statement whose fused filter compares a column with `$id` runs with `id` = 1 and then `id` = 2, both `INT64`
- **THEN** both executions use the same generated class with no second compilation, and each returns the rows for its own value

#### Scenario: Hostile string parameter
- **WHEN** a string parameter's value contains quotes, backslashes, `*/` and Java source text
- **THEN** generated source does not contain the value, and the result equals the scalar evaluator's

#### Scenario: Parameter type is part of the key
- **WHEN** the same query text runs once with an `INT64` parameter and once with a `STRING` parameter in a fusable position
- **THEN** the two regions have different cache keys
