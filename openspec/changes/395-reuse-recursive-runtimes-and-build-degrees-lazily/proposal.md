# Proposal: Reuse recursive runtimes and build degrees lazily

Status: draft stub from change 387 (2026-12-27); scope to be designed.

## Why

Change 387 made a recursive run zero only the pages of the nodes it reaches, and made source
enumeration jump between masked offsets. Two setup costs that grow with the node tables remain:

- every execution still allocates a `FrontierRuntime` with table-sized node arrays (unzeroed, so
  only touched pages are faulted in) and per-slot state. A prepared statement could keep its
  runtime across executions, as runs already reuse one runtime through epochs, if the runtime's
  memory moved to statement-retained memory and its scans were rebound to each execution's snapshot;
- a run that may expand bottom-up (first-visit runs without states over both directions, that is
  shortest paths) builds every node's degree and zeroes every page before its first level, even
  when every level stays top-down. The direction heuristic reads the degrees, so a lazy build needs
  a heuristic that starts from the frontier's own degrees.

## What Changes

- Measure 387 on the maintainer's benchmark rerun first; keep each item only on a measured win.
- Statement-retained recursive runtimes, under the memory rules for retained chunks.
- Degrees and full zeroing only when the heuristic first chooses a bottom-up level.

## Capabilities

### Modified Capabilities
- `graph/recursive-runtime`

## Impact

`graph`, `processor` (`RecursiveExtend`).
