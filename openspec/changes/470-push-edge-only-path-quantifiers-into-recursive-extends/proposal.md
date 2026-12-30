# Proposal: Push edge-only path quantifiers into recursive extends

Status: draft stub, from the review of lance-csr issues and pull requests #324-#358 (2026-12-27..30), filed after the maintainer shared the benchmark results with that project. Not implemented; unplaced. Upstream ideas: lance-csr #347, #354 (FinBench tcr3 wrong answers and 232x latency there when the
condition ran after the shortest search), #356 (keep the fast search when `WHERE` has other
conjuncts).

## Why

`processor/relational-operators` "Path values after enumeration" evaluates quantifiers over path
values in `WHERE` after the path-property probe, over the enumerated paths. Only the recursive
comprehension `(r, n | WHERE ...)` filters during expansion (`planner/logical-query`, around line
612). So `MATCH p = (a)-[:T*1..3]->(b) WHERE all(r IN rels(p) WHERE r.w > 2)` enumerates every walk
first.

## What Changes (candidate)

1. Under walk, trail and acyclic semantics, a top-level, error-free conjunct
   `all(r IN rels(p) WHERE <reads only r>)` or `none(r IN rels(p) WHERE ...)` (negated) of the
   owning `MATCH` moves into the recursive relationship's step predicate; the path is no longer
   tracked when nothing else reads it. Results equal enumerate-then-filter (scenario per
   semantics, nulls, lower bound 0).
2. Only the conjuncts the search enforces leave the `WHERE`; the rest stay as a filter (#356).
3. Under `SHORTEST`/`ALL SHORTEST` the move changes which paths are chosen; it applies only under
   the Neo4j semantics profile of 465, where it is the defined meaning. Native semantics keep the
   post-hoc filter.
4. Same recognition in the `WITH` that closes the query part, as the time-respecting rewrite does.

## Scope

`optimizer` (rewrite next to the time-respecting rewrite), `planner`. Plan and differential tests;
smoke on FinBench tcr1-tcr3 in both spellings.
