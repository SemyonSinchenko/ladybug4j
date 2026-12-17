# Proposal

Depends on: 042-group-spillable-state-arenas.

Status: draft stub from change 042 (2026-12-17); the maintainer places it in the order table.

## Why

With a spill directory, a query pays for spilling even when nothing spills. `attribution-040` on the 042 tree (AWS
c7i.4xlarge host C, 4 workers, 4 GiB budget, `-Xmx2g`, 1 round) measured spilling on against off: LSQB q7 3,391 against
2,756 ms (+23 %), q8 +19 %, LDBC-shaped ic01 14.6 against 11.1 ms (+31 %), ic07 1.0 against 0.4 ms. Change 042 measured
that shared-arena closes of spillable buffers cost about 27 us each and explain the fixed-cost queries' part (ic01 195
extra closes per execution, ic07 33), but at most about 0.2 s of q7's 0.6 s; grouping arenas per run removed 25-40 %
of the larger queries' closes without moving their times, and did not reach the fixed-cost queries' closes (one chunk
per partition run, growth, aggregate read-back directories). Spilling is off by default.

## What Changes

- Attribute the spilling-on cost of q7 and q8 with nothing spilled (JFR and the arena census, spilling on against off,
  the same tree): spillable hash-table partitioning, grant checks and amortized seal checks, owner-arena allocation
  outside the region, aggregate read scopes, pre-aggregation differences.
- Candidates for the fixed-cost part, each against 042's measurement: small spillable buffers kept in the execution
  region until they grow or their consumer first spills; a spill group per worker scope with a retention cap.
- Gate: the 042 gate, spilling on against off within 10 % at 4 GiB when nothing spills.

## Impact

`common` (memory, spill), `processor`.
