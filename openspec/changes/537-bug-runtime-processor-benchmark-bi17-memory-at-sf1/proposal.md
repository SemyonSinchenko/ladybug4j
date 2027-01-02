# Proposal: SNB bi17 exceeds the query memory limit at SF1

Status: draft stub, from change 492 (2027-01-02); not implemented; unplaced.

## Why

In change 492's gate (AWS c7i.4xlarge, 32 GiB, benchmark-project SNB schema at SF1, adaptive,
8 workers) bi17 failed in every cell, including the old default and its noise twin, in all four
rounds:

    LBJ-processor-memory-limit: operator 91 of pipeline 14 failed: MemoryLimitExceededException:
    memory limit denied: reserved 0 + current 26451710016 + requested 2097152 exceeds limit
    26465550336

bi17 joins a tag's messages, their reply trees (`REPLY_OF*0..30`) and forum members twice, with
`person2 <> person3`, `forum1 <> forum2`, a date condition and `NOT (forum2)-[:HAS_MEMBER]->(person1)`,
and returns `count(DISTINCT message2)` per `person1`. The failure does not depend on the optimizer
rules 492 measured, so it is a plan or operator that holds about 26 GB at SF1. Native answers the
query at this scale (not measured in this gate).

## What Changes (candidate)

1. Find operator 91 of pipeline 14 in bi17's SF1 plan and which build or aggregate grows; compare
   the intermediate cardinalities with exact counts.
2. Decide between a plan fix (join order, a mask or an earlier distinct) and spilling that operator,
   and fix it with a test over a small fixture that reproduces the shape.
3. Rerun bi17 at SF1 with a noise cell.

## Capabilities

### Modified Capabilities
- depends on the attribution: `optimizer/rules` or `processor` operator specs

## Impact

`processor` or `optimizer`; the benchmark-project SNB workload.
