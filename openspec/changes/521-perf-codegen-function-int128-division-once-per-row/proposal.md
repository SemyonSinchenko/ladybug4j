# Proposal: Compute 128-bit integer quotients and remainders once per row

Status: draft stub, from change 514 (2027-01-01); not implemented; unplaced.

## Why

Change 514 added the carrying two-word kernel form (`<name>Wide` returns the high word and hands
the low word to its `ErrorSink`) and applied it to the 128-bit decimal quotient and remainder, which
went from 82 to 32 ns per row, the one-division floor. Its `Int128DividePairBenchmark` found the
same repeated work in the `INT128` division: the `divideInt128Low`/`High` pair costs 18,634 ns per
1,024 rows with divisors below 2^64 and 22,985 above, against 8,543 and 11,106 for the `Low`
definition alone (AWS `c7i.4xlarge`, JDK 25.0.4.1, 4 forks, warm, one thread). C2 does not share
the two `Int128Math` divisions. Change 512's record shows the same for the 128-bit decimal
downscale pair, which lost to one inline division on sign-only high words.

## What Changes (candidate)

1. Carrying definitions for the `INT128` division and remainder (`divideInt128`, `moduloInt128`)
   and for their `ByMagicLow`/`ByMagicHigh` overloads, which the fused emitter's constant-divisor
   path calls; the `ByMagic` rule of the kernel-emitter spec then names a `ByMagicWide` form.
2. Measure the fallible 128-bit decimal downscale and decimal-to-`INT128` cast pairs the same way,
   and convert those that repeat their division.
3. Infallible pairs need a sink to carry: decide whether the carrying form may take one for an
   infallible kernel, or whether those stay pairs.
4. 4-fork JMH in both tiers against the pair, in the same session.

## Capabilities

### Modified Capabilities
- `codegen/kernel-emitter` ("Constant divisors use their reciprocal", "A two-word result may be
  computed once per row")

## Impact

`function` (`Int128Definitions`, `DecimalDefinitions`, descriptors), `codegen`
(`StageBytecodeEmitter` constant-divisor path), interpreter generation, folding, kernel golden tests.
