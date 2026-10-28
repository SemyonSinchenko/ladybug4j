# Proposal

## Why

The project’s deliberate JVM experiment is to replace eligible native-style evaluator/virtual-call chains at the end of planning with query-specific fused code and manual SIMD, while preserving every earlier Ladybug layer and all graph/storage boundaries.

## What Changes

- Define typed SSA-like `StageIR` lowered only from an optimized mapped physical pipeline. Values carry physical/logical type, validity, encoding, row/factorization domain, effects, errors, source location, and liveness.
- Classify nodes with `VECTOR_DENSE`, `VECTOR_MASKED`, `VECTOR_GATHER`, `SCALAR_LANE`, `SCALAR_BATCH`, `BARRIER`, `SIDE_EFFECT`, or `UNSUPPORTED` based on operation, physical type, encoding, selection, and JDK species.
- Partition straight-line regions into SIMD blocks and scalar islands without Arrow conversion or buffer copying. CSR expansion, index traversal, hash mutation, aggregation state, sort/top-k, and variable-cardinality output remain reusable physical operators/helpers.
- Generate trusted Java source implementing a small `CompiledStage` ABI. Constants, UTF-8 literals, regex/collator placeholders, catalog objects, and function handles live in typed slots; no user text, raw address, or buffer lease appears in source/static fields.
- Emit fused Vector API loops for implemented fixed-width/date/validity/hash operations and stage-08 ASCII equality/contains templates. Use explicit species, full-vector bounds, masked tails, checked offsets, cancellation, and sparse selected scalar fallback.
- Compile with Janino 3.1.12; where Janino/JDK syntax cannot directly express the Vector API, generated code calls versioned precompiled SIMD helpers without changing StageIR.
- Implement canonical cache keys over StageIR, schemas/nullability, template/kernel ABI, JDK/Vector version, species policy, semantics, function versions, and debug mode. Use bounded reclaimable caching and never cache execution buffers.
- Support interpreted, eager compiled, and tiered policies. One execution uses one stable factory; compile failure records diagnostics and falls back to scalar.
- Implement a code generation explain report (`PreparedStatement.explainCodegen()`; native `v0.21.1` has no `EXPLAIN CODEGEN` syntax, so the copied grammar stays unchanged) showing physical pipeline context, blocks/islands, ASCII path, species, selections, materialized values, barriers, fallback reasons, cache status, source size, and compile timing.
- Differential/fuzz every generated stage against scalar and row oracles for nulls, strings, dates, selections, tails, factorization, errors, cancellation, and concurrency.

Acceptance requires eligible benchmark predicate/projection regions to execute as fused generated stages with semantic equivalence and no stage-boundary copy; ineligible regions must remain correct native-shaped operators rather than forced codegen.

## Capabilities

### New Capabilities
- `codegen/query-specific-simd`: Post-planning StageIR, safe Janino fusion, explicit Vector API/ASCII SIMD, scalar islands, caching, fallback, and explainability.

### Modified Capabilities
None.

## Impact

Adds the main Java-specific backend while leaving parser, binder, planner, optimizer, storage, pipeline, graph, and blocking-operator architecture aligned with native Ladybug.
