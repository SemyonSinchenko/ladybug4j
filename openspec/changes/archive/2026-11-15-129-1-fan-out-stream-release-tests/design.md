# Design

## Context

Change 128's archive records these five failures. The worker count of a source with fewer
rows than one worker's share is one, by design (change 128 D2, W = 16,384 rows).

## Decisions

### D1. A fanned-out test database, not a bigger fixture

A larger fixture would need regenerated native captures for a property of the engine's
parallelism, not of native format. A Java execution option that `_blocking.py` already sets (its
thread count), together with `ExecutionOptions.withRowsPerWorker(1)`, gives the tests their
several producers without touching any fixture or capture.
