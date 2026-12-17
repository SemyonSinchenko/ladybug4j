# Proposal

Depends on: 011-spill-probes-and-recursive-state.

Status: draft stub from change 011 (2026-12-16); the maintainer places it in the order table.

## Why

The execution region keeps every closed slice reserved until the execution ends (common/memory "Execution region
lifetime mode"). 011's small-budget gate (`gate-011-small-budget`, AWS c7i.4xlarge, LSQB SF1, 4 workers, spilling
on) measured what that costs at small budgets: LSQB q8 completes at 1 GiB with the region off (execution pool high
water 785 MB) and fails with `LBJ-processor-memory-limit` with it on; at 4 GiB its closed-but-unreleased bytes reach
1,268 MB, above the region's cap of a quarter of the limit, because members allocated before the cap is reached
still close into the region afterwards. At the default budget and at 4 GiB every LSQB query completes either way,
and the region-off cells are 1-4 % slower on LSQB (much more on fixed-cost queries, legacy 124.8).

## What Changes

- Candidates, to be measured against each other: a cap that counts open region bytes as well as closed ones, so
  retention never passes it; region epochs that a denied reservation retires once their members closed (one
  arena close each, as result-stream epochs retire at their cap); epochs per pipeline for executions whose closed
  bytes pass a threshold.
- Gate: q8 at 1 GiB completes with the region on; LDBC SF1 fixed-cost queries at 1 and 4 workers keep their arena
  closes per execution and times within noise.

## Impact

`common` (memory), `processor`.
