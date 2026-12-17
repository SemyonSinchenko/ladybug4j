# Proposal

Depends on: 011-spill-probes-and-recursive-state, 040-spill-accumulated-tables-and-recursive-state,
041-retire-execution-region-memory-under-pressure.

## Why

With spilling on, every buffer of spillable operator state takes a shared arena of its own (common/memory
"Execution region exclusions and cap": spillable state uses an owner arena; AGENTS.md "a buffer gets a segment scope of
its own only by a rule": spillable state), so that spilling a run returns its bytes at once. Each arena close is a VM
handshake with every thread. `attribution-040` on the 041 tree (AWS c7i.4xlarge, 4 workers, 4 GiB budget, nothing
spilled) counted per execution 196 arena closes for LDBC-shaped ic01 against 1 with spilling off, 34 for ic07,
4,014 for ic05, 8,287 for LSQB q7, with medians of 14.4 against 11.4 ms (ic01), 0.9 against 0.4 ms (ic07) and 3,291
against 2,731 ms (q7). Spilling is off by default, so the default configuration does not pay it; a database with a
spill directory pays it on every query. An instrumented run attributed the arenas mostly to hash-table worker state
(partition chunks over the whole chunk ladder, 8 KiB to 2 MiB), then to accumulate runs and aggregate read scopes.

## What Changes

- Measured and rejected (design D1-D3, Measurements): one arena per run of spillable state, for hash-table partition
  runs, accumulate runs and sort runs. It cut the arena closes of the larger queries by 25-40 % with spilling on and
  left their times unchanged, did not touch the fixed-cost queries' closes, and so could not meet the gate; the
  mechanism is removed and AGENTS.md's rule list is unchanged.
- Kept: a closing scope leaves its parent's registration (common/memory "Closed child scopes leave their parent"),
  found when per-run scopes ran a thrashing aggregate out of Java heap; accumulate runs (040) and sort blocks already
  create a scope per run or block. The in-memory spilling test harness stops hiding a query's failure behind its
  spill-files assertion.
- Follow-up: draft 067 attributes the cost of spilling on when nothing spills.
- Gate (not met by the rejected mechanism): LDBC-shaped SF1 and LSQB SF1 at 4 GiB, spilling on against off, within
  10 % when nothing spills; the spill tests and their leak checks unchanged.

## Impact

`common` (memory: `MemoryScope`); `main` test harness `InMemoryQueries`. Spec: common/memory (ADDED "Closed child scopes
leave their parent").
