# Proposal

Depends on: 109-add-list-and-array-types.

## Why

Variable-length relationship patterns (`-[*1..2]->`) and shortest paths are common
Cypher read features. Natively they run as a recursive-extend operator over the GDS
frontier machinery. The general graph-algorithm layer (change 200 and changes 201–203) is
deferred, but changes 111–114 and 136–144 need the part of it that drives iteration.

Pipelines currently run one after another under a blocking coordinator
(`QueryProcessor` → `Task.run`). A recursive operator that schedules iterations inside a
fixed worker pool could deadlock it. The scheduling model for iterative work must
therefore be decided before the operator exists.

## What Changes

- **Scheduling decision**, recorded in `design.md`: how an iterative operator runs its
  levels or iterations on the shared worker pool without blocking a pool thread on work
  queued behind it.
  - The design states the chosen model and the deadlock argument.
  - It also states how cancellation and early completion (change 46) reach every
    iteration.
- **Minimal frontier runtime** in `graph`:
  - dense bitmap and sparse list frontiers switched by size;
  - morsel dispatch over CSR node ranges;
  - per-node primitive state arrays leased from `EXECUTION`;
  - level-synchronous iteration with bounded waits.
- Enough for recursive extend and shortest paths, and no more: no algorithm API, no
  projected graphs, no convergence framework.
- **Hooks for change 136, designed now and used later:**
  - an edge-step hook: a borrowed kernel on change 105's kernel ABI (build-time first; change 134's generated extend kernels attach to the same hook)
    evaluated per neighbor batch, which can read relationship properties and
    per-frontier-entry state;
  - frontier entries that may carry a small fixed-width state tuple (for example the
    last edge timestamp) in primitive SoA buffers. They are not limited to node
    identity.
  - The design shows that both hooks cost nothing when unused.
- **Native-plan check:** `design.md` verifies at the tag whether native
  variable-length plans need `ACCUMULATE` or path-property probes when no path value
  is returned. If they do, the maintainer is told before work continues: change 148,
  which adds factorized accumulate, now comes later in the order.
- No per-node or per-edge Java objects. Allocation budgets cover steady-state levels.
- **Tests:**
  - BFS levels against a reference on small graphs;
  - frontier switching;
  - cancellation mid-iteration;
  - early completion;
  - a deadlock test that saturates the pool with recursive operators in concurrent
    queries.

## Non-goals

Variable-length and shortest-path Cypher (changes 111–114 and 136–144); graph algorithms and projected
graphs (deferred: changes 200, 201–203).

## Capabilities

### New Capabilities
- `graph/recursive-runtime`: frontiers, level iteration and the scheduling of iterative
  operators.

### Modified Capabilities
- `processor/pipeline-runtime`: scheduling of iterative operators.

## Impact

`graph`, `processor`. No support-matrix entry changes status; `RecursivePath` remains a
placeholder until change 111.
