# Proposal

Depends on: 149-publish-encoding-facts.

## Why

For dictionary-encoded string columns, a predicate such as `=`, `<>`, `CONTAINS` or a
prefix check can be evaluated once per dictionary entry and then applied by code.
For string-heavy filters this is likely a larger win than SIMD.

## What Changes

- The filter (scalar or generated) evaluates the predicate over the dictionary once,
  into a per-dictionary bitmap, then filters rows by code with a fixed-width lookup.
- Results are cached per dictionary for the lifetime of the dictionary lease.
- Applies when the dictionary is smaller than the batch row count times a measured
  factor; otherwise the per-row path runs. The threshold comes from a JMH
  measurement recorded in this change's `design.md`.
- Differential tests against the per-row path cover nulls, empty strings, non-ASCII
  text and every predicate.

## Non-goals

Fusing filters into scans (change 126).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `expression/scalar-engine`, `codegen/query-specific-simd`: dictionary-level evaluation.

## Impact

`expression`, `codegen`, `storage`.
