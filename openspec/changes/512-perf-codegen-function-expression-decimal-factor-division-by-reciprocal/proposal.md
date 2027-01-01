# Proposal: Divide by the decimal factor through a reciprocal

Status: draft stub, from change 364 (2027-01-01); not implemented; unplaced.

## Why

Decimal definitions that divide by the `FACTOR` constant `10^k` (`DECIMAL_FLOOR`, `DECIMAL_CEIL`,
casts from a decimal, casts between decimals that lower the scale) pay a hardware division per row
wherever the divisor is not a compile-time literal. A fused stage emits a 64-bit `FACTOR` as a
literal, and C2 turns that division into a multiply-shift itself. The interpreted kernel receives
`FACTOR` per batch, so it divides. The 128-bit definitions call `Int128Math.divideLow`/`divideHigh`
in both tiers, and no literal helps there.

Smoke measurement from change 364 (`DecimalFloorBenchmark`, AWS c7i.4xlarge, Intel Xeon
Platinum 8488C, 16 vCPUs, JDK 25.0.4.1, JMH 1.37 smoke preset: 1 fork, 2x1 s warm-up, 3x1 s
measurement, warm JVM, one thread; `FLOOR` of 2048 values spread over `DECIMAL(18, s)`):

| Form | s=2 | s=4 | s=10 |
|---|---|---|---|
| definition, factor per batch (interpreter) | 5955 ns | 5896 ns | 5899 ns |
| literal divisor (fused stage) | 1940 ns | 1900 ns | 1820 ns |
| `DivisorMagic.quotient`, reciprocal once | 1937 ns | 2554 ns | 2573 ns |
| 128-bit definition, factor per batch | 29620 ns | 20634 ns | 20710 ns |

That is about 2.9 ns per row for the interpreted 64-bit form against 0.9–1.3 ns for the others,
and 10–14.5 ns per row on the 128-bit path. One fork on one host is a smoke result, not a
conclusion.

## What Changes (candidate)

1. `ByMagic` overloads of the factor-dividing decimal definitions, taking the `DivisorMagic`
   reciprocal (64-bit) or `int128Reciprocal` (128-bit, the factor is below 2^63 up to `10^18`)
   as extra constants derived with `FACTOR`. This is one definition per operation: the plain
   overload stays the fallback for factors without a reciprocal.
2. The interpreter derives the reciprocal once per batch (or once per bound expression, since
   `FACTOR` is fixed by the bound types). Fused stages use the reciprocal for 128-bit factors and
   keep the literal for 64-bit ones, unless the measurement shows otherwise.
3. A decision record in `docs/not-for-humans/kernel-decisions.md`, with at least four forks per
   cell, the interpreted and fused tiers, and casts from a decimal as well as `FLOOR`/`CEIL`.

## Capabilities

### Modified Capabilities
- `function/numeric`, `function/casts` (kernel flavors only; results unchanged)

## Impact

`function` (decimal definitions, descriptors), `expression` (interpreted constants), `codegen`
(constant slots), `KernelDescriptorsTest` golden, allocation-budget cases.
