# Proposal: Compute a 128-bit decimal quotient once per row

Status: draft stub, from change 365 (2027-01-01); not implemented; unplaced.

## Why

A 128-bit kernel result is a pair of definitions, `...Low` and `...High`, and the interpreter and
fused stages call both per row. For cheap operations C2 shares the common work. For decimal `/`
(`divideDecimal128To128Low`/`High`, change 365) it cannot. Each definition runs the whole decimal
long division in `DecimalDivision`, and a negative quotient's High runs it a third time to carry
the negation. The pair therefore costs about 2.5 divisions per row.

Smoke measurement from change 365 (`DecimalDivideBenchmark`, AWS c7i.4xlarge, Intel Xeon
Platinum 8488C, 16 vCPUs, JDK 25.0.4.1, JMH smoke preset: 1 fork, 3 measurement iterations,
warm JVM, one thread, 1024 rows per operation, half of the quotients negative):

| Shape | definitions (Low + High) | one magnitude per row | `BigDecimal.divide` HALF_UP |
|---|---|---|---|
| `DECIMAL(4, 1) / DECIMAL(4, 1)` to `DECIMAL(10, 6)` (one-word result) | 12201 ns | 11444 ns | 17896 ns, 64 KB/op |
| `DECIMAL(18, 2) / DECIMAL(18, 2)` to `DECIMAL(38, 20)` | 83788 ns | 32860 ns | 120396 ns, 381 KB/op |
| `DECIMAL(38, 10)` / divisors above `2^64` to `DECIMAL(38, 6)` | 83811 ns | 32879 ns | 119369 ns, 399 KB/op |

The shipped definitions allocate nothing and beat `BigDecimal`. On 128-bit results they are
still about 2.5 times the one-division floor (82 ns against 32 ns per row). One fork on one host
is a smoke result, not a conclusion.

## What Changes (candidate)

1. A kernel-contract form for a 128-bit result that is computed once per row, for example a
   definition that writes both words into a reusable per-batch scratch pair (no object per row),
   or an emitter rule that calls one shared magnitude helper and derives both words from it. The
   form chosen must keep one definition per operation and the definition-body rules (the
   `KernelBodyExtractor` shape).
2. Apply it to decimal `/`, and measure the other 128-bit pairs that repeat costly work
   (`Int128Math` division and remainder, decimal casts lowering a 128-bit scale) for the same
   gain.
3. Measure with at least four forks per cell, in both the interpreted and the fused tier.

## Capabilities

### Modified Capabilities
- `function/numeric` (kernel form only; results unchanged)

## Impact

`function` (definitions, `KernelDescriptors`), `codegen` (`KernelEmitter`,
`InterpreterKernelGenerator`, `StageBytecodeEmitter`), kernel golden and coverage tests, and
allocation-budget cases.
