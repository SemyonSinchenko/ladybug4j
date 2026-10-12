# Proposal

## Why

Generated SIMD must have an independent, complete semantic oracle and fallback. Ladybug’s evaluator/function organization should be represented even when Java later fuses equivalent operations into compiled stages.

## What Changes

- Mirror native expression evaluator families: literal/reference/property, function, comparison, boolean, filter/select, aggregate input, path/ID, and case/placeholder evaluators.
- Define versioned kernel/function descriptors containing physical types, null rule, error rule, effects, scalar implementation, capabilities, cost, source location, and generated-template ABI.
- Implement scalar selected-vector evaluation for benchmark fixed-width/date/Boolean operations and stage-08 byte-string operations directly over `ValueVector` buffers.
- Centralize Arrow-polarity validity algebra and three-valued Boolean truth tables. Filters retain only valid `true` lanes.
- Preserve short-circuit/evaluation order where errors or effects make eager evaluation observable. Report deterministic first logical error with source expression context.
- Implement scalar count/count-valid and hash/equality preparation used by aggregate/distinct operators; aggregate state ownership remains in physical sinks.
- Support contiguous, bitmap, and indexed selections, tails, slices, cancellation, and flat/unflat/factorized inputs without per-row Java objects.
- Add a simple row reference evaluator independent from generated/vector templates for end-to-end tests.
- Keep broader arithmetic, decimal, temporal, nested, regex, collation, UDF, and extension evaluators in the correct registry/package as placeholders unless required later.
- Property-test empty/full/tail batches, null patterns, all selection forms, byte strings, dates, error order, cancellation, factorization domains, and equivalence to native fixtures.

Acceptance requires every benchmark expression to execute correctly through scalar evaluators and row reference paths, making generated execution entirely optional for correctness.

## Capabilities

### New Capabilities
- `expression/scalar-engine`: Native-shaped vector evaluator and independent scalar semantics for implemented functions, nulls, selections, errors, and aggregate inputs.

### Modified Capabilities
None.

## Impact

Adds the semantic execution baseline used by physical operators, generated-stage differential tests, unsupported-hardware fallback, and fuzz validation.
