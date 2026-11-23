## MODIFIED Requirements

### Requirement: Floating types in generated stages
Generated stages SHALL read, compute and write `FLOAT` and `DOUBLE` values as Java `float` and `double` in their own width, with a slot type for each, so a `FLOAT` value is never widened to `double` between two `FLOAT` operations. Literal and parameter slots of these types SHALL hold the value's exact bit pattern. The slot type SHALL be part of the stage cache key.

#### Scenario: Floating filter and projection
- **WHEN** `MATCH (n:T) WHERE n.d < 0.5 RETURN n.f * n.f, n.d / n.i64` is run in eager mode over rows holding NaN, -0.0, infinities and zero divisors
- **THEN** the filter and projection run generated, the filter drops NaN rows as the IEEE `<` of expression/scalar-engine requirement "Floating comparisons are IEEE" does, where native's `<` selects them, and result bit patterns equal the scalar evaluators'

#### Scenario: Floating type separates cache keys
- **WHEN** the same expression shape is compiled over `FLOAT` and over `DOUBLE` columns
- **THEN** the two regions have different stage cache keys and are compiled separately

#### Scenario: Floating constants keep their bits
- **WHEN** a region with the `DOUBLE` parameter -0.0 and the literal `1e400` is compiled
- **THEN** the constant slots hold -0.0 and +inf exactly, and the generated source contains no value text of either constant

### Requirement: Exact numeric types in generated stages
Generated stages SHALL compute `DECIMAL` values in the Java primitive of their physical type, and `INT128` and `UINT128` values as pairs of `long` words in a slot type of their own. A `DECIMAL` with precision 18 or less SHALL never be widened to 128 bits unless its operation's bound result type is 128-bit. A decimal's precision bound and rescaling factor, and the operand factors of an exact comparison of mismatched exact types, SHALL be compile-time constants of the stage, and the logical type, precision and scale SHALL be part of the stage cache key.

#### Scenario: Decimal filter and projection
- **WHEN** `MATCH (n:T) WHERE n.d > n.e RETURN n.d + n.e, -n.d` is run in eager mode with `d` a `DECIMAL(9, 2)` and `e` a `DECIMAL(9, 4)`
- **THEN** the filter and projection run generated over `DECIMAL(11, 4)` and `DECIMAL(12, 4)` operands, native's comparison type and the sum type of binder/query-binding requirement "Decimal arithmetic result types", the comparison's rescaling of `d` is a multiplication by the constant 100, no 128-bit slot is used, and results and errors equal the scalar evaluators'

#### Scenario: 128-bit arithmetic generated
- **WHEN** `MATCH (n:T) WHERE n.big > 0 RETURN n.big * 3, n.big + n.i64` is run in eager mode over values with carries between words and an overflowing row
- **THEN** the filter and projection run generated, results equal the scalar evaluators', and the overflow is raised at the same row

#### Scenario: Precision and scale separate cache keys
- **WHEN** the same expression shape is compiled over `DECIMAL(9, 2)` and over `DECIMAL(9, 3)` columns
- **THEN** the two regions have different stage cache keys and different constants

#### Scenario: Exact numeric constants
- **WHEN** a region with an `INT128` parameter of 2^100 and a folded `DECIMAL(5, 2)` constant is compiled
- **THEN** the constant slots hold the exact words and scaled integer, and the generated source contains no value text of either constant

#### Scenario: Mixed exact comparisons generated
- **WHEN** an `INT128` column is compared with a `UINT128` column and a `DECIMAL(38, 2)` column with a `DECIMAL(38, 20)` column, as a filter and as a projection in eager mode
- **THEN** the comparisons run generated, and results equal the scalar evaluators' and the exact comparison of the values
