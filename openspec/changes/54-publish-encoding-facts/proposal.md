# Proposal

Depends on: 53-migrate-semantic-oracle-tests.

## Why

The ASCII string fast paths never run, because no producer marks a column as ASCII:
every string input is `UNKNOWN`. Storage can compute the fact once per dictionary or
column chunk instead of per row.

## What Changes

- Storage computes ASCII-only, maximum byte length and null count once per string
  dictionary and per column chunk at decode time, in a single pass using the kernel
  flavor chosen by change 49.
- The facts travel with the vector as per-batch metadata. They are never recomputed
  per row.
- Facts are conservative: `UNKNOWN` is always safe. A wrong `ASCII` fact is a
  correctness bug, so differential tests cover mixed, non-ASCII and invalid UTF-8
  data.
- `EXPLAIN CODEGEN` and profiles report how many rows took the ASCII path.

## Non-goals

Dictionary predicate evaluation (change 55).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `function/byte-strings`, `storage/native-node-scan`: encoding facts.

## Impact

`storage`, `common`, `function`.
