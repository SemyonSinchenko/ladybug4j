# Spec Delta

## ADDED Requirements

### Requirement: Parameterized logical types
A logical type SHALL carry the native extra type information of its type ID: precision and scale for `DECIMAL`, the child for `LIST`, the child and element count for `ARRAY`, ordered named fields for `STRUCT`, `NODE`, and `REL`, key and value for `MAP`, and ordered named fields for `UNION`. A type whose ID needs extra information MUST NOT be constructible without it.

#### Scenario: Every extra-info shape is constructible
- **WHEN** `DECIMAL(18, 3)`, `INT64[]`, `STRING[3]`, `STRUCT(a INT64, b STRING)`, `MAP(STRING, INT64)`, and `UNION(x INT64, y STRING)` are built
- **THEN** each reports its type ID and its extra information, and a nested child such as `STRUCT(a INT64[])[]` reports its children recursively

#### Scenario: Missing extra information is rejected
- **WHEN** a `DECIMAL`, `LIST`, `ARRAY`, `STRUCT`, `MAP`, or `UNION` type is requested from its type ID alone
- **THEN** construction fails deterministically and no type is produced

### Requirement: Native layout of MAP and UNION types
A `MAP(K, V)` type SHALL have physical type `LIST` with child `STRUCT(KEY K, VALUE V)`. A `UNION` type SHALL have physical type `STRUCT` with a first field `tag` of type `UINT16`, followed by its members in declaration order. Both follow native `v0.21.1`.

#### Scenario: MAP children
- **WHEN** `MAP(STRING, INT64)` is built
- **THEN** its physical type is `LIST` and its child is `STRUCT(KEY STRING, VALUE INT64)`

#### Scenario: UNION tag field
- **WHEN** `UNION(x INT64, y STRING)` is built
- **THEN** its physical type is `STRUCT`, its fields are `tag UINT16`, `x INT64`, `y STRING`, and its rendered name omits the tag

### Requirement: Structural type identity
Logical-type equality and hashing SHALL be structural over the type ID and the complete extra information, including field names and order. The hash SHALL be computed once per type, so hashing a deep type costs constant time after construction.

#### Scenario: Structural equality
- **WHEN** two separately built `STRUCT(a INT64, b STRING[])` types are compared
- **THEN** they are equal and have equal hash codes, while `STRUCT(b STRING[], a INT64)` and `STRUCT(a INT64, b STRING[2])` are each unequal to them

### Requirement: Native type names
A logical type SHALL render its name as native `v0.21.1` `LogicalType::toString` does: `DECIMAL(p, s)`, `child[]`, `child[n]`, `STRUCT(name type, ...)`, `MAP(K, V)`, `UNION(name type, ...)` without the tag field, and the bare name for every other type.

#### Scenario: Rendered names
- **WHEN** the types of the extra-info shape scenario are rendered
- **THEN** they read `DECIMAL(18, 3)`, `INT64[]`, `STRING[3]`, `STRUCT(a INT64, b STRING)`, `MAP(STRING, INT64)`, and `UNION(x INT64, y STRING)`

### Requirement: Physical types and support come from the contract
A parameterized type's physical type and support level SHALL come from the contract type table. The one exception is `DECIMAL`, whose physical type SHALL follow native precision bounds: `INT16` up to 4, `INT32` up to 9, `INT64` up to 18, and `INT128` up to 38. A precision above 38, or a scale above the precision, MUST be rejected.

#### Scenario: Decimal physical type by precision
- **WHEN** `DECIMAL(4, 0)`, `DECIMAL(9, 2)`, `DECIMAL(18, 3)`, and `DECIMAL(38, 10)` are built
- **THEN** their physical types are `INT16`, `INT32`, `INT64`, and `INT128`

#### Scenario: Invalid decimal
- **WHEN** `DECIMAL(39, 0)` or `DECIMAL(5, 6)` is requested
- **THEN** construction fails deterministically
