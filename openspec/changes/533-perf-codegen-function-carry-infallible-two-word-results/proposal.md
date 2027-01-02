# Proposal: Compute infallible two-word results once per row

Status: draft stub, from change 521 (2027-01-01); not implemented; unplaced.

## Why

Changes 514 and 521 made the fallible 128-bit quotients, remainders and downscales carrying: one
`<name>Wide` definition returns the high word and hands the low word to its `ErrorSink`. The carrying
form needs a sink, so infallible two-word kernels stayed `Low`/`High` pairs, and several of them still
repeat a 128-bit factor division per word: `floorDecimal128`, `ceilDecimal128` and
`castDecimal128ToInt128` (both words run `DivisorMagic.divideByFactorLow`, the high word
`divideByFactorHigh` as well). Change 512's record measured the 128-bit `FLOOR` pair at 17,421-18,277 ns
per 2,048 rows on sign-only high words, above one inline `Int128Math` division (14,259-19,956), because
the pair computes the quotient per word (AWS `c7i.4xlarge`, JDK 25.0.4.1, 4 forks).

## What Changes (candidate)

1. Decide how an infallible kernel carries: take the stage frame's and interpreter's sink although it
   never fails (no failure companion, still `throwFree`), or a separate worker-local carry slot.
2. Convert the infallible pairs that repeat a division (`FLOOR`, `CEIL`, the decimal-to-`INT128` cast),
   after a 4-fork JMH of pair against carrying in the same session.
3. Keep every pair whose words share no costly work (additions, one-word casts).

## Capabilities

### Modified Capabilities
- `codegen/kernel-emitter` ("A two-word result may be computed once per row")

## Impact

`function` (`DecimalDefinitions`, `KernelEmitter`, descriptors), `codegen` (`StageBytecodeEmitter`),
interpreter generation, folding (`ExactScalars`), kernel tests.
