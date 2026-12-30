# Proposal: Recognize more spellings of time-respecting paths

Status: draft stub, from the review of lance-csr issues and pull requests #324-#358 (2026-12-27..30), filed after the maintainer shared the benchmark results with that project. Not implemented; unplaced. Upstream ideas: lance-csr #346, #348, #357 (up to 6.8x on their temporal c01-c09 when more spellings
prune during the walk).

Depends on: 348-add-neo4j-cypher-compatibility for `head`/`last`.

## Why

`graph/time-respecting-expansion` "Recognized time-respecting forms" takes one order and one gap
over `properties(rels(p), 'x')` and a window `X[length(p)] - X[1] <op> <bound>` with `INTERVAL`
bounds. Common spellings fall back to enumerate-then-filter:

- epoch arithmetic with a number: `to_epoch_ms(X[length(p)]) - to_epoch_ms(X[1]) < 86400000`
  (`to_epoch_ms` exists; `date_part('epoch', <TIMESTAMP>)` fails the binder today);
- `head(rels(p)).x` / `last(rels(p)).x` (functions missing, 348);
- all nodes distinct written as nested `all(i ... all(j ... ids[i] <> ids[j]))` (FinBench tcr5),
  which is the acyclic semantic;
- step ratios `X[i+1] > $k * X[i]` (FinBench tcr8), an affine step condition.

## What Changes (candidate)

1. Epoch-difference windows with integer bounds (and parameters), converted exactly into the
   column's unit; strict and non-strict bounds tested at the boundary on every timestamp unit.
2. `head`/`last` forms once 348 provides the functions.
3. The node-distinct quantifier rewritten to `ACYCLIC` (or applied as the acyclic check) when the
   path otherwise has walk semantics; results equal enumerate-then-filter.
4. Affine step conditions (`X[i+1] <op> c * X[i] + d`, `c > 0`) as a step condition, if the state
   carried by the walk search allows it without losing dominance pruning; else recorded as declined.

## Scope

`optimizer` (recognizer), `graph` (step condition), `function` (`date_part` epoch if missing).
