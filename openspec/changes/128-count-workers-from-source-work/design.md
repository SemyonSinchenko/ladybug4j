# Design

## Context

Change 124.15, design sections "Hypothesis cells" (H4, H5, H5b) and "Worker-count regression
analysis": mechanism, evidence, and the requirements a fix must meet.

## Decisions

### D1. Work, not morsels

`PhysicalOperator.morselCount` becomes `exactWork(ExecutionContext)`: node scans report the rows
their morsels cover, hash-aggregate scans the rows of their non-empty partitions, accumulated-table
scans their rows; -1 keeps `min(threads, parallelism)`. Workers = `min(threads, ceil(work / W))`.

### D2. W by measurement

W from {16 k, 64 k, 256 k} rows, chosen by the gate under the default idle states first (the
instance defaults), with shallow states as a check; the decision and numbers go here.

### D3. Gate `gate-128` (at most 60 minutes)

The cells of the proposal, interleaved, the first alternating. Accept: typed `small` core and the
fan-out ladder at 4 and 7 workers within 5 % of 124.10's times or better; LDBC SF0.1 and SF1 at
4 workers not slower than the 124.13 tree under either idle state; no one-worker regression
beyond the two-fork noise.
