## Context

Spillable operator state never joins the execution region, so that spilling a run returns its bytes at once. Until
this change every buffer of it took an owner arena of its own, and each arena close is a handshake with every JVM
thread. `attribution-040` on the 041 tree (AWS c7i.4xlarge host C, C1E and C6 disabled, LSQB SF1 and LDBC-shaped SF1,
4 workers, `-Xmx2g`, 1 round), 4 GiB budget, nothing spilled:

| query | arena closes / execution, spilling off -> on | median, spilling off -> on |
|---|---|---|
| LDBC ic01 | 1 -> 196 | 11.4 -> 14.4 ms |
| LDBC ic07 | 1 -> 34 | 0.4 -> 0.9 ms |
| LDBC ic05 | 465 -> 4,014 | 2,151 -> 2,252 ms |
| LDBC ic09 | 837 -> 2,762 | 2,406 -> 2,597 ms |
| LSQB q7 | 1,636 -> 8,287 | 2,731 -> 3,291 ms |
| LSQB q8 | 615 -> 4,364 | 2,668 -> 3,204 ms |

A scratch build that counted spillable arenas by scope name and size (host C, the same cells, 10 s warm-up)
attributed most to hash-table worker scopes, over the chunk ladder from 8 KiB to 2 MiB (several chunks per partition
run), then to accumulate runs (32-64 KiB) and to aggregate read scopes (merge directories, 512 B-2 KiB).

The read-only survey of every `markSpillable` site: accumulate and sort runs already have a scope per run, whose
buffers close early only when they grow; hash-table worker scopes hold every partition's chunks, string stores, list
stores and the directory, and release runs and partitions one by one while the scope lives until the operator closes;
read-back scopes exist only after a spill.

## Goals / Non-Goals

- Goal: one arena per run of spillable state where a run's buffers live and die together, keeping "spilling a run
  returns its bytes at once" (common/spill "Spilled runs return their memory").
- Non-goal: read-back state (sort blocks, accumulate copies, restored hash-table runs, aggregate merge directories).
  It exists only after a spill, whose I/O dwarfs the arena closes.
- Non-goal: changing what spills, when, or the grant accounting.

## Decisions

### D1. A run scope groups its first allocations under one arena

`MemoryScope.markSpillableRun()` marks a scope as spillable and as one run. The first allocations in the scope itself
become members of its `SpillGroup`: each keeps its own Arrow buffer of its own (rounded) size, and every member's
segment is scoped to the group's one shared arena. A member that closes only marks its bytes closed; they stay
reserved. The group ends when the scope has closed and the last member is released: it closes the arena, then frees
every buffer and returns the bytes. A lease another scope holds on a member at scope close therefore defers the end to
that lease's close, the way an owner defers its own release; the first version threw at scope close instead, which
stopped a hash table's cleanup half way and stranded spill files (`AccumulateSpillQueriesTest`, 20-143 MB left).

Members are not slices of shared chunks, unlike the execution region: a hash-table partition run often holds one
8 KiB chunk, and a chunk per run would reserve far more than the run uses across partitions times workers.

### D2. Growth keeps an arena per buffer

