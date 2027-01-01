# Proposal: Count a primary key as the internal ID after label pruning

Status: draft stub, from change 517 (2027-01-01); not implemented; unplaced.

## Why

The binder ports native `rewritePrimaryKeyToInternalID`: `COUNT(x.ID)` and `COUNT(DISTINCT x.ID)`
of a single-table node count its internal ID, so the plan reads no key column. The decision is taken
while binding, before label pruning. A node written without its label that pruning narrows to one
table (change 517) misses it, and its plan reads the key column and may fetch it by a key lookup
where the labelled form does not. In change 517's single-label removal screen (laptop, LDBC SF0.1,
12 runs, median of the last 5, against the labelled original, rows equal) all 16 variants still
planned differently are this case: q22 1.79x, q14 1.66x, q12 1.58x, q13 1.43x, q19 1.39x, q28 1.38x,
q11 1.35x, q26 1.28x, q18 1.24x, q16 1.18x, six at or below 0.87x.

## What Changes (candidate)

- After label pruning, apply the rewrite to `COUNT` arguments whose node is now single-table,
  matching the `COUNT` overload again for the internal ID's type and keeping the aggregate's unique
  name and rendering (`COUNT(x.ID)`), so projections, `ORDER BY` and `HAVING`-style references still
  resolve.
- Native keeps the creation-time decision; the result is equal (the key is unique and non-null
  wherever the node is bound).

## Impact

`binder` (post-binding rewrites); plans of queries that count an unlabelled node's key.
