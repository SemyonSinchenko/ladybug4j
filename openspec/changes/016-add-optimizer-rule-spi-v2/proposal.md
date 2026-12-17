# Proposal

Depends on: 014-add-public-api-and-jpms-modules (expression-level rules need 018-add-function-spi).

Status: draft stub from the 2026-12-11 reset; scope to be designed.

## Why

Change 161 added a public `OptimizerRule` (name, BEFORE/AFTER anchor, `apply` on an immutable
`LogicalOperator`, explicit registration through `DatabaseOptions.optimizerRules`). Only two opt-in
rules use it (`TimeRespectingOrderedSteps`, `GeneratedTopK`); the default passes are a fixed
`PassSequence` in native order (change 17), so built-ins do not dogfood the SPI. Changes 013-1..013-5 need
to add plan alternatives without editing the planner, and the specs block it:

- `optimizer/rules` (from graph-aware) keeps "Native pass order", "Native cardinality estimation",
  "Native cost model" and "Native join-order transitions with intersections", each with "a change
  MAY replace ... with a measurement" as process text.
- "Native join order on recorded workload shapes" pins native's join order for LSQB q3, q6 and b02
  with a measured-time gate inside a spec.
- Native constants sit in requirements: `SIP_RATIO` 5, semi-mask minimum 10,000, enumeration limits
  7/17/128, retention 16, recursive rate x100 and source cost 1,000, selectivities 0.1/0.01. None was
  measured on the JVM (archive audit, changes 13, 14, 17, 110, 111).
- Change 124.5 restored native join-order parity although the maintainer had asked whether this was
  right; q3's enumeration truncates at `MAX_NUM_SUBGRAPH = 128` and then depends on libstdc++ hash
  order.
- 161 follow-ups: migrate the existing passes; key the plan cache on rule-set identity; show enabled
  rules in the TUI status line. A codegen choice (top-k stage) expressed as a logical rule is odd.

## What Changes

- Every built-in pass becomes a rule on the 161 interface; the default sequence is a declared list
  of rule batches with the semantic ordering constraints (factorization strip and reconstruct,
  validation checkpoints, results preserved) stated once.
- A narrow plan view for rules with matchers and `transformUp`/`transformDown` over the
  copy-on-write plan (change 14).
- The cost model and cardinality estimator become a swappable profile; the native formulas and
  constants are the default profile, with the constants as profile parameters.
- Expression-level rules (rewrites inside predicates and projections) on the same interface.
- Plan-cache keys include the rule set; the TUI shows enabled rules.
- Revisit placing time-respecting recognition in the planner, a placement forced by binder goldens
  compared with native (150).

- Package mechanisms that win only on some shapes as opt-in rules, following the generated top-k precedent:
  candidates are the time-ordered temporal adjacency and generated temporal regions if the 005 re-gate of
  legacy change 151 shows they lose as defaults (maintainer decision 2026-12-13).

## Non-goals

- New plan alternatives (013-1..013-5); a memo or e-graph optimizer (set aside in change 14 for simplicity;
  the design may reconsider it).

## Capabilities

### Modified Capabilities
- `optimizer/rules`: rule batches, built-ins as rules, plan view, expression rules.
- `optimizer/cost-model`: estimator and cost model as a profile with parameters.
- `planner/logical-query`: the plan view rules see.
- `main/client-session`, `python/tui`: rule configuration and disclosure.

## Impact

`optimizer`, `planner`, `main`, `python/src/ladybug4j/tui`, plan golden tests.
