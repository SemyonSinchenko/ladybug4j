# Proposal: Plan key lookups and expression equi-joins

Status: draft stub, from the audit of upstream LadybugDB issues against ladybug4j (2026-12-30). Toy repros were run on a database built by native v0.22.1 and read by ladybug4j; not implemented; unplaced.

## Why

| upstream | query | ladybug4j plan |
|---|---|---|
| #1727 | `p.ID IN [7, 42]`, `p.ID = 7 OR p.ID = 42` | full SCAN_NODE_TABLE + FILTER (`p.ID = 7` alone is a PRIMARY_KEY_SCAN_NODE_TABLE) |
| #1801 | INT32 primary key, `p.ID = 2` | FILTER `CAST(p.ID, INT64) = 2` over a full scan: the column is cast up instead of the literal down |
| #1349, #822 | `UNWIND $rows AS r MATCH (a:N {id: r.src}), (b:N {id: r.dst})` | two full node scans in a CROSS_PRODUCT, then filters (quadratic memory) |
| #1625 | `MATCH (a:N), (b:N) WHERE b.id = a.id + 1` | CROSS_PRODUCT + FILTER |

## What Changes (candidate)

1. A primary-key lookup over a key list for IN over constants/parameters and OR of key equalities
   (deduplicated, NULL elements three-valued) (#1727).
2. Cast an in-range integer literal or parameter to the key column's type so the lookup rule fires
   (#1801).
3. A key equality between a node and a value of an earlier row plans as a per-row key lookup or a
   hash join, never a cross product of full scans (#1349).
4. Equalities between expressions over disjoint sides become hash joins with computed keys (#1625).

5. (From the lance-csr review, #345 and #353, 2026-12-30; not verified here.) A comparison of a
   timestamp column with a constant datetime of another unit or zone casts the literal to the
   column's unit, with exact bounds for a value between ticks (adjust against the preceding tick,
   also before 1970), instead of casting the column; then zone maps and owned predicates apply.

## Scope

binder (comparison casts), optimizer (key lookup rules), planner (join-condition extraction). Plan tests; a smoke measurement for 3 and 4.
