# Proposal

Draft stub from change 013-4 (2026-12-17); the maintainer places it in the order table.

Depends on: 013-4-form-stages-and-probe-shapes (candidates C3 and C46, measured there). Absorbs draft 159 of the
pre-reset numbering (relation predicates across factorization groups).

## Why

A conjunct over the properties of two relationships of a path (`t2.ts > t1.ts AND t2.ts - t1.ts < w`) is a filter
after the second extend, applied to every pair the extend produced. 013-4's opt-in rule `AdaptiveConjunctOrder`
orders such filters from observed joint pass rates and took temporal b01 to 0.67 of the default plan, the bound of
the best hand-written conjunct order; b02 stays near 1.0 (013-4 design). The pairs are still produced and
filtered one by one: the conjuncts are a band join between one flat `t1` and the second extend's list, which a
range read on the list's timestamps (or a pre-filter implied by the bound `t1.ts`) would answer without
evaluating every pair. Evidence: temporal b01/b02 AML pair windows, b02 about 1.8-2.0x native (legacy 151 report,
AWS, 1 worker), and 2.1-2.2x in every compilation mode (005 session).

## What Changes

1. Let the second extend own a conjunct over its relationship and a flat value of the bound group, evaluated per
   list with the bound side as a constant (chain plan), and derive implied range pre-filters from bound monotone
   arithmetic (`t2.ts - t1.ts < w` gives `t2.ts < t1.ts + w`) where overflow cannot change the result.
2. Measure b01, b02 and scenario `aml-relay` at 1 and 8 workers against the current plan with and without
   `AdaptiveConjunctOrder` (HEAD-vs-HEAD noise cell, four forks).
