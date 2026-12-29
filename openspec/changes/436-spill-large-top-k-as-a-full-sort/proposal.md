# Proposal: Spill large top-k as a full sort

Status: draft stub, from the spill-suite analysis against DuckDB of 2026-12-29. Part of the
maintainer's fix batch; not implemented.

## Why

`ORDER BY ... SKIP $skip LIMIT 10` plans as `TOP_K` with bound `skip + limit`, and `OrderBySink`
documents that "a top-k's state is bounded and never spills". The spill suite's so1 and so2 set
`skip` to half the row count, so the bound is the whole input: about 25 M rows at SF1. At SF0.1
(laptop, 86912b8b), so1's top-k stores all 1.57 M rows (323 MB of state, 800 MB high water)
where DuckDB needs 128-192 MB. At SF1, so1 fails with "memory limit, operator 13" (the top-k) and
so2 runs out of memory; DuckDB runs them in 23 s and 28 s with external sorting.

## What Changes (candidate)

- Map a top-k whose bound is large (against the estimated input, the query memory limit, or an
  absolute row threshold; the bound is known at execution once `$skip` is bound) to the full,
  spillable `ORDER_BY` with skip and limit applied by the scan, or let the top-k spill its runs
  like the full sort when it outgrows its share.
- Keep the in-memory top-k for small bounds (LDBC and BI pages).
- Reduce per-row sort state (so1 stores about 205 bytes per row for 2 short strings and 3 ids).

## Gate

so1 and so2 at SF0.1 and SF1 under the spill profile; LDBC, BI and custom top-k queries
unchanged.

## Capabilities

### Modified Capabilities
- `processor` (order-by and top-k), possibly `planner/physical-mapping`

## Impact

`OrderBySink`, the physical mapper's top-k choice.
