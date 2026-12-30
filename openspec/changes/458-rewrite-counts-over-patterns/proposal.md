# Proposal: Rewrite counts over patterns

Status: draft stub, from the audit of upstream LadybugDB issues against ladybug4j (2026-12-30). Toy repros were run on a database built by native v0.22.1 and read by ladybug4j; not implemented; unplaced.

## Why

- #846: `RETURN sum(1)` (or any non-null numeric constant) over `(a)-[e]->(b)` scans nodes and
  relationships and aggregates, while `count(*)` uses COUNT_REL_TABLE.
- #529: `count(DISTINCT v.name)` over `(u:User)-[:Follows]->(v:User)` enumerates every edge in
  either orientation; scanning v with an existence (degree > 0) check is enough.
- An untyped `MATCH (s)-[p]->(o) RETURN count(*)` over several rel tables scans; it could sum the
  per-table counts.

## What Changes (candidate)

1. `sum(c)` over a pattern becomes `CASE WHEN count(*) = 0 THEN NULL ELSE c * count(*) END` with SUM's
   type, so the count rules fire.
2. An orientation-independent existence rewrite for count(DISTINCT) of a single-hop endpoint.
3. Untyped relationship count(*) as a sum of per-table counts.

## Scope

optimizer count rewrites. Small; low priority.
