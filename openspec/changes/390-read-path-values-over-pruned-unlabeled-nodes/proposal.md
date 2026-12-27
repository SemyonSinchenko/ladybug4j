# Proposal: Path and node values over a pruned unlabeled node

Status: draft stub from change 382 (2026-12-27); cause located, fix not designed.

## Why

A node value of an unlabeled pattern node keeps the value type of every table it bound before label
pruning (native does the same), so its scan lists properties that no table left after pruning
stores. `PhysicalMapper.requireProperties` then fails the scan. Over the benchmark's SNB SF0.1
database, `MATCH p = (a:Person {id: 933})-[:LIKES]->(b) RETURN id(nodes(p)[2]) IS NULL, count(*)`
and `... RETURN label(nodes(p)[2]), count(*)` fail with `LBJ-processor-scan-node-table: property
b.firstName is absent from table Post`; native v0.22.1 answers the second with `Post` 10 and
`Comment` 11. With `(b:Post)` the query runs. Change 386 fixed the same root (property infos from
before pruning) for the primary-key lookup join.

## What Changes

- A scanned property that none of the scan's tables stores reads as null (native
  `INVALID_COLUMN_ID`) instead of failing the mapping, when it belongs to a value whose type comes
  from the tables bound before pruning; decide whether the planner should drop such properties
  from the scan instead.
- Query tests over a multi-table catalog with native's rows.

## Capabilities

### Modified Capabilities
- `processor/pipeline-runtime` or `planner/logical-query` (to be decided)

## Impact

`processor` or `planner`; path and node values of unlabeled pattern nodes.
