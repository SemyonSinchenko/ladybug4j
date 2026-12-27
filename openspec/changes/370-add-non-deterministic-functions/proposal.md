# Proposal: Non-deterministic functions

Status: draft stub from change 320 (2026-12-27), split from the original numeric-library stub;
scope to be designed.

## Why

`RANDOM`, like `GEN_RANDOM_UUID` (unsupported since legacy 158), is non-deterministic: constant
folding, the result cache and the stage cache need a rule for it before either can exist.

## What Changes

- A determinism flag on function descriptors: never folded, cached or deduplicated across rows.
- `RANDOM()` and `GEN_RANDOM_UUID()` under that rule, with a seed option for tests.

## Capabilities

### Modified Capabilities
- `function/registry`, `function/numeric`, `binder/query-binding`

## Impact

`function`, `binder` folding, `codegen` caches.
