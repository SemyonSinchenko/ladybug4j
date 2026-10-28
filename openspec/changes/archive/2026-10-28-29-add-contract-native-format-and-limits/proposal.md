# Proposal

Depends on: 28-add-contract-type-table.

## Why

Cross-cutting native-format facts and engine limits are spread across at least 26
files. A human cannot check page geometry, padding, null-mask polarity, or codec
support in one place.

## What Changes

- **`NativeFormat.java`:** storage version; page size; node group size; header magic;
  endianness and LP64 assumptions; null-mask polarity and the inversion rule;
  alignment and padding rules; the codec table (native ID → support level); and the
  index-kind table.
- **`Limits.java`:** batch capacity, maximum string length, default timeouts, and
  default memory-pool fractions (used from change 31 onward).
- Move existing definitions in and update callers. Structure-specific offsets (WAL
  records, metadata structs) stay next to their decoders and fixture tests.
- Both files join `contract/HUMAN_OWNED` and the hash check.
- `support-matrix.json` codec and index rows are generated from the tables.

## Non-goals

Changing any native value; moving per-structure offsets.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/contract-surface`: adds the format and limits tables.
- `format/native-v47`, `storage/indexes`: the constants' source of truth moves.

## Impact

`format`, `storage` and `common`. Behavior is unchanged, which the existing fixture
tests verify.
