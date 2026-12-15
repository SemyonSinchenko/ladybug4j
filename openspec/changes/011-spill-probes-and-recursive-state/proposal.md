# Proposal

Depends on: 005-add-continuous-benchmark-matrix.

Status: scheduled on 2026-12-15 (maintainer) after 010, as a memory-model change before the public API and the
SPIs; scope to be designed. Coordination with 012: spilled state is Arrow IPC written from the existing buffers
(`AGENTS.md` spilling rules), so the join-entry layout 012 chooses must be spillable in that form (for example a
fixed-size binary column per entry); this change states that constraint in its design, and 012 designs within it
or the two are designed together.

## Why

Changes 137-140 made aggregate, distinct, order-by and hash-join build state spillable. Three kinds of
state still fail with a managed memory error instead of spilling:

- **Join probes in the root pipeline.** Change 140 split its scope: only the build side spills; re-executing
  probe passes inside `StreamingTask` (needed when a spilled build is probed partition by partition from
  the root pipeline) was left as a follow-up and never numbered (140 design; draft 027 notes it as unowned).
- **Probe inputs, grace-join style.** Option A of change 140 (partition the probe input to disk alongside the
  build) was not taken; no measurement compared it.
- **Recursive extend state.** Frontiers, outboxes and recursive output are not spillable consumers (changes
  110, 111); large variable-length and time-respecting searches can only fail under memory pressure.

Evidence scope: change 140 was archived with its AWS gate task unchecked, so no spill-on performance number
exists for 137-140 at any scale.

## Evidence from the change 005 session (2026-12-13/14)

