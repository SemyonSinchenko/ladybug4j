# Proposal: Gate masked correlated domains on the corpus

Status: draft stub, from change 409 (2026-12-31); not implemented; unplaced.

## Why

Change 409 added the rule `MaskedCorrelatedDomains` and, by the maintainer's decision of 2026-12-31, turned it on by default without a gate (an optimistic default; this draft is the gate it skipped): join order keeps native's cap on a
correlated clause's node domains where the plan before masks the clause (probe-to-build SIP), drops
it where neither the capped nor the uncapped plan is masked, and, where only the uncapped plan is
masked, drops it only when the plan before times `SIP_RATIO` is below the smallest correlated
domain. It was measured only on the maintainer laptop, on SNB SF0.1 built from the repository's
dataset pin, over twelve query shapes adapted from SNB (not the benchmark project's corpus):
uncapped's wins mostly kept (ic6 0.50, is2 0.30, top-posts-tags 0.06 of the default) and its
losers gone (ic5 without its filter 1.05 against uncapped 1.62, a two-hop key query 1.11 against
2.74), noise cell 0.92-1.07. See `openspec/history/measurements.md`, "409".

Open points:

1. The 23 corpus queries 405 changed (SNB ic/bi/is, LSQB q7, FinBench tcr) were not run under the
   rule, laptop SF0.1 nor AWS SF1.
2. The selectivity threshold borrows native's `SIP_RATIO` (5) untuned; its evidence is two shapes
   (ic5 without its filter, a share of 0.24, keeps the cap; the latest-posts shape, a share near 0,
   drops it). ic5 without its filter sits close to the threshold.
3. A missed win: the forums of a person's friends of friends (uncapped 0.70, the rule keeps the
   cap, 1.00). Native costs do not read an extension neighbour's domain, so pricing each plan
   under the domains its SIP makes true could not tell the masked uncapped plan from the capped one
   (rejected in 409); a mask-aware cost would be needed.
4. Whether `UncappedCorrelatedDomains` should then be retired, and whether the rule stays on by
   default (native's cap is a plan choice, not a semantic). Until this gate runs, a regression of
   a query with correlated `MATCH` clauses in any full benchmark points at this rule first.

## What Changes (candidate)

- Run the 23 queries and the FinBench variants of 405 with default, uncapped, masked and a
  HEAD-vs-HEAD noise cell on the laptop at SF0.1, then on AWS at SF1 with four forks per cell.
- Keep or switch off the default and decide the fate of `UncappedCorrelatedDomains` from that gate;
  tune or replace the threshold only with more than two shapes behind it.

## Capabilities

### Modified Capabilities
- `optimizer/rules` (default set, if the gate fails)

## Impact

`optimizer` (`OptimizerRules`, `JoinOrderStep`), the benchmark gate configuration.
