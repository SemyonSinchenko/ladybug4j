# Proposal

Depends on: 124-add-timestamp-types.

## Why

INTERVAL completes the temporal types. Date and timestamp arithmetic (`date + interval`,
`timestamp - timestamp`) is part of the type itself, not of the function library. The
rest of the temporal function set (extraction, truncation, formatting) arrives in the
functions phase (change 145).

## What Changes

- For INTERVAL, implement each of the following:
  - native decode for every codec the type uses at `v0.22.1` (fixture-tested);
  - binding with the native coercion rules, including interval literals and casts from
    strings;
  - comparisons, and the arithmetic operators from change 119 for
    DATE/TIMESTAMP ± INTERVAL, INTERVAL ± INTERVAL, INTERVAL × / ÷ numeric, and
    DATE/TIMESTAMP − DATE/TIMESTAMP, with native overflow and normalization rules;
  - query-parameter setters and mappings (change 120);
  - Arrow export mapping (change 35), including the native microsecond-precision rule;
  - key encoding for aggregate, DISTINCT and ORDER BY (changes 43–45) through the
    per-type operations of change 106.
- Update the contract `Types` table support levels. The maintainer approves contract
  edits.
- Exhaustive switches (change 30) list every site to extend; none may be skipped
  with `default`.
- **Tests:** unit tests over in-memory sources, plus compatibility fixtures for decode
  and for any native-defined edge semantics (overflow, normalization, month/day
  arithmetic).

## Non-goals

Temporal functions beyond operators and casts (change 145); explicit Vector API kernels
(the kernel decision records, `docs/not-for-humans/kernel-decisions.md`); types outside this change.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/contract-surface`, `storage/native-node-scan`, `binder/query-binding`, `expression/scalar-engine`, `main/arrow-export`.

## Impact

`common`, `storage`, `binder`, `function`, `expression`, `main`. Support-matrix:
INTERVAL moves from CATALOG to QUERY.
