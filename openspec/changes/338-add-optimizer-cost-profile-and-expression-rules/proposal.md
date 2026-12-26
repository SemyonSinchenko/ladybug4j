# Proposal

Status: draft stub from change 016 (2026-12-25): the parts of 016's stub that are not code shape.

## Why

Change 016 made every optimizer step one public rule interface. Its stub also asked for:

- the cost model and cardinality estimator as a swappable profile, with the native formulas and
  constants (`SIP_RATIO` 5, semi-mask minimum 10,000, enumeration limits 7/17/128, retention 16,
  recursive rate x100 and source cost 1,000, selectivities 0.1/0.01) as profile parameters. Today
  seven flag rules (`BatchAndByteJoinCost`, `SemiMaskedJoinCost`, `NotNullAndInequalityShares`,
  `SeedDegreeEstimates`, `DegreeMomentEstimates`, `ClosureSampleEstimates`,
  `AggregateKeysByNodeId`'s withheld keys) reconfigure `JoinOrderStep` inside
  `OptimizerRules.sequence()`; they are the profile's first parameters;
- expression-level rules (rewrites inside predicates and projections), which need the function SPI
  (018);
- the configured rules in the TUI status line;
- revisiting time-respecting recognition in the planner (legacy 150);
- opt-in packaging of temporal mechanisms if their 005 re-gate shows they lose as defaults.

The spec process text in `optimizer/cost-model` ("a change MAY replace ... with a measurement") and
the native join-order pins on LSQB q3, q6 and b02 are reconsidered here.

## What Changes

- A `CostProfile` (estimator plus cost model plus parameters) chosen per database; the native
  profile is the default.
- Expression rules on the rule interface, after 018.
- TUI disclosure of configured rules.

## Capabilities

### Modified Capabilities
- `optimizer/cost-model`, `optimizer/rules`, `python/tui`.
