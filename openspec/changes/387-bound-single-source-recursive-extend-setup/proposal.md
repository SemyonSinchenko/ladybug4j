# Proposal: Recursive extend setup proportional to the walk

Status: draft stub from the benchmark analysis of 2026-12-27; scope to be designed.

## Why

A recursive extend from one bound node does work proportional to the node tables on every
execution, independent of how much of the graph the walk touches. Custom query e4
(`MATCH (post:Post {id: $postId})<-[:REPLY_OF*1..4]-(c:Comment)-[:HAS_CREATOR]->(p:Person) RETURN
count(*), count(DISTINCT p)`) takes 30.7 ms on SNB SF1 against 1.7 ms for native and 0.9 ms for
Neo4j (run `aws-all-main`, m7a.4xlarge, 16 workers, warm, median of 5 rounds over 5 bindings), with
the same plan shape as native. At SF0.1 it is 5.0 ms against 1.6 ms. On the maintainer's laptop
(SF0.1, one worker, CPU capped at 400 MHz, so only proportions count) the recursive pipeline takes
1.9 ms for 20 output rows at 1, 4 and 12 workers alike, and a JFR sample over 1,500 executions
attributes 32% of all samples to the recursive extend:

- `RecursiveExtend.forEachSource` (16.5%) loops over every offset of the bound table and asks the
  input semi-mask `isMasked` per offset, a binary search (`SemiMask.lowerBound`) each time, to find
  the one masked source;
- `FrontierRuntime.<init>` and `FrontierRuntime$Node.<init>` (14.4%) build per-table frontier state
  on every execution.

`FrontierRuntime.buildDegrees` (all node degrees, once per runtime when a bottom-up level is
possible) is the same kind of cost on walks that go bottom-up. SNB Interactive is6 (40.8 ms at SF1
against 0.4 ms for Neo4j; native 79.7 ms) and SNB BI bi4/bi12 shapes share this setup.

## What Changes

- Enumerate sources from the semi-mask's entries (or its words) instead of every table offset.
- Reuse frontier state across executions of a prepared statement, or size it lazily by touched
  morsels, under the plan-time and per-query allocation rules; a test bounds the per-execution
  setup work by the walk, not the table size.
- Build degrees lazily, only when the direction heuristic first wants a bottom-up level.
- An allocation-budget test and a focused JMH case (one source, small walk, growing table).

## Capabilities

### Modified Capabilities
- `graph/recursive-runtime`

## Impact

`graph`, `processor` (`RecursiveExtend`), `storage` (`SemiMask`).
