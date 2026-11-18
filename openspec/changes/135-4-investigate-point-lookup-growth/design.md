# Design

## Context

Change 135, session report item 3; recordings `hyp-q03scale` (steady state, q03 and q09 at SF0.1
and SF1) and the per-query diagnostic forks.

## Decisions

### D1. Count before changing

An execution-scoped counter of shared-arena creations and closes by owner kind, read by a test and
by the benchmark runner's existing memory facts (`arenaClosesPerExecution` is already reported per
fork). First output: the counts for q03, q09, q21, q29 at SF0.1 and SF1, and the call sites that
create the data-dependent ones.

### D2. Fix shape

Chosen after D1 with the maintainer. Constraint: every native buffer keeps exactly one owner and
its leases (AGENTS.md "Memory and ownership contract"); no segment outlives its lease; a member of
an execution region keeps the region's release rules.

### D3. Gate

Same AWS session, HEAD against the change: q03, q09, q21, q29 at SF0.1 and SF1, 1 worker, long
warm-up; LDBC SF0.1 and SF1 at 1 and 4 workers for regressions. Accepted when q03's SF1/SF0.1 time
ratio falls to within the noise rule of native's (1.36) or the maintainer accepts the measured
remainder.