Scope: AWS c7i.4xlarge, C1E/C6 off, Temurin 25.0.4.1, tree 7e4c7998, default budget (80 % of the
host's memory; per-query limit 26.46 GB), 1 and 8 workers; memory facts from the Java runner's result documents (pool high-water marks
and the region's closed-but-unreleased gauge), 4 forks per cell.

- **Execution-region retention is most of the execution pool's peak in multi-pipeline queries.** Bytes a region
  member closes stay reserved until the execution ends (`ExecutionRegion`; AGENTS.md "Memory and ownership
  contract"). Closed-but-unreleased high water against the EXECUTION pool's high water, 1 worker: LSQB q7 2,370 of
  2,430 MB (98 %), q8 1,568 of 1,644 MB (95 %), q5 317 of 342 MB (93 %), q2 306 of 347 MB (88 %), LDBC q30 142 of
  154 MB (92 %), LDBC-shaped bi04 186 of 205 MB (91 %); about the same at 8 workers. Peak live bytes (high water
  minus closed-unreleased, an approximation since the two peaks need not coincide) are then 13-76 MB, well below
  native's whole-process RSS for the same queries (223-970 MB). Queries whose state is genuinely large keep little
  retention: LSQB q3 15 % (about 1.8 GB live, native process 1.5 GB), LDBC-shaped ic09 10 % (about 1.1 GB live,
  native 0.96 GB), ic05 25 %.
- **The governor counts retained bytes as used, so they reach eviction, spilling and the limit.** A denied
  reservation first evicts evictable pools (`MemoryManager.evict`: the page cache), then frees this query's
  spillable runs through its `SpillHook` (`MemoryGovernor.spillThenAdmitLimit`), then waits for the budget and
  fails with `LBJ-processor-memory-limit`. Spilling cannot free retained region bytes, so under pressure live
  state can be spilled to make room for dead bytes. The over-count is bounded: once closed-but-unreleased bytes
  reach `max(64 MiB, limit / 4)`, new allocations take owner arenas that release on close
  (`ExecutionRegion.Settings.defaults`). At the session's budget no query reached the cap and no spill was
  observed; with a 4 GiB limit (cap 1 GiB) a q7-like query would start evicting, spilling or failing up to about
  a quarter of the limit early. Not measured.
- **The region exists because arena closes are expensive.** Closing a shared arena hands every thread a VM
  handshake (legacy 104.3, 124.8: with deep idle states off, region mode cut 1-worker cells by 34-75 % and
  4-worker cells by 64-78 %). The session still sees per-execution close costs on point queries
  (`ExecutionRegion.close` 4.6 % and `ResultStreamRegion.closeEpoch` 3.6 % of LDBC q03; VM handshake frames in
  q01). Whether the "closed slices stay reserved until the execution ends" rule of AGENTS.md is still needed is
  decided in this change, after the parity gaps of 007 are closed (maintainer, 2026-12-14). Candidate shapes:
  retiring a region's closed chunks when a reservation is denied (before evicting or spilling), as result-stream
  epochs already retire at their retention cap, or per-pipeline regions that close at a pipeline boundary.
- **Recursive state blows the limit with no spill path.** LDBC-shaped `ic06` (friends within two `knows` hops,
  their posts' tags, `count(DISTINCT post)` per tag; LDBC SF1) fails at 1, 4 and 8 workers with
  `LBJ-processor-memory-limit` at 26.46 GB outstanding (retention can explain at most the 6.6 GB cap of that), while
  native answers in 2.0 s at 1 worker. The walk enumeration of `knows*1..2` before the distinct count is the likely
  source; 013 C32 (duplicate-insensitive expansion) removes the volume, this change makes what remains spillable
  or bounded with a managed error.
- **Point-query RSS is not engine memory.** LDBC regression queries at SF1 keep 1-6 MB in the execution pool and
  2-24 MB in the page cache, but the JVM process reaches 230-800 MB against native's 145 MB: 110-500 KB of heap
  garbage per execution makes G1 grow the heap (10-29 collections per fork; the runner sets no heap size). That
  cost belongs to 008 and 007 (per-execution allocation); this change only needs to keep it out of its own
  numbers by measuring with a fixed heap.

## Evidence from changes 007 and 008 (2026-12-15): arena closes on fixed-cost queries

Maintainer decision 2026-12-15: the per-execution arena-close cost stays as it is until this change, which decides
it with the region rule above.

Scope: AWS c7i.4xlarge, C1E/C6 off, Temurin 25.0.4.1, tree after 007's fixes (plan `attribution-007`), LDBC SF1,
1 worker, interpreted, warm (20 s), async-profiler CPU 1 ms over 20 s; shares of all samples of the forked JVM.

- **Two shared arenas close per execution:** the execution region (`ExecutionRegion.close` from
  `MemoryGovernor.close`) and the result-stream epoch (`ResultStreamRegion.closeEpoch` from
  `ResultStreamRegion.close`), each through `SharedSession.justClose` -> `ScopedMemoryAccess.closeScope0`. q03: 5.1 %
  and 3.7 % of samples in `closeScope0` on the closing threads; no other arena close in the steady state.
- **Each close runs a VM handshake with every thread.** The VM thread's samples (`VM_HandshakeAllThreads::doit`,
  `wait_for_operation`, `pthread_cond_broadcast`), plus `closeScope0`, per fixed-cost query:

  | Query | VM thread | `closeScope0` | Operator setup (`createLocalState`) | Client Arrow import (`ResultDrain`) |
  |---|---|---|---|---|
  | q01 | 12.5 % | 4.1 % | 9.0 % | 14.2 % |
  | q03 | 25.5 % | 8.8 % | 5.6 % | 33.1 % |
  | q04 | 10.4 % | 3.7 % | 11.3 % | 11.5 % |
  | q07 | 4.1 % | 0.7 % | 9.0 % | 2.9 % |
  | q09 | 14.5 % | 4.8 % | 11.4 % | 20.0 % |
  | q14 | 19.6 % | 6.8 % | 11.1 % | 21.6 % |
  | q16 | 7.7 % | 2.5 % | 9.2 % | 11.2 % |
  | q21 | 20.4 % | 7.2 % | 14.6 % | 20.6 % |
  | q29 | 12.7 % | 4.3 % | 14.4 % | 17.1 % |

  The VM-thread share includes about 0.8 % of `ThreadTotalCPUTimeClosure` (thread CPU accounting), not a close.
  The handshake is the largest per-execution cost after the benchmark client's own Arrow import, and larger than
  the operator construction that 008's option S targeted.
- **Where the fixed-cost group stands after 007 and 008:** LDBC SF1 at 4 workers, 4 rounds against native in the
  same session: 0.86 of native in the timed window of record, 0.77 in 008's engine window (execute until
  production ended, as native's window), the 008 tree against the 007 tree 0.86 / 0.87 (008 gate, design D4). At 1
  worker the fixed-cost group is 1.21 (007 gate); q03 4.6x and q09 2.6x of native stay the worst.
- **Candidate measurement for this change:** the share above per execution count of shared-arena closes (two per
  execution today) at 1, 4 and 8 workers, with the region on and off, so the decision weighs the handshake count
  against retention; and a shape that closes fewer shared arenas per execution, for example a statement- or
  connection-lived region whose slices are zeroed at hand-out and whose closed bytes retire under the same caps.

Gate for this change on the 005 matrix: the session plans `lsqb-sf1` and `ldbc-shapes-sf1` under a small budget
(4 GiB and 1 GiB) with spilling on and off, the region on and off (`--no-execution-region`), recording pool high
water, closed-but-unreleased bytes, evictions, spilled bytes and time; ic06 must complete or fail with a managed
error before any memory.

## What Changes

- Spilling for root-pipeline join probes (pass re-execution in `StreamingTask`) and, if the design shows it
  pays, grace-join partitioning of probe inputs.
- Spillable recursive state, or a documented bound with a managed error where spilling cannot apply.
- The missing spill-on gate of change 140, measured on the change 005 matrix.
- Decide the execution-region retention rule (keep, retire closed chunks under pressure, or per-pipeline
  regions) from the gate above, and update the AGENTS.md memory contract with the decision.

## Non-goals

New spill formats (Arrow IPC stays the only format).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/spill`, `processor/id-hash-join`, `processor/pipeline-runtime`, `graph/recursive-runtime`.

## Impact

`processor`, `graph`, `common`.
