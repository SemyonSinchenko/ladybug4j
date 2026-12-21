# Proposal

Draft stub from change 059 (2026-12-20); the maintainer places it in the order table.

Depends on: 057-strength-reduce-constant-operands-and-vector-arithmetic (the reciprocal overloads and their per-batch and stage-constant binding).

## Why

059's attribution (laptop, scenario `medium`, 1 worker, async-profiler, both modes) put 52-59 % of
`node-int128-filter` (`a.big % 1000003 < 1000`) and `node-int128-div` (`a.big / 1000000007 > 0`) in
`Int128Math.divideWord`: an `INT128` divided by a constant that fits in 64 bits runs a 128-by-64-bit long division per
value. Both queries are the slowest node queries of the scenario after the string ones. 057 took only the signed
64-bit and narrower widths.

## What Changes

- `ByMagic` overloads of the `INT128` division and remainder for a divisor whose magnitude fits in 63 bits: the high
  word divided through the 64-bit reciprocal, then the 2-by-1 word step through a precomputed reciprocal of the
  normalized divisor (division by invariant integers), with the plain definition for other divisors; values and
  failures equal to the plain definitions.
- Bound with JMH first (the 057 harness, `INT128` dividends), then the scenario gate on `node-int128-filter`,
  `node-int128-div` and `node-decimal` at 1 and 8 workers, eager and interpreted, with a HEAD-vs-HEAD noise cell and
  four rounds; a kernel decision record.

## Impact

`function` arithmetic definitions and `DivisorMagic`; `codegen` stage constants; the interpreter kernel generator.
