# Proposal

Draft stub from change 013-3 (2026-12-17); the maintainer places it in the order table.

Depends on: 013-3-rewrite-aggregation-and-counting (design D2, `RelTableScan.degrees`).

## Why

`CountRelTableOptimizer` rewrites a keyless `COUNT(*)` (or `COUNT(rel._ID)`) over one unfiltered single-label
extension from a property-free node scan into `COUNT_REL_TABLE`, and the processor's `CountRelTable` is a placeholder
(`LBJ-processor-count-rel-table`; processor/relational-operators "Located physical contracts"). So the default
sequence fails such a query with the unsupported-feature diagnostic: `MATCH (:Tag)<-[:Message_hasTag_Tag]-(m:Message)
RETURN count(*)` on LSQB SF1 fails at 1 and 8 workers (013-3 digest runs, host C). No matrix query has this shape (the
harness counts relationships with `COUNT(a.ID)` to avoid the rewrite), which is why 013-3 (C30: implement the native
count placeholders a matrix shape needs) did not take it.

013-3 added the pieces it needs: per-node degrees read from CSR list lengths (`RelTableScan.degrees`), and the
storage already sums them for a range (`RelTableSource.count`), as planner statistics do.

## What Changes

1. A physical `COUNT_REL_TABLE`: an iterative sink summing the visible degrees of every bound node over the
   operator's relationship tables, by morsels of bound offsets as the count-chain runtime does, then a factorized-table
   scan of its one row, as `COUNT_EXTEND_CHAIN` is wired.
2. MODIFIED processor/relational-operators "Located physical contracts": the direct relationship-table count leaves
   the list of contracts that fail; the support matrix entry becomes implemented.
3. Tests: equality with the enumerated count over in-memory graphs with deleted edges and multi-edges, at 1 and
   several workers, and an LSQB-shaped one-hop count over a native fixture.
