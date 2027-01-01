# Proposal: Skip joins over empty results

Status: draft stub, from change 451 (2026-12-30); not implemented; unplaced.

## Why

Change 451 replaces every query part up to a folded `WITH` predicate or a `LIMIT 0` with an empty
result, and the physical empty source installs the vectors of its scope, so later operators run and
return no row. A later part that joins over that empty result still runs its own side, though: in

    MATCH (w:A) WITH w LIMIT 0 MATCH (w)-[:E]->(b:A) RETURN b.id
    MATCH (w:A) WITH w WHERE false MATCH (w)-[:E]->(b:A) RETURN b.id

the planner joins the second match by an inner hash join on `w`, the empty result is the probe
side, and the build pipeline still scans `A` and `E` in full before the probe finds no row
(observed in the physical plans of `ConstantQueryPartsQueryTest`, in-memory graph). Upstream #2048
asks for "no work" under `LIMIT 0`, which holds for the folded parts but not for such a join.

## What Changes (candidate)

1. An optimizer step after `EmptyLimitFolding` propagates emptiness upward where the result is
   provably empty: an inner hash join, cross product or intersect with an empty child, an extend
   or filter over an empty input. The validator then needs the joined later graphs to count as
   replaced as well (the empty result stands for more graphs than the folded parts').
2. Or, at run time, a hash join whose probe side is an empty-result source skips its build
   pipeline (the scheduler already orders the build first; it would need to know the probe is
   statically empty).

Option 1 keeps the plan honest in `EXPLAIN`; option 2 needs no validator change. Decide by the
validator cost of option 1.

## Gate

The two queries above run no node or relationship scan (profile: no morsel of a scan source) and
return no row in every mode at 1 and 4 workers; no other plan of the golden queries changes.

## Scope

optimizer (or processor scheduling), planner `PlanValidator`.