A grown replacement (`allocateGrown`) in a run scope takes an owner arena, as before, and the run scope's children
are spillable but not members. So the only closed bytes a run keeps reserved are first allocations that grew away
(a row buffer's first group), bounded by its initial size, and a growing buffer's later steps close at once. In a
hash table only buffers that never close before their run are members: each chunk's fixed-size region and the
partition's append-only string store. The list stores, and a chunk's string bytes and nested children, grow by
replacement and stay in the worker scope. With them in the run, a spilled run returned 160 KiB more than it accounted
for in `HashTableSpillTest`, the bytes of replaced buffers.

### D3. Hash-table partitions open a run scope per open run

A spillable hash table's worker partition opens a child scope per open run, hands it to the `HashTableRun` at seal,
and opens the next. The run closes its scope after releasing its chunks (spilled or dropped). Each chunk records its
run scope, and a partition that closes (a scan releasing it, or the table's close) closes the scopes of its chunks, so
a sealed run not yet dropped returns its bytes with its partition, as its chunks did before. Accumulate run scopes and
sort run scopes are marked as runs where they were marked spillable.

### D4. A closing scope leaves its parent's list

A scope kept every child it ever created, closed or not, until it closed itself. With a scope per run, a hash
aggregate that thrashes (draft 065: one-row runs sealed at almost every batch) kept about 150,000 closed run scopes per
worker scope and ran `AccumulateSpillQueriesTest` (3 workers, 24 MiB) out of Java heap. Children now sit in the same
constant-time resident table as owners and leases, and a closing child removes itself, so the live scope objects scale
with open runs, not with runs ever sealed. The test harness also stopped hiding a query's own failure behind the
spill-files assertion of its `finally`.

## Measurements

`attribution-040` on the 042 tree with D1-D4 (AWS c7i.4xlarge host C, C1E and C6 disabled, 4 workers, `-Xmx2g`,
1 round), against the 041 tree's run of the same day. Every checksum and outcome is equal.

| cell | query | arena closes / execution, 041 -> 042 | median, 041 -> 042 | spilling off, 042 |
|---|---|---|---|---|
| 4 GiB, spilling on | LSQB q7 | 8,287 -> 6,172 | 3,291 -> 3,391 ms | 2,756 ms |
| 4 GiB, spilling on | LSQB q8 | 4,364 -> 3,341 | 3,204 -> 3,208 ms | 2,705 ms |
| 4 GiB, spilling on | LDBC ic05 | 4,014 -> 2,942 | 2,252 -> 2,263 ms | 2,156 ms |
| 4 GiB, spilling on | LDBC ic09 | 2,762 -> 1,683 | 2,597 -> 2,493 ms | 2,605 ms |
| 4 GiB, spilling on | LDBC ic01 | 196 -> 197 | 14.4 -> 14.6 ms | 11.1 ms |
| 4 GiB, spilling on | LDBC ic07 | 34 -> 34 | 0.9 -> 1.0 ms | 0.4 ms |
| 1 GiB, spilling on | LSQB q7 | 16,457 -> 13,326 | 3,583 -> 3,509 ms | fails |

- Arena closes fell by 25-40 % in the larger queries and their times did not move beyond the run-to-run spread of
  this comparison (a few per cent).
- The price of a close is visible in the cells without the region: LDBC ic01 closes 342 more arenas per execution
  than with the region (538 against 196) and takes 9.3 ms more (23.7 against 14.4 ms), about 27 us each. At that
  price the closes explain the fixed-cost queries' spilling-on cost (ic01 +3.5 ms with 195 extra closes), but at most
  about 0.2 s of LSQB q7's +0.6 s, and the 2,100 closes D1-D3 removed from q7 about 57 ms, inside the spread.
- The fixed-cost queries' closes did not change: there a partition run holds one chunk, so a run's arena replaces
  one arena, and the rest are grown replacements and aggregate read-back directories, which D2 kept per buffer.
- Gate: spilling on against off at 4 GiB is +23 % for q7, +19 % for q8, +31 % for ic01 and +150 % for ic07, so the
  10 % gate is not met. The mechanism is removed (D5).

### D5. Outcome: per-run arenas removed, scope unregistration kept

Per-run arenas (D1-D3) were a fair implementation of grouping by run: every run-shaped scope with spillable state
that exists without a spill was grouped, and the only exclusions (growth, read-back) were measured as retention or
leak problems when included. They cannot reach the fixed-cost queries' closes, and the larger queries' cost is not
mostly arena closes, so the idea "one arena per run" is closed; "fewer arena closes for spillable state" is not: a
group spanning a worker's partitions with a retention cap, or keeping small spillable buffers in the region until
they grow, would reach ic01 and ic07, and draft 067 first attributes the larger queries' spilling-on cost. D4 stays:
040's accumulate runs and sort blocks already create a scope per run or block, so a thrashing consumer accumulated
closed scopes before this change too.

## Risks / Trade-offs (of the removed mechanism)

- A run's first allocations that grew away stay reserved until the run ends, and the consumer's measured bytes do not
  count them; they are bounded by each buffer's initial size.
- Each run scope is a scope object: the number grows with partitions times runs, like the runs themselves.
