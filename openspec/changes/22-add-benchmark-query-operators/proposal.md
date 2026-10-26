# Proposal

## Why

The full 30-query target requires a small but important set of blocking and specialized physical behavior beyond streaming scans/extends: distinct projection, distinct counts, grouped counts, top-1, and early Boolean existence. These should fit Ladybug’s sink/local/global design rather than become query-number-specific code.

## What Changes

- Implement result `DISTINCT` over benchmark fixed-width/internal-ID/byte-string keys using worker-local sets and deterministic combine.
- Implement simple `COUNT`, `COUNT(*)`, `COUNT(DISTINCT key)`, and grouped count with explicit null semantics and worker-local/global states.
- Implement grouping by benchmark string/fixed-width keys using byte-oriented hash/equality; retain dictionary IDs only when dictionary identity/lifetime proves equivalence.
- Implement `ORDER BY aggregate DESC LIMIT 1` as bounded local/global top-k with native-compatible null/tie semantics and deterministic output where the query declares order.
- Implement aggregate comparison to Boolean, including empty-input behavior.
- Implement the generic existence sink and optimizer lowering used by count-greater-than-zero queries. For query 30’s cycle, compare already-bound creator internal IDs and stop globally after the first match, with cancellation-safe early completion.
- Implement factorized aggregate inputs without flattening repeated parent payload when aggregate semantics allow; count distinct uses the declared logical key domain.
- Account all blocking state with the query memory governor and fail with a managed memory error. Spilling contracts exist but remain placeholders for SF1 unless measured memory requires implementation.
- Add end-to-end plans for all 30 queries without dispatching on query text/number. Any specialized operator is selected from logical shape and semantic proof.
- Differential-test duplicates, nulls, empty input, grouping, unordered results, top-k ties, multiple workers, early exit, memory limits, and every expected benchmark result.
- Keep full sort, arbitrary composite/nested keys, distinct aggregates beyond count, outer/mark joins, hash join on non-ID keys (the ID-keyed hash join and SIP are stage 20), and spill implementation as placeholders unless future workloads require them.

Acceptance requires all 30 benchmark queries to pass native-oracle correctness through scalar execution; generated execution must pass the same suite when enabled.

## Capabilities

### New Capabilities
- `processor/benchmark-blocking-operators`: Generic distinct, count, grouped count, top-k, and existence operators sufficient for the complete initial workload.

### Modified Capabilities
None.

## Impact

Completes the physical behavior required by the benchmark and exercises local/global sink state, factorization, early completion, and memory accounting.
