# Proposal: Correct correlated domain cap choices

Status: draft stub, from change 486 (2027-01-02); not implemented; unplaced.

## Why

Change 486 gated `MaskedCorrelatedDomains` (default) against `UncappedCorrelatedDomains` on AWS
SF1 (c7i.4xlarge, C1E and C6 off, interpreted, 8 workers, 4 rounds, noise 0.98-1.02; the benchmark
project's SNB queries on SF1 data in its schema, see `openspec/history/measurements.md`, "486").
The rule beats native's cap everywhere it changes a plan, but on the queries where it keeps the
cap and uncapped domains change the plan, neither fixed policy is right:

| query | uncapped / default |
|---|---|
| ic10 | 0.03 (3,677 ms default) |
| ic14 | 0.17 |
| ic1 (1 worker; a plan the rule also changes, 1.33x with it off) | 0.39 |
| bi14 | 0.79 |
| ic9 | 0.83 |
| is2 | 14.15 (5.1 ms default) |
| shape bi07 (LDBC SF1) | 6.60 |
| bi5 | 2.49 |
| bi8 | 1.13 |
| LSQB q7 | 1.06 |

So the rule's choice per clause (keep the cap when the plan before masks the capped plan; drop it
when neither plan is masked, or when only the uncapped plan is masked and the mask is selective by
`SIP_RATIO`) misses large wins and its alternative has large losses. The trial's reason per clause
is not yet attributed: which branch kept the cap on ic10 and ic14, and which plan uncapped picks
on is2 and bi07.

## What Changes (candidate)

1. Attribute: the join-order trace of the rule's per-clause decision ("correlated node domains
   capped at ..." or "not capped") and both plans for ic10, ic14, ic1, is2, bi07 and bi5 at SF1.
2. If the wins are clauses where the plan before masks the capped plan but the mask does not pay
   (a large plan before, or a mask on a node the clause reaches late), test the mask's
   selectivity in that branch too; if the losses are clauses whose uncapped plan loses a mask the
   cap kept, keep the cap there. Change the threshold only with more than two shapes behind it.
3. Gate on the same cells as 486 plus FinBench tcr (405's corpus), 4 rounds, 1 and 8 workers.

## Evidence from the benchmark run of 2027-01-02 (ladybug4j 53a9826)

SNB SF1 (`aws-all10-main`, warm): ic10 takes 3,820 ms against duckpgq's 17.6 (217x) and
native's 159.5; ic9 is 11x the best engine. One ic10 pipeline runs single-worker despite expanding
(draft 545).

## Capabilities

### Modified Capabilities
- `optimizer/rules` ("Masked correlated domains rule", if the choice changes)

## Impact

`optimizer` (`JoinOrderStep.domainCapTrial`), the gate configuration.
