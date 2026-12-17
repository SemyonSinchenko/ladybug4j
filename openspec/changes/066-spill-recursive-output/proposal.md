# Proposal

Draft stub from change 040 (2026-12-17), carrying the half of 040's proposal that no current workload needs; the
maintainer places it in the order table.

Depends on: 040-spill-accumulated-tables-and-recursive-state, 044-deduplicate-and-parallelize-recursive-expansion.

## Why

040's proposal planned to make recursive output (the `RecursiveExtend` row buffer) a spillable consumer, gated on
LDBC-shaped ic06 at 4 GiB. The 040 attribution run no longer finds a failing workload: `attribution-040` on host C
(c7i.4xlarge, LDBC-shaped SF1, 4 workers, 1 round, interpreted, 039 tree) shows ic06 complete in every cell:

- 1 GiB with spilling off: execution high-water 294 MB;
- 1 GiB with spilling on, and 4 GiB: 177 to 181 MB;
- the default budget: 295 MB.

013-1 (C33, the person primary key joined first) cut the extend to the start person's friends. Spilling recursive
output is therefore not needed by any measured query. Draft 044 (C32) may change the volume again.

## What Changes

- Re-measure after 044 on the LDBC-shaped and LSQB suites at 1 and 4 GiB. Implement only if a recursive extend's
  output then fails with `LBJ-processor-memory-limit` where spilling would let the query finish.
- If implemented: recursive output as a spillable consumer whose sealed runs its dependent scan reads, as 040's
  accumulated tables are; frontiers stay bounded with the managed error unless a measurement shows a frontier
  above a realistic budget.

## Impact

`graph`, `processor`.
