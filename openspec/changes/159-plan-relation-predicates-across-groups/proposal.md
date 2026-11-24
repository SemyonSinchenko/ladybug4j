# Proposal

Depends on: 145-1-add-relation-predicates-to-extends (bound-side values in owned extend predicates,
served-parent runs). Drafted on 2026-11-24 at the maintainer's request, from change 145.1's
decision 2; its place in the order table is the maintainer's.

## Why

Change 145.1 lets an extend own conjuncts that relate its relationships to values that are flat per
served parent. The AML pair windows of temporal b01 and b02 (`t2.ts - t1.ts < INTERVAL('6 hours')`,
`t2.ts >= t1.ts`) are not of that shape as planned today: the planner extends `t1` and `t2` from the
same bound node, so the conjunct relates the extend's list to a sibling unflat list and stays in a
filter after a flatten. Native `v0.22.1` evaluates such filters after the cross product as well; an
extend that evaluates predicates per decoded window, grouped by served parent, is Ladybug4j's own
shape, and the cost-based choices it opens have no native counterpart.

## What Changes

To be designed; the questions this change answers:

- **Plan choice by predicate:** sibling plan (both extends from the shared node, pair filter after
  the cross product) against chain plan (flatten the first relationship, the second extend owns the
  relation predicate per run of 145.1), costed with the predicate's estimate and the cost of
  re-reading adjacency per flattened row.
- **Pair kernels over two lists:** evaluating a relation conjunct per served parent over the product
  of a sibling list and the extend's window without flattening either, with its run description
  (change 145.1 D2) extended to a second list.
- **Stage splitting and re-ordering across groups:** ordering stages that read only the extend's own
  rows before stages that read parent or sibling values, splitting a conjunct's error-free part from
  the part that may raise only where semantics allow (never a disjunction), and the cost key that
  orders them.
- **Run-level loops in generated stages:** one stage call per window with an inner loop per run,
  where change 145.1's per-run call is measured to matter at low degree.

## Non-goals

Predicates over the neighbour node's properties before its scan; fusion across a hash join.

## Capabilities

### Modified Capabilities
- `storage/native-node-scan` and the planner's extend and flatten rules (to be detailed in the
  design).

## Impact

`planner`, `processor`, `storage`, `codegen`.
