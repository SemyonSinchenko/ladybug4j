# Proposal

Draft stub from change 093 (2026-12-23); the maintainer places it in the order table.

Depends on: 093-make-grant-checks-and-copy-counters-cheap-when-nothing-spills.

## Why

With a spill directory configured, a query that never spills still runs slower than with spilling off. After 093
cut the grant checks and copy counters, LSQB SF1 q7 and q8 run at 1.12 and 1.13 of spilling off (base 1.22 and
1.23; AWS c7i.4xlarge host B, C1E/C6 off, 4 workers, 4 GiB budget, 3 rounds, noise twin 1.01, nothing spilled).
The cell metrics show why: every spillable buffer gets a segment scope of its own (the memory contract's rule for
spillable state), so q7 counts 8,293 `REGION_SPILLABLE` fallbacks and 8,294 arena closes per execution against
1,638 arena closes with spilling off; q8 4,362 and 4,363 against 615.

## What Changes

- Let spillable state allocate from the execution region while it is resident, and move a buffer to a scope of its
  own (or copy it out) only when its consumer decides to spill it; the region's closed-bytes accounting covers the
  slices left behind. This changes the memory contract's list of reasons for an own scope, so it needs a spec delta
  and the maintainer's agreement.
- Or: batch the spillable buffers of one consumer into one scope per consumer partition instead of one per buffer.
- Gate: LSQB SF1 q7 and q8 and the spill suites' volume tests, spilling on within 5 % of off when nothing spills,
  spilled bytes and read-back unchanged when it does, 4 workers, noise cell, four forks.

## Impact

`common` memory (execution region, spill registration), `processor` (hash table, aggregate and row-buffer spill
consumers).
