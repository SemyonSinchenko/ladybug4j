# Proposal: Carry dependent aggregate keys

Status: implemented (2026-12-28), from the SNB Interactive gap analysis of the snb-finbench-custom
run (commit 2dc6e05).

## Why

SNB ic5 took about 1.1 s at SF0.1 on the laptop; native takes 88.7 ms on AWS. `WITH DISTINCT
otherPerson` grouped by all 18 properties of the node; the correlated `OPTIONAL MATCH`
deduplicated its outer rows on a key holding the collected `otherPersons` list (45 MB of keys,
one worker, about 300 ms). Native `AggKeyDependencyOptimizer` carries such keys as payloads; it
was a placeholder here (only its node-value case ran, at planning).

## What Changes

- Implement `AggKeyDependencyOptimizer`: an aggregate or distinct key that other keys determine
  becomes a payload: properties and values of a variable whose internal ID, or single-table
  primary key, is a key; and a collected list whose building aggregate's keys are determined.
  A primary key of several tables does not identify a node (a divergence from native).
- Hash aggregation and distinct store payloads of any value layout, not only nodes and
  relationships.
- The correlated join keyed by the list, and collecting node IDs instead of node values: draft 424.

## Capabilities

### Modified Capabilities
- `optimizer/rules`: "Pass trace" (placeholder list), ADDED "Aggregate key dependency"
- `processor/hash-aggregate`: "Graph value payloads"

## Impact

`optimizer` (`AggKeyDependencyOptimizer`, pass sequence and contracts), `processor`
(`PhysicalMapper` payload check). Plans of 18 SNB and 4 FinBench queries change at SF0.1.
