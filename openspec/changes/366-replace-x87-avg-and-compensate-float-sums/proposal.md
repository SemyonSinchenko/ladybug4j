# Proposal: Replace the x87 AVG and compensate float sums

Status: draft stub from change 320 (2026-12-27), split from the original numeric-library stub;
scope to be designed.

## Why

`AVG` emulates native's x87 80-bit `long double` bit for bit (legacy change 43 D8), an x86
artifact; the maintainer decided on 2026-12-12 that the spec no longer requires native bit-for-bit
agreement. Float `SUM` adds a value m times for multiplicity m (legacy 122 P8): O(m) per tuple and
naive summation.

## What Changes

- `AVG` as an exact-sum quotient rounded once to `DOUBLE`; update the native-captured `AVG`
  expectations that pin x87 rounding.
- Compensated (Kahan or pairwise) float sums, with multiplicity applied as a multiplication.
- A focused JMH case with the GC profiler for the aggregate update path.

## Capabilities

### Modified Capabilities
- `processor/hash-aggregate`

## Impact

`processor` aggregates, `function` aggregate kernels, expectations.
