# Proposal

Depends on: 005-add-continuous-benchmark-matrix.

Status: draft stub from the 2026-12-11 reset (revisit coverage); scope to be designed.

## Why

Changes 137-140 made aggregate, distinct, order-by and hash-join build state spillable. Three kinds of
state still fail with a managed memory error instead of spilling:

- **Join probes in the root pipeline.** Change 140 split its scope: only the build side spills; re-executing
  probe passes inside `StreamingTask` (needed when a spilled build is probed partition by partition from
  the root pipeline) was left as a follow-up and never numbered (140 design; draft 024 notes it as unowned).
- **Probe inputs, grace-join style.** Option A of change 140 (partition the probe input to disk alongside the
  build) was not taken; no measurement compared it.
- **Recursive extend state.** Frontiers, outboxes and recursive output are not spillable consumers (changes
  110, 111); large variable-length and time-respecting searches can only fail under memory pressure.

Evidence scope: change 140 was archived with its AWS gate task unchecked, so no spill-on performance number
exists for 137-140 at any scale.

## What Changes

- Spilling for root-pipeline join probes (pass re-execution in `StreamingTask`) and, if the design shows it
  pays, grace-join partitioning of probe inputs.
- Spillable recursive state, or a documented bound with a managed error where spilling cannot apply.
- The missing spill-on gate of change 140, measured on the change 005 matrix.

## Non-goals

New spill formats (Arrow IPC stays the only format).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/spill`, `processor/id-hash-join`, `processor/pipeline-runtime`, `graph/recursive-runtime`.

## Impact

`processor`, `graph`, `common`.
