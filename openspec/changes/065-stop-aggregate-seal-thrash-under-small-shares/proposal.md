# Proposal

Draft stub from change 040 (2026-12-17); the maintainer places it in the order table.

Depends on: 040-spill-accumulated-tables-and-recursive-state.

## Why

Change 040 lets queries finish that failed before, so pipelines now run under fair shares that earlier failed at
pipeline start. One of them exposes a pathology of the hash-table consumer. Seen on host C (c7i.4xlarge, JDK 25,
interpreted, in-memory test storage of `AccumulateSpillQueriesTest`, 200k `P` nodes, 3 workers, one run per
cell): `MATCH (a:P) OPTIONAL MATCH (a)-[:K]->(b:P) WHERE b.grp < 500 RETURN a.id, a.name, a.flag, b.id`.

- Before 040 the query fails at every limit from 24 to 40 MiB.
- With 040 it completes at 28 to 40 MiB. In some runs the `DISTINCT` aggregate over the accumulated outer table
  (#7, 200k one-row batches) seals at almost every batch:
  - at 32 MiB in one session: 169,283 resets, 167,860 spilled runs, 1.37 GB spilled, read back 11.2 GB, 3.6
    minutes;
  - at 36 MiB in another session: 69,197 resets, 4.6 GB read back;
  - the same limits in other runs: 34 to 63 resets and under 70 MB read back.
- The join build that reads those runs (#16) spends most of the time.

Likely cause: the consumer seals whenever its open bytes plus its batch growth bound pass half its fair share.
When the growth bound (the next chunk of every partition of the main and `DISTINCT` tables) is itself close to
half the share, nothing stays open after a seal, and every batch seals again into runs of a few rows. Which share
the consumer gets depends on when other consumers register and finish, so it varies between runs.

## What Changes

- Measure first: the growth bound, entitlement and grant of each aggregate worker at each seal, in the cells above.
- Candidates:
  - a seal floor (no seal of less than the minimum run size while the grant holds);
  - a growth bound per partition that is actually touched;
  - fewer partitions under a small share;
  - the planner leaving one growth bound per consumer out of the share, as it does for the room.
- Gate: the query above at 24 to 40 MiB with 3 workers, at least 5 runs per cell, never more than 1,000 resets and
  never more than 10 times the spilled bytes read back.

## Impact

`processor` (hash-table consumer), `common` (memory planner).
