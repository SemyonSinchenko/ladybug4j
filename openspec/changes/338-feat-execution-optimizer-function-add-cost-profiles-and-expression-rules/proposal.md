# Proposal: Add cost profiles and expression rules

Status: draft stub from change 016 (2026-12-25): the parts of 016's stub that are not code shape.
Consolidated on 2027-01-01: the TUI disclosure of configured rules and the opt-in packaging of
temporal mechanisms moved to `325-add-optimization-catalog-and-presets`, the revisit of
time-respecting recognition (legacy 150) moved to
`470-perf-execution-optimizer-graph-planner-push-path-conditions-into-recursive-search`. The
function SPI this stub waited for was delivered by change 018.

## Why

Change 016 made every optimizer step one public rule interface. Its stub also asked for:

- the cost model and cardinality estimator as a swappable profile, with the native formulas and
  constants as profile parameters: `SIP_RATIO` 5 (`CardinalityEstimator.SIP_RATIO`), semi-mask
  minimum 10,000, enumeration limits 7/17/128 (`JoinOrderEnumerator.MAX_LEVEL_TO_PLAN_EXACTLY` 7),
  retention 16, recursive rate x100 and source cost 1,000, selectivities 0.1/0.01;
- expression-level rules (rewrites inside predicates and projections) on the rule interface.

Today (tree of 2027-01-01) thirteen flag rules reconfigure `JoinOrderStep` inside
`OptimizerRules.sequence()` (`OptimizerRules.java` lines 272-326): `BatchAndByteJoinCost`,
`SemiMaskedJoinCost`, `NotNullAndInequalityShares`, `SeedDegreeEstimates`,
`DegreeMomentEstimates`, `ClosureSampleEstimates`, `NegatedEdgeDensity`, `EmptyListCosts`,
`GreedyJoinOrderBound`, `MaskedCorrelatedDomains` / `UncappedCorrelatedDomains` (one three-valued
`JoinOrderStep.CorrelatedDomains`), `MaskedClosingBuilds`, `ToOneExtensionCosts`; plus
`AggregateKeysByNodeId`'s withheld keys. Each is a `step.withX()` replacement of the `JoinOrder`
pass, and precedence between them is hand-coded (for example "UncappedCorrelatedDomains switched
on explicitly overrides the default", line 313). They are the profile's first parameters.

The spec process text in `optimizer/cost-model` ("a change MAY replace ... with a measurement") and
the native join-order pins on LSQB q3, q6 and b02 are reconsidered here.

## What Changes

- A `CostProfile` (estimator plus cost model plus parameters) chosen per database; the native
  profile is the default. The flag rules above become its parameters, with their precedence stated
  once instead of in `OptimizerRules.sequence()`.
- Expression rules (rewrites inside predicates and projections) on the rule interface, through the
  function SPI of change 018. Bind-time rewrite functions are a separate draft
  (`341-add-plugin-rewrite-functions`).

## Capabilities

### Modified Capabilities
- `optimizer/cost-model`, `optimizer/rules`.

## Impact

`optimizer` (`OptimizerRules`, `JoinOrderStep`, `CardinalityEstimator`, cost models), `planner`
(`JoinOrderEnumerator` limits).
