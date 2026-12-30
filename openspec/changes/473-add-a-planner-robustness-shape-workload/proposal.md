# Proposal: Add a planner robustness shape workload

Status: draft stub, from the review of lance-csr issues and pull requests #324-#358 (2026-12-27..30), filed after the maintainer shared the benchmark results with that project. Not implemented; unplaced. Upstream idea: lance-csr #329, #330 (`shapes.py` groups with self-relative headlines; they found
four planner gaps in one run, #332).

## Why

Our workloads compare against native or against a base tree. Neither shows a plan that depends on
how a query is written or that does not get faster when a predicate gets more selective, as long
as the comparison engine has the same weakness.

## What Changes (candidate)

A small generated workload (pinned seed, one synthetic graph with a cheap and a hub relationship
type, node and relationship properties for selectivity sweeps) whose report is a set of ratios with
an ideal value:

- the same pattern written from the cheap end and from the hub end, chains and triangles (ideal 1);
- a middle-node and a middle-relationship predicate at 0.1 % and 10 % (ideal well below 1);
- optional and plain degree histograms (ideal about 1; see 469);
- `WHERE a.id = $x` against `{id: $x}`, literal against parameter (ideal 1);
- factorizable against cross-endpoint and cross-relationship predicates on 2-hop counts.

Answers checked across phrasings; the ratios recorded in measurements and gated as a regression
check by the matrix kit. Fits next to 442 (compute workload).

## Scope

`benchmark` (workload, generator, report), `benchmark/workloads` spec.
