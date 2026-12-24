# Proposal

Draft stub from change 084 (2026-12-23); the maintainer places it in the order table.

Depends on: 084-spread-fanned-out-rows-across-idle-workers (design D1), 051 (hub list replicas).

## Why

Change 084 spreads the fan-out of a one-row primary-key seed. The other two pipelines that 056 attributed are a different failure. Their sources already split into about four pieces per worker, but a few source rows fan out much further than the rest, so the workers that drew them run long while the others idle. The numbers below come from the 056 attribution: AWS host R (r7i.4xlarge), Temurin 25.0.4.1, the 054 tree, interpreted mode, 8 workers, one profiled run per query after a 5 s warm-up, idle states not controlled, one session. They are indicative only.

- LDBC-shaped bi04 at SF1, pipeline 0: 69.8 ms wall at 115.5 ms CPU (1.7x). 1,460 places expand to 2,052,169 comments into a hash-join build. The 051 hub replicas do not reach this pipeline. Bound: about 55 of 256 ms.
- LSQB q3 at SF1, pipeline 9: 140.3 ms wall at 222.7 ms CPU (1.6x). 1,343 rows fan out to 753,570 probe matches. Bound: about 112 of 395 ms.

## What Changes

Candidates, each to be measured against the others:

- Extend 051's list replicas (requirement "Hub lists split across workers") to the first expanding extend of a build pipeline, and to a second hop whose bound rows come from an extend rather than from the source scan.
- Hand off fanned-out output batches to idle workers through the scheduler. Decision 124.14 (no work-stealing pool) stands until this is measured against the alternatives.

Gate: bi04 and LSQB q3 at 1, 4 and 8 workers, against native and against the same tree, with a noise cell and four forks.

## Impact

`processor` (scan replicas, extend list slices or scheduler hand-off), `main` (pipeline construction).
