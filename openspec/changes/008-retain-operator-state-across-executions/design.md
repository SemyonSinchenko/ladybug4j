# Design

## Context

Change 135.9, design "Task 1.1 result", option S, and the first draft of its D1 and D3 (statement
cache keyed by plan identity, worker index and stage bindings; reset contract). Deferred until the
maintainer schedules it.

## Decisions

### D1. Unit of retention

The worker's operator instance list, the sink included, retained as a whole per worker. A worker
whose pipeline contains an operator without a rebind and reset retains only its vectors (change
135.9).

### D2. Rebind and reset

`OperatorLocalState` gains `rebind(WorkerContext)` and `reset()`, implemented per operator. Rebind
replaces every reference to execution state. Reset restores the fresh logical state. Both are
covered by one differential test per operator.

### D3. Gate

As change 135.9's D4, on top of its tree: `q03h` and q03 at SF1, LDBC SF0.1 and SF1 at 1 and 4
workers.
