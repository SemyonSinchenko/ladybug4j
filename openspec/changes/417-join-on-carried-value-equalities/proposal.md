# Proposal: Join on equalities with carried values

Status: implemented (2026-12-28), from the SNB Interactive gap analysis of the snb-finbench-custom
run (commit 2dc6e05).

## Why

A match clause whose node is tied by an equality to a value carried from an earlier clause
(`MATCH (m {id: latestMessageId})`) planned the equality as a filter over a cross product. SNB
ic7 took 1.36 s at SF0.1 on the laptop (native 36.5 ms on AWS): a cross product of 543 x 324,221
= 176M rows, then the filter, on one worker. Native's `FilterPushDownOptimizer` turns the
equality into a hash join keyed by `latestMessageId` and `latestMsg.id`: its join condition takes
any expression in scope on each side. The engine's conversion took properties only, and its
requirement ("Filter pushdown") keeps keys that are not properties as filters.

## What Changes

- At a `REGULAR` cross product, a value-join key may be a property its side evaluates or a value
  its side already computed (in its scope: a carried `WITH` column, an aggregate). Reading either
  raises no error, so the error order of the conjuncts above is kept.
- ic6 and ic12, whose equality sits in a match that joins the outer plan on a node ID, need
  native's seeded primary-key chains: draft 423.

## Capabilities

### Modified Capabilities
- `optimizer/rules`: "Filter pushdown"

## Impact

`optimizer` (`FilterPushDownOptimizer`). Plans of SNB ic7, ic14, bi4 and bi8 change at SF0.1.
