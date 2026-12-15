# Proposal

Depends on: 018-add-function-spi, 019-add-aggregate-and-table-function-spi.

Status: draft stub from the 2026-12-11 reset; scope to be designed.

## Why

Common numeric functions do not exist, and several numeric rules copy native behaviour that the
project's later principle ("need not copy questionable native behaviour", 123 I14, 135.15, 135.17)
rejects:

- ABS, FLOOR, CEIL, ROUND, SIGN, SQRT, LN, LOG, trigonometric functions, PI, RANDOM and FACTORIAL
  are absent; an owner was requested three times (changes 121 P5, 122 P2, 123 P10). XOR and bitwise
  operators are missing (119).
- SUM, AVG, MIN and MAX over DECIMAL are not implemented; decimal division returns DOUBLE as in
  native; native decimal result rules and the INT128_MIN failures were ported (123 I2-I5, P7).
- STRING to numeric and boolean casts and run-time STRING to DECIMAL are missing (121 P4).
- Float SUM adds a value m times for multiplicity m (122 P8): O(m) per tuple and naive summation.
  AVG emulates native's x87 80-bit `long double` bit for bit (43 D8, `processor/hash-aggregate`),
  an x86 artifact.
- INTERVAL SUM, AVG, negation, fractional multiplication and remainder are unbound because native
  lacks them (144); Spark, the temporal reference since 145, has several.
- COLLECT and graph values inside lists have no owner (changes 113-115).
- RANDOM, like `GEN_RANDOM_UUID` (unsupported since 158), is the first non-deterministic function:
  constant folding, caching and the stage cache need a rule for it.

## What Changes

- The numeric function library above as SPI definitions with decimal overloads, fusable where the
  definition shape allows.
- SUM, AVG, MIN, MAX over DECIMAL; decimal division with a decimal result; STRING casts.
- XOR and bitwise operators.
- Compensated (Kahan or pairwise) float sums with multiplicity applied as a multiplication; AVG
  correctly rounded, with native's x87 value kept only where the oracle corpus needs it.
- INTERVAL aggregates and negation following Spark semantics.
- COLLECT, and graph values inside lists.
- A determinism rule for RANDOM (and `GEN_RANDOM_UUID`): never folded or cached across rows.
- The numeric reference (Spark ANSI or SQL standard) is named in the design, as 145 did for time.
- Run-time STRING <-> TIMESTAMP/DATE casts (121 P4, 124 P3), binder-inserted casts where native
  casts instead of rejecting (12 D6), and per-table casts for multi-label properties of differing
  types (113).
- Literal typing without native's order-dependent SERIAL/INT64 common type (121 I1).
- Floating MIN/MAX without the per-row NaN rule, so batch reductions apply (135.11, 135.14).
- List gaps: LIST_REDUCE, quantifier and list-comprehension syntax, run-time ARRAY to LIST cast,
  `LIST_POSITION(NULL)`, `list_distinct` and `collect(DISTINCT)` coverage (109, 135.17).
- Temporal gaps under the Spark reference: `strftime`/`strptime` and Spark functions without a
  native name, zone given as a column, DATE upper bound beyond native's two bounds (144, 145).
- Unicode: utf8proc 2.4.0 tables (Unicode 12.1) for the native oracle, JDK Unicode behind a profile
  for other providers (156).

- Replace the x87 80-bit `AVG` finalization (`X87`, legacy change 43) with an exact-sum quotient rounded once to
  `DOUBLE`; the spec no longer requires native bit-for-bit agreement (maintainer decision 2026-12-12). Update
  the native-captured AVG expectations that pin x87 rounding.

## Non-goals

- Arithmetic vector flavors (009); spatial functions (028).

## Capabilities

### Modified Capabilities
- `function/numeric`: functions, casts, decimal arithmetic, determinism rule.
- `function/registry`: non-deterministic descriptors.
- `function/nested`, `function/graph-values`: COLLECT and graph values in lists.
- `function/temporal`: INTERVAL aggregates and negation.
- `processor/hash-aggregate`: decimal aggregates, compensated sums, AVG rounding.
- `binder/query-binding`, `expression/scalar-engine`.

## Impact

`function`, `expression`, `binder`, `processor`, `codegen` (fusability), expression oracle fixtures.
