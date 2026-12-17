# Proposal

Depends on: 011-spill-probes-and-recursive-state.

Status: draft stub from change 011 (2026-12-16); the maintainer places it in the order table.

## Why

Change 011's small-budget gate (`gate-011-small-budget`, AWS c7i.4xlarge, LSQB SF1 and the LDBC-shaped SF1 set, 4
workers, 1 round) found two kinds of state that still fail with `LBJ-processor-memory-limit` where spilling would
let the query finish:

- **Accumulated result tables.** LSQB q7 fails at a 1 GiB budget with spilling on, region on and off, in the
  accumulating `RESULT_COLLECTOR` (#16 of pipeline 5) whose factorized table two later pipelines read
  (`TABLE_FUNCTION_CALL accumulated table of #16`); its list stores grow by 32 MiB steps past the limit. Native
  keeps such tables in its `FactorizedTable`, which it does not spill either; the gap is ours to close.
- **Recursive state.** LDBC-shaped ic06 (`knows*1..2`, then `count(DISTINCT post)` per tag) fails at the default
  budget (26.5 GB) and at 4 GiB (a 512 MiB request of operator #3, pipeline 1) with the managed error; frontiers,
  outboxes and recursive output lease from the execution governor and never spill (recursive-runtime "Run state
  leased from execution memory"). At 1 and 4 GiB operator #3 is the `RECURSIVE_EXTEND` itself (its accumulated
  output); at the default budget the failure moves to the join build over that output (#16 of pipeline 2), which
  with spilling on and the region off at 4 GiB spilled until the 16 GiB tmpfs spill directory was full
  (`LBJ-processor-spill-failed`). The volume is a plan choice: the extend runs from every person and the
  primary-key person joins last (013-1 C33; root cause: statistics of recursive relationships were never collected), and walks are enumerated where only distinct posts count (draft 044, C32).
  This stub must be re-measured after 013-1 (C33, done) and draft 044 (C32); spilling recursive output is not a substitute for them.

## What Changes

- An accumulated table as a spillable consumer whose sealed runs are its chunks, read back by each reading
  pipeline in passes or whole, as join tables are.
- Recursive output (`RecursiveExtend` row buffer) as a spillable consumer; frontiers stay bounded with the managed
  error unless a measurement shows a frontier itself above a realistic budget.
- Gate: q7 at 1 GiB and ic06 at 4 GiB complete with spilling on, rows equal to an unlimited run.

## Impact

`processor`, `graph`.
