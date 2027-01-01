# Proposal: Skip path masks and path-property builds by run-time facts

Status: draft stub from change 399 (2027-01-01); scope to be designed.

## Why

Change 399 made the path mask of a path-property probe also filter the relationship build's
extension by neighbour. Two costs remain, measured on the laptop with the synthetic hub database of
399 (200,000 `Account` nodes, 1,600,000 `Transfer` relationships, node 0 with 500,000 outgoing and
500,000 incoming relationships), 10 warm and 30 measured runs per launch, medians:

- When the recursive extend emits paths through most of the table (`MATCH p = (a:Account {id:
  1})-[:Transfer*1..2]->(b:Account) RETURN p`, 500,009 paths, 1.6 s), the mask pipeline (a second
  scan of the extend's result and the node-ID-list semi masker) costs 97-101 ms, about 6% of the
  query, and filters almost nothing. The relationship build costs another 50-53 ms (3%).
- For a short path through the hub (`MATCH p = (a:Account {id: 1})-[:Transfer* SHORTEST
  1..3]->(b:Account {id: 2}) RETURN p`, 17-21 ms after 399), the relationship build still costs
  about 2 ms (11-12%), decoding the hub's 500,000 relationships to drop all but the ones on the path.
  A lookup of the few path relationships by ID, without a build, would avoid it.

On LDBC SNB SF0.1 path queries neither cost is above noise (399's measurements).

## What Changes

- Decide before the builds start, from the extend's emitted path count and the masked node count
  against the table sizes, whether to fill the mask at all.
- Optionally, when the path relationships are few, read their properties by relationship ID instead
  of a build over the extension.
- Both choices come from exact run-time facts (AGENTS.md generated-code and kernel-choice rules), not
  estimates, and are measured on wide and narrow path queries, with FinBench tcr queries at SF0.1
  and SF1.

## Capabilities

### Modified Capabilities
- `optimizer/rules` ("Path-property build masks"), `processor/relational-operators` (path property
  probe).

## Impact

`processor` (path property probe, semi maskers, relationship scans), `optimizer`
(`HashJoinSipOptimizer`).
