# Proposal

Draft stub from change 097 (2026-12-23); the maintainer places it in the order table.

Depends on: 086-count-anti-edge-chains-across-workers, 097-count-chains-with-unequal-ends-without-rows.

## Why

097's count chain for LSQB q5 runs 537 ms at 1 worker, 304 ms at 4 and 268 ms at 8 (AWS c7i.4xlarge host B, C1E/C6
off, LSQB SF1, interpreted, 3 rounds, after 086's lock fix). q9's partitioned chain over the same runtime scales to
0.23 of its 1-worker time at 8 workers; q5 reaches only 0.50. Native q5 runs 338 ms at 8 workers, so q5 is the one
LSQB query where the head's lead over native shrinks most with workers. No profile at 8 workers was taken.

## What Changes

- Profile q5 at 4 and 8 workers (async-profiler wall and CPU, per-worker morsel counts and time) and attribute the
  missing speed-up: uneven partitions of the bound side, a serial phase (the per-node degree table or the final sum),
  or memory bandwidth.
- Fix the cause if it is in the count chain's partitioning or a serial phase; close with the profile if it is
  bandwidth.

## Gate

LSQB SF1 q5 and q9 at 1, 4 and 8 workers against native and the tree before, noise twin, 3 rounds; no LSQB query
slower than the noise band.
