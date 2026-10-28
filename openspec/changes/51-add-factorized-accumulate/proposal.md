# Proposal

Depends on: 50-add-intersect.

## Why

Native plans that need it, including the q30 shape, use `ACCUMULATE(REGULAR)` over unflat (factorized) chunks. Today only flat-column accumulate exists.

## What Changes

- Unflat and factorized accumulate preserves factorization domains and multiplicity
  instead of flattening.
- Any required flattening is explicit, justified and counted.
- With changes 40–50, the whole LDBC regression set runs. The change 44
  compatibility check is extended to q30.
- **Tests:** factorized inputs of several depths, multiplicity, empty groups, and
  allocation budgets.

## Non-goals

New factorization rewrites.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `processor/pipeline-runtime`: factorized accumulate.

## Impact

`processor`.
