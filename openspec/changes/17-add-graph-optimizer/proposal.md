# Proposal

## Why

Ladybug’s performance comes primarily from avoiding work through graph-aware access paths, pushdown, factorization, SIP, and specialized operators. Query-specific SIMD must receive an already good plan; it cannot recover after a poor expand order materializes millions of rows.

## What Changes

- Mirror the ordered native optimizer pipeline and pass/visitor contracts. Each pass reports whether it changed the plan and has deterministic explain output.
- Implement boolean folding and benchmark-safe predicate, property, projection, order, and limit pushdown. Push native metadata predicates below decode only when codec/null semantics permit.
- Implement cardinality/statistics contracts for table rows, node domains, property distinct/min/max, uniqueness, index availability, CSR cardinality/degree, and change epoch. Parse native statistics where supported and use disclosed heuristics otherwise.
- Enumerate graph start/expand orders and cost bound rows, fan-out, output rows, property reads, flatten expansion, index/rebuild startup, and blocking state. Use stable tie-breaking.
- Prefer primary/secondary index access where its reported mode/cost wins; distinguish persisted, rebuilt, and scan access in plans.
- Choose directional packed CSR over generic joins for bound graph endpoints; add sorted adjacency intersection where metadata proves ordering.
- Reconstruct factorization and introduce flatten only where required by aggregate/distinct/result consumers.
- Insert SIP/semi masks for eligible ID joins/scans/extends before property I/O, with a cost/selectivity threshold and explain reason. SIP decisions are recorded in the stage-14 `HashJoin` SIP fields and `SemiMasker` operators; stage 20 executes them.
- Run native passes in native order over the stage-14 optimizable plan: strip flattens, rewrite, reconstruct factorization, then validate at the stage-14 checkpoints. Store estimates in the stage-14 cardinality/cost side table and choose join orders through its cost-aware retention and public plan assembly.
- Add specialized direct relationship/degree/count and existence plans. Mandatory: rewrite `COUNT(DISTINCT c.ID) > 0` in benchmark query 30 to a semantics-preserving early-exit cycle/existence check.
- Rewrite `ORDER BY aggregate DESC LIMIT 1` to top-k; remove provably redundant order/distinct/join work only with semantic tests.
- Keep unsupported native passes present as no-op placeholders clearly marked in optimizer support output, not silently claimed as implemented.
- Test result equivalence, deterministic plans, missing/stale stats, index mode changes, reduced property reads/expanded rows, factorization preservation, SIP, and query-30 early exit.

Acceptance requires all benchmark plans to select legal graph-native paths and stage-14 interpreter work counters (rows per operator, property values read, expanded edges, flattened rows) to show pushdown/specialized-plan savings over an unoptimized reference. Physical-execution counters confirm the same savings when stages 19–20 land.

## Capabilities

### New Capabilities
- `optimizer/graph-aware`: Native-shaped rewrite pipeline, statistics/cost-based graph ordering, access paths, factorization, SIP, and specialized count/existence plans.

### Modified Capabilities
None.

## Impact

Adds optimization and plan-cost behavior controlling storage I/O, graph expansion, index use, blocking operators, and generated-stage boundaries.
