Depends on: 108-add-nested-value-vectors.

# Proposal

## Why

Change 108 supplies nested execution and publication, but stored LIST and ARRAY values still cannot be queried. This tranche connects their native storage, expressions and Arrow results without introducing a second value hierarchy.

## What Changes

- Decode native LIST/ARRAY size, end-offset, null and child columns into change 108's vectors. Validate native ranges before copying; emitted Arrow list offsets are monotonic. Include nested LIST/ARRAY over the existing query leaf types and stored scan-only leaves without promoting those leaves to query support.
- Bind complete types, list literals, indexing, slicing, IN, six comparisons, grouping, DISTINCT and COUNT over query-admitted list/array shapes. Reuse existing nested key semantics; nested ORDER BY keys remain unsupported.
- Implement LIST_CREATION, ARRAY_VALUE, SIZE/CARDINALITY, LIST_EXTRACT/ELEMENT, LIST_SLICE, LIST_CONTAINS/HAS, LIST_POSITION/INDEXOF, LIST_CONCAT/CAT, LIST_APPEND, LIST_PREPEND, LIST_REVERSE and INT64 RANGE, with the pinned aliases and overloads described in the design.
- Implement LIST_TRANSFORM and LIST_FILTER lambdas over currently supported expression bodies. The pinned grammar has no bracket-comprehension production; do not add syntax absent from native.
- Generate batch kernels from single per-value definitions, including borrowed structural operands, and give unsupported fusion regions an explicit reason. Scalar children continue to use the same kernel emitter in both tiers.
- Publish query-produced LIST as Arrow list and ARRAY as fixed-size-list through the existing recursive export path.
- The operator explicitly approved changing only LIST and ARRAY from NONE to QUERY, provenance 109, and the corresponding Types.java contract hash entry on 2026-11-04. No other human-owned contract edit is authorized.
- Test native storage fixtures, malformed ranges, null/empty/nested values, slices, selections, allocation bounds and Python release stress.

## Non-goals

STRUCT/MAP/UNION or graph-valued descendants; new scalar query types; arithmetic, parameters, UNWIND (145), nested ORDER BY keys, COLLECT/LIST aggregate additions, LIST_REDUCE, quantifier functions, sorting/uniqueness/list numeric reductions, string-list joining, array numerical functions, and casts beyond existing scalar rules. Unlisted native functions and overloads retain their stable unsupported diagnostics.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/contract-surface`: approved support rows and precise recursive admission.
- `common/vector-memory`: query use of the existing structural foundation.
- `storage/native-node-scan`: list/array scans, bounds and provenance.
- `parser/cypher`: list syntax and lambda transformation.
- `binder/query-binding`: parameterized overloads, lambda scope and key admission.
- `expression/scalar-engine`: list evaluation and bounded lambda child domains.
- `codegen/kernel-emitter`: single-source structural operand definitions and explicit fusion limits.
- `main/arrow-export`: public LIST/ARRAY mapping and lifetime.

## Impact

Touches common, storage, parser, binder, function, expression, processor, codegen and main, plus Python integration tests and committed fixture generation. No dependency addition is needed. LIST and ARRAY contract status becomes IMPLEMENTED within the declared Q1 shape/function subset; update existing nested-vector, node-scan, parser, binder, evaluator, function and export scopes and add LIST/ARRAY to A0 claims. Keep scan-only descendants and unlisted functions explicitly partial or unsupported. Regenerate support-matrix.json and build-manifest.json using existing targets.
