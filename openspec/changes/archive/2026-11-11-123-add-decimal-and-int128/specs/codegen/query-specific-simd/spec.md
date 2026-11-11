# Spec Delta

## ADDED Requirements

### Requirement: Exact numeric types in generated stages
Generated stages SHALL compute `DECIMAL` values in the Java primitive of their physical type, and `INT128` and `UINT128` values as pairs of `long` words in a slot type of their own. A `DECIMAL` with precision 18 or less SHALL never be widened to 128 bits unless its operation's native result type is 128-bit. A decimal's precision bound and rescaling factor SHALL be compile-time constants of the stage, and the logical type, precision and scale SHALL be part of the stage cache key.

#### Scenario: Decimal filter and projection
- **WHEN** `MATCH (n:T) WHERE n.d > n.e RETURN n.d + n.e, -n.d` is run in eager mode with `d` a `DECIMAL(9, 2)` and `e` a `DECIMAL(9, 4)`
- **THEN** the filter and projection run generated over `DECIMAL(11, 4)` and `DECIMAL(12, 5)` operands, native's comparison and sum types, the comparison's rescaling of `d` is a multiplication by the constant 100, no 128-bit slot is used, and results and errors equal the scalar evaluators'

#### Scenario: 128-bit arithmetic generated
- **WHEN** `MATCH (n:T) WHERE n.big > 0 RETURN n.big * 3, n.big + n.i64` is run in eager mode over values with carries between words and an overflowing row
- **THEN** the filter and projection run generated, results equal the scalar evaluators', and the overflow is raised at the same row

#### Scenario: Precision and scale separate cache keys
- **WHEN** the same expression shape is compiled over `DECIMAL(9, 2)` and over `DECIMAL(9, 3)` columns
- **THEN** the two regions have different stage cache keys and different constants

#### Scenario: Exact numeric constants
- **WHEN** a region with an `INT128` parameter of 2^100 and a folded `DECIMAL(5, 2)` constant is compiled
- **THEN** the constant slots hold the exact words and scaled integer, and the generated source contains no value text of either constant
