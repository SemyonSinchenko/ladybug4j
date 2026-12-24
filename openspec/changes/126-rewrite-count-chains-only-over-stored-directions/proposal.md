# Proposal

Draft stub from change 110 (2026-12-24); the maintainer places it in the order table.

## Why

A `COUNT(*)` over a chain whose relationship table is stored forward only (`StoredDirections.FWD` in the test
catalog, a native table created with a single storage direction) is rewritten into `COUNT_EXTEND_CHAIN` even when a
hop of the rewritten chain reads the table backward. `PhysicalMapper.physicalHops` then rejects the plan through
`requireDirection` with `LBJ-processor-count-extend-chain` ("does not store the bwd direction"), so a query that the
row plan answers fails as unsupported. Reproduced in 110's tests: `MATCH (a:P)<-[:K]-(b:P)<-[:K]-(c:P)<-[:K]-(d:P)
WHERE id(a) <> id(d) RETURN count(*)` over `K` stored forward only (the forward-written chain is accepted).

## What Changes

- The count-chain rewrites (`CountChains`, `CountExtendTrees`, the anti-edge chain) check that every hop's direction
  is stored, orient the chain the stored way where the arithmetic allows, and otherwise keep the row plan with a
  trace line.
- Tests over forward-only tables for every count-chain shape (chain, tree, unequal ends, anti-edge).

## Impact

`optimizer` (count-chain rewrites), `processor` (mapper check stays as the last guard).
