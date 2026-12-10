# Proposal

Depends on: 156-add-remaining-string-functions, 156-2-complete-string-functions.

Status: draft for discussion, written on the maintainer's request of 2026-12-10; proposed (not
approved) on 2026-12-10 when the maintainer asked whether the string functions have an ASCII fast
path. The number is provisional until the maintainer places it in the order table. It is a
performance change; the current direction is function parity first, so it may wait.

## Why

Change 156's string functions handle ASCII per byte: the case functions branch on each byte below
`0x80`, and the grapheme functions copy native's ASCII prefix scan byte by byte (that scan is
observable: on an ASCII prefix `SUBSTR`, `ARRAY_EXTRACT` and `SIZE` count bytes). There is no
whole-value check and no bulk path. `AGENTS.md` prefers word-at-a-time bit manipulation and bulk
little-endian loads over byte-by-byte work in hot paths, but a kernel flavor must earn its place by
measurement.

## What Changes

- An ASCII test eight bytes at a time (`long` loads, `& 0x8080808080808080L`), with a safe tail,
  used where the result only depends on "is this range ASCII": the grapheme functions' prefix scan
  (keeping native's scan length exactly), `SIZE`, `REVERSE`'s choice of byte path, and a bulk path
  for `LOWER`/`UPPER`/`INITCAP` over an all-ASCII value (word-wise case mapping or a bulk copy plus
  per-byte mapping).
- A focused JMH case with the GC profiler: per-byte against word-wise over ASCII, mixed and
  mostly-non-ASCII values of several lengths, interpreted and compiled, with time and allocation
  per operation and the exact scope reported.
- Kept only where it wins, recorded in `docs/not-for-humans/kernel-decisions.md` as the rules for
  new kernel flavors require; otherwise the change archives with its measurement and no code.
- Differential tests: word-wise and per-byte paths return the same values, including the ASCII
  prefix boundary inside a word and values at sliced, unaligned offsets.

## Non-goals

SIMD (Vector API) flavors; changes to native-observable results.

## Capabilities

### Modified Capabilities
- `function/byte-strings` (only if a flavor is kept).

## Impact

`function`; JMH under the `smoke` preset locally, the gate on AWS.
