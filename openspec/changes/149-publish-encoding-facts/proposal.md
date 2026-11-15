# Proposal

Depends on: 148-justify-simd-kernels; 126-fuse-filters-into-scans (the in-scan predicates the
encoded comparisons extend).

## Why

The ASCII string fast paths never run, because no producer marks a column as ASCII:
every string input is `UNKNOWN`. Storage can compute the fact once per dictionary or
column chunk instead of per row.

## What Changes

- Storage computes ASCII-only, maximum byte length and null count once per string
  dictionary and per column chunk at decode time, in a single pass using the kernel
  flavor chosen by change 148.
- The facts travel with the vector as per-batch metadata. They are never recomputed
  per row.
- Facts are conservative: `UNKNOWN` is always safe. A wrong `ASCII` fact is a
  correctness bug, so differential tests cover mixed, non-ASCII and invalid UTF-8
  data.
- `EXPLAIN CODEGEN` and profiles report how many rows took the ASCII path.
- **Predicates on encoded values (moved from change 126, maintainer 2026-11-15):** storage also
  publishes per-chunk codec facts (codec, frame-of-reference base, bit width) for the integer,
  date and timestamp codecs of `v0.22.1` (constant, bit-packed with frame of reference, and
  others found by inventory). A comparison with a constant that change 126 evaluates inside the
  scan is rewritten against the encoded domain, for example `ts > c` becomes `packed > c - base`
  per chunk, and evaluated without decoding; a constant outside the chunk's encoded range decides
  the whole chunk.

## Non-goals

Dictionary predicate evaluation (change 150).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `function/byte-strings`, `storage/native-node-scan`: encoding facts.

## Impact

`storage`, `common`, `function`.
