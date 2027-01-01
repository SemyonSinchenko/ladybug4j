# Proposal: Push path conditions into the recursive search

Status: draft stub, from the review of lance-csr issues and pull requests #324-#358 (2026-12-27..30),
filed after the maintainer shared the benchmark results with that project. Not implemented;
unplaced. Consolidated on 2027-01-01 from 470 (edge-only path quantifiers; lance-csr #347, #354,
#356) and 471 (more spellings of time-respecting paths; lance-csr #346, #348, #357), and the
"revisit time-respecting recognition in the planner (legacy 150)" bullet of draft 338: all three
recognize a path condition written in `WHERE` and enforce it during the recursive search instead of
enumerating then filtering, in one recognizer beside `TimeRespectingRewrite`.

Depends on: `348-add-neo4j-cypher-compatibility` for `head`/`last` (part B item 2);
`465-add-a-neo4j-cypher-semantics-profile` for the shortest-path case (part A item 3).

## Why

### A. Edge-only quantifiers (from 470)

`processor/relational-operators` "Path values after enumeration" evaluates quantifiers over path
values in `WHERE` after the path-property probe, over the enumerated paths. Only the recursive
comprehension `(r, n | WHERE ...)` filters during expansion (`planner/logical-query`). So
`MATCH p = (a)-[:T*1..3]->(b) WHERE all(r IN rels(p) WHERE r.w > 2)` enumerates every walk first.
Upstream (lance-csr #347, #354): FinBench tcr3 wrong answers and 232x latency there when the
condition ran after the shortest search; #356: keep the fast search when `WHERE` has other
conjuncts.

### B. Time-respecting spellings (from 471)

`graph/time-respecting-expansion` "Recognized time-respecting forms" takes one order and one gap
over `properties(rels(p), 'x')` and a window `X[length(p)] - X[1] <op> <bound>` with `INTERVAL`
bounds (change 401 added `TRAIL` with a strict order and `WITH` aliases). Common spellings fall back
to enumerate-then-filter (up to 6.8x on lance-csr's temporal c01-c09 when more spellings prune
during the walk):

- epoch arithmetic with a number: `to_epoch_ms(X[length(p)]) - to_epoch_ms(X[1]) < 86400000`
  (`to_epoch_ms` exists; `date_part('epoch', <TIMESTAMP>)` failed the binder on 2026-12-30;
  draft 454 fixes other date parts, not the epoch part);
- `head(rels(p)).x` / `last(rels(p)).x` (functions missing, 348);
- all nodes distinct written as nested `all(i ... all(j ... ids[i] <> ids[j]))` (FinBench tcr5),
  which is the acyclic semantic;
- step ratios `X[i+1] > $k * X[i]` (FinBench tcr8), an affine step condition.

## What Changes (candidate)

Part A:

1. Under walk, trail and acyclic semantics, a top-level, error-free conjunct
   `all(r IN rels(p) WHERE <reads only r>)` or `none(r IN rels(p) WHERE ...)` (negated) of the
   owning `MATCH` moves into the recursive relationship's step predicate; the path is no longer
   tracked when nothing else reads it (as `UnreadPathRewrite`, change 504, drops unread carried
   paths). Results equal enumerate-then-filter (scenario per semantics, nulls, lower bound 0).
2. Only the conjuncts the search enforces leave the `WHERE`; the rest stay as a filter (#356).
3. Under `SHORTEST`/`ALL SHORTEST` the move changes which paths are chosen; it applies only under
   the Neo4j semantics profile of 465, where it is the defined meaning. Native semantics keep the
   post-hoc filter.
4. Same recognition in the `WITH` that closes the query part, as the time-respecting rewrite does.

Part B:

1. Epoch-difference windows with integer bounds (and parameters), converted exactly into the
   column's unit; strict and non-strict bounds tested at the boundary on every timestamp unit.
2. `head`/`last` forms once 348 provides the functions.
3. The node-distinct quantifier rewritten to `ACYCLIC` (or applied as the acyclic check) when the
   path otherwise has walk semantics; results equal enumerate-then-filter.
4. Affine step conditions (`X[i+1] <op> c * X[i] + d`, `c > 0`) as a step condition, if the state
   carried by the walk search allows it without losing dominance pruning; else recorded as declined.

Either part may ship alone; each has its own plan and differential tests.

## Gate

FinBench tcr1-tcr3, tcr5 and tcr8 in both spellings, and every `custom/temporal` query, at 1 and 8
workers; the time-respecting twins that already match must not change; a HEAD-vs-HEAD noise cell.

## Scope

`optimizer` (recognizer next to `TimeRespectingRewrite`), `planner`, `graph` (step condition),
`function` (`date_part` epoch if still missing).
