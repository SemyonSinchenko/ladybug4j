# Proposal: Decimal modulo without casting the operands to the result type

Status: draft stub, from change 365 (2027-01-01); not implemented; unplaced.

## Why

Native `v0.22.1` types `DECIMAL(p1, s1) % DECIMAL(p2, s2)` as
`DECIMAL(min(38, min(p1 - s1, p2 - s2) + max(s1, s2)), min(p, max(s1, s2)))`
(`DecimalModulo::resultingParams`) and, because the overload sets `matchToOutputLogicalType`,
casts both operands to that result type before the operation. A non-decimal operand is first cast
to the other operand's decimal type. The result type is right: a remainder's magnitude is below
the divisor's and at most the dividend's. Casting the operands to it is a defect, because an
operand with more integer digits than the result fails the cast before any remainder is computed.
Native captures (released `liblbug` of the tag):

| Query | Native outcome |
|---|---|
| `CAST(123.45 AS DECIMAL(5, 2)) % CAST(1000 AS DECIMAL(6, 0))` | `Overflow exception: Decimal Cast Failed: input 1000 is not in range of DECIMAL(5, 2)` |
| `CAST(99.99 AS DECIMAL(4, 2)) % CAST(100 AS DECIMAL(3, 0))` | `Overflow exception: Decimal Cast Failed: input 100 is not in range of DECIMAL(4, 2)` |
| `CAST(123 AS DECIMAL(3, 0)) % CAST(1.5 AS DECIMAL(2, 1))` | `Overflow exception: Decimal Cast Failed: input 123 is not in range of DECIMAL(2, 1)` |
| `CAST(12.345 AS DECIMAL(5, 3)) % CAST(0.1 AS DECIMAL(2, 1))` | `Overflow exception: Decimal Cast Failed: input 12.345 is not in range of DECIMAL(4, 3)` |
| `CAST(7.5 AS DECIMAL(4, 2)) % 1000`, `1000 % CAST(7.5 AS DECIMAL(4, 2))` | `Overflow exception: To Decimal Cast Failed: 1000 is not in DECIMAL(4, 2) range` |

The mathematically defined results are 123.45, 99.99, 0.0, 0.045 and 7.50 / 2.50. Ladybug4j
binds `%` as native does (the `function/numeric` scenario "Remainder, negation and division" pins
`%(n.d4,CAST(n.i64, DECIMAL(4, 1)))`), so it reproduces these failures. Change 365 found this and
left it out of its scope, which is decimal aggregates and `/`.

## What Changes (candidate)

1. Keep native's result type. Cast the operands only to `DECIMAL(38, max(s1, s2))`, as `/`
   widens them, or rescale them without a precision bound, and type an integer operand as
   `DECIMAL(digits, 0)`, as `+` and `*` already do.
2. One remainder definition per result width over the widened operands. The result is bounded by
   construction, so the definition has no overflow path.
3. Record the native defect in `fixtures/native-v49/provenance/upstream-defects.md`, and add
   binder corpus entries (`beyond-native`, `native-failure: defect`) plus query tests for the
   cases above.

## Capabilities

### Modified Capabilities
- `function/numeric` ("Decimal multiplication, remainder and division types", "Decimal
  arithmetic and cast evaluation")

## Impact

`binder` (`ExpressionBinder.decimalArithmetic`), `function` (remainder definitions and
descriptors), the binder corpus, `KernelDescriptorsTest` golden, `KernelCoverageTest`.
