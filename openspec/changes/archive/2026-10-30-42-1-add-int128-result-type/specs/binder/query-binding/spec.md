## MODIFIED Requirements

### Requirement: Benchmark logical types
The binder SHALL type expressions with `INTERNAL_ID`, `INT64`, `STRING`, `DATE`, and `BOOLEAN`, each with nullability. `DATE` values SHALL use the native physical form (signed 32-bit days since 1970-01-01). `TIMESTAMP` properties SHALL bind with their type, but every expression operation on them MUST fail as an explicit unsupported feature.

#### Scenario: DATE property type
- **WHEN** `p.birthday` is bound
- **THEN** its logical type is `DATE` with an `INT32` physical representation

#### Scenario: TIMESTAMP operation unsupported
- **WHEN** a query compares `p.creationDate` with any value
- **THEN** binding fails with the stable unsupported-feature diagnostic before planning

#### Scenario: Other parsed literal types unsupported
- **WHEN** a query uses a `DOUBLE` or `UINT128` literal in an expression
- **THEN** binding fails with the stable unsupported-feature diagnostic unless native rules would reject it first

### Requirement: Immutable typed constants
String literals SHALL bind to validated immutable UTF-8 constants interned by one binding-scoped constant pool; integer literals to `INT64` constants, or to `INT128` constants when the value is outside the `INT64` range, as native `transformIntegerLiteral` does; `DATE` constants to their day count; boolean and null literals to typed constants. Literal unique names SHALL follow the native `_<id>_<value>` form.

#### Scenario: Unicode string constant
- **WHEN** a `WHERE` compares a property with a multibyte string literal
- **THEN** the bound constant holds the exact UTF-8 bytes, encoding fact, and native hash, and no executable node holds a `String`

#### Scenario: Shared constant
- **WHEN** the same string literal occurs twice in one statement
- **THEN** both bound constants reference the same immutable pooled constant

#### Scenario: Integer literal beyond INT64
- **WHEN** `RETURN 9223372036854775808` and `RETURN -170141183460469231731687303715884105728` are bound
- **THEN** each item is an `INT128` constant holding the exact value, named by the native rule

## ADDED Requirements

### Requirement: Result-only types are never inputs
A value whose logical type has the `RESULT` support class SHALL be allowed only as a returned projection item. Using it as an argument of a function, operator, or aggregate, in a `WHERE`, or as an ordering, grouping, or `DISTINCT` key SHALL fail at binding with the stable unsupported-types diagnostic naming the type and the expression.

#### Scenario: Returned INT128 literal
- **WHEN** `RETURN 170141183460469231731687303715884105727 AS big` is bound
- **THEN** binding succeeds with one `INT128` result column named `big`

#### Scenario: INT128 as an input
- **WHEN** a query compares an `INT128` literal with `1`, orders by it, returns it with `DISTINCT`, or passes it to `COUNT`
- **THEN** binding fails with the stable unsupported-types diagnostic naming `INT128`
