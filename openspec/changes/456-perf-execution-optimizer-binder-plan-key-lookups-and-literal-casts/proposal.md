# Proposal: Plan key lookups over lists and cast literals to the column type

Status: draft stub, from the audit of upstream LadybugDB issues against ladybug4j (2026-12-30). Toy
repros were run on a database built by native v0.22.1 and read by ladybug4j; not implemented. In
the small-fix batch of the README (maintainer, 2026-12-30). Narrowed on 2027-01-01 (consolidation)
to the batch's items 1, 2 and 5: items 3 (per-row key lookups from earlier rows, #1349/#822) and 4
(expression equi-joins, #1625) moved to
`423-perf-execution-planner-optimizer-seed-key-lookups-and-expression-joins`.

## Why

| upstream | query | ladybug4j plan |
|---|---|---|
| #1727 | `p.ID IN [7, 42]`, `p.ID = 7 OR p.ID = 42` | full SCAN_NODE_TABLE + FILTER (`p.ID = 7` alone is a PRIMARY_KEY_SCAN_NODE_TABLE) |
| #1801 | INT32 primary key, `p.ID = 2` | FILTER `CAST(p.ID, INT64) = 2` over a full scan: the column is cast up instead of the literal down |

From the lance-csr review (#345 and #353, 2026-12-30; not verified here): a comparison of a
timestamp column with a constant datetime of another unit or zone casts the column, so zone maps and
owned predicates do not apply.

## What Changes (candidate)

1. A primary-key lookup over a key list for IN over constants/parameters and OR of key equalities
   (deduplicated, NULL elements three-valued, as change 453 made `IN` three-valued) (#1727). This
   also serves ic12 after change 429 turns its collected `tags` into a parameter (draft 423).
2. Cast an in-range integer literal or parameter to the key column's type so the lookup rule fires
   (#1801).
3. A comparison of a timestamp column with a constant datetime of another unit or zone casts the
   literal to the column's unit, with exact bounds for a value between ticks (adjust against the
   preceding tick, also before 1970), instead of casting the column; then zone maps and owned
   predicates apply. The estimator side of the same unit conversion is item 2 of draft 457; share
   the conversion.

## Scope

binder (comparison casts), optimizer (key lookup rules). Plan tests; no timing gate.
