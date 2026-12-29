# Proposal: Keep vectors into cross-group aggregates and sorts

Status: draft stub, from the spill-suite analysis against DuckDB of 2026-12-29. Part of the
maintainer's fix batch; not implemented.

## Why

When an aggregate's group key or a sort's key reads columns of two factorization groups, the plan
flattens every row into a batch of its own before the sink (laptop SNB SF0.1, 86912b8b):

| Query | Sink | Input rows | Batches | Sink CPU |
|---|---|---|---|---|
| spill a1 (`WITH a, c, count(*)` over co-likes) | hash aggregate, 715 K groups | 5.69 M | 5.69 M | 4.7 s (12 workers) |
| spill so1 (sort of 2-hop paths) | top-k / sort | 1.57 M | 1.57 M | 1.9 s |
| spill a2 | hash aggregate | 12.0 M | 0.46 M | 3.1 s |

DuckDB works on 2,048-row vectors throughout; a1 takes 126 ms there, against 463 ms in
ladybug4j. The per-batch cost (operator calls, selection handling, cancellation checks, hash
setup) dominates, not the hashing.

## What Changes (candidate)

- Flatten the probe's or the expansion's groups into full output vectors (a flat chunk of up to
  the vector capacity) before an aggregate or sort that needs both groups, instead of emitting one
  tuple per batch. This means the flattened cross product of a flat tuple with an unflat list
  written as one vector, or a buffering step before the sink.
- Count the batches per sink in the profile (already there) and add an allocation-budget test for
  the buffering path.

## Gate

a1, a2, so1, so2 at SF0.1 and SF1; LDBC, LSQB, BI and custom for no slowdown (single-tuple
batches are native's shape and are cheap where the lists are short).

## Capabilities

### Modified Capabilities
- `processor` (flatten and sink input shape)

## Impact

Processor (`Flatten`, hash-join probe output), aggregate and sort sinks.
