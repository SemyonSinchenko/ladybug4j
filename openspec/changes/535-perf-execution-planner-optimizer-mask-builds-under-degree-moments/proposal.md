# Proposal: Keep masked builds under degree moments (SNB bi16)

Status: draft stub, from change 492 (2027-01-02); not implemented; unplaced.

## Why

Change 492 turned `DegreeMomentEstimates`, `ClosureSampleEstimates` and `NegatedEdgeDensity` on by
default. Its gate (AWS c7i.4xlarge, C1E and C6 off, benchmark-project SNB schema at SF1, adaptive,
8 workers, 4 rounds, noise cell 1.00) measured bi16 at 7.23x the old default with moments and
closure samples, and 7.99x with the density rule as well (8.9 ms to about 65 ms). A single-process
timing on the same host (15 runs each, plan cache off) attributes it to moments alone: old default
69 ms, moments 134 ms, closure samples 71 ms, moments and closure samples 132 ms; both return 0 rows
with the gate parameters.

The plans differ in the first `MATCH`. Without moments, the `HAS_CREATOR` scan from `person1` that
builds the `message1` hash table is masked by the messages of the tag (`SCAN_REL_TABLE ...
maskedBy=[60]`), so it reads the tag's messages only. With moments, join order builds that hash
table from an unmasked scan of every `HAS_CREATOR` edge of the database (`#65 SCAN_REL_TABLE
HAS_CREATOR:bwd` without `maskedBy`) and probes it twice; the tag side's semi mask moves to the
message scan. The moments cost model charges a filter over a full scan its table unless a build
masks it (change 493), but the unmasked relationship scan of a build is charged its estimated rows
only.

## What Changes (candidate)

1. Attribute the cost difference with the join-order trace of bi16's first part under both rule
   sets, on the SF1 statistics.
2. If the unmasked build is underpriced, charge a build side's unmasked relationship scan at least
   what it reads, as the filter-over-scan term does, or keep the masked order when costs tie within
   the estimate's error.
3. Gate on bi16, the 492 gate corpus (LSQB q3 q4 q8, LDBC regression q01 q07 q21 q23 q26 q27, the
   shapes, benchmark-project SNB) with a noise cell, 4 rounds, 1 and 8 workers.

## Capabilities

### Modified Capabilities
- `optimizer/rules` (degree-moment join-order estimates)

## Impact

`optimizer` (join-order cost under `DegreeMomentEstimates`).
