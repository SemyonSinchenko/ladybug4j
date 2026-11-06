# Proposal

Depends on: 111-add-variable-length-paths, 108-add-nested-value-vectors.

## Why

Nested types appear throughout real schemas and results. STRUCT, MAP and UNION need offset/validity-correct vectors, decode, and export.

## What Changes

- For STRUCT, MAP and UNION:
  - native decode (child columns, offsets, validity), with offsets validated as
    monotonic and in-range;
  - on the nested `ValueVector` forms of change 108 (no second hierarchy);
  - binding and functions;
  - Arrow export mapping;
  - key encoding where native allows comparison.
- Field access, map functions, union tag semantics, and nested Arrow export (struct, map and dense union).
- Update the contract `Types` table support levels (maintainer-approved), and extend
  every exhaustive switch.
- **Tests:** empty, null and nested-null values; deep nesting; sliced vectors;
  compatibility decode fixtures.

- Builds on the parameterized `LogicalType` from change 35.1.

Scope details, fixed by the design:
- The approved contract edit changes only the STRUCT, MAP and UNION rows, from NONE to QUERY with provenance `112`, and only the Types.java line of `contract.sha256`. The approval is the maintainer's "(maintainer-approved)" line above, committed by the maintainer in 5d5abb0, as for change 42.1's contract edit. The lead recorded this reading on 2026-11-05 (review round 1). No other human-owned contract edit is authorized.
- Recursive admission now lets LIST, ARRAY, STRUCT, MAP and UNION nest in each other over the existing QUERY leaves.
- Syntax: struct literals (`{a: 1}`) and named function arguments (`name := expr`).
- Functions: `STRUCT_PACK`, `STRUCT_EXTRACT` and dot access, `MAP`, `MAP_EXTRACT`/`ELEMENT_AT`, `MAP_KEYS`, `MAP_VALUES`, `SIZE`/`CARDINALITY` over MAP, `UNION_VALUE`, `UNION_TAG` and `UNION_EXTRACT`. Also the six comparisons, grouping, DISTINCT and COUNT over these types.
- The dense-union execution form gains an execution-only parent validity bitmap, because native tells a null union apart from a valid union whose member value is null.
- Recorded divergences from native `v0.22.1`, where native loses information:
  - `MAP_KEYS` and `MAP_VALUES` keep fixed-width nulls;
  - `UNION_EXTRACT` of an inactive member is null;
  - unions with same-typed members export their stored tag.

## Non-goals

- Other types.
- Casts between nested types, and casts of nested values to STRING.
- ORDER BY keys and MIN/MAX over nested values (native rejects both).
- NODE, REL and path values (changes 113–114).
- `KEYS` and other node/rel functions.
- Map key checks, which native disables by default.
- Relationship-table scans of nested properties.
- Python or TUI rendering changes beyond the existing Arrow values.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/contract-surface`: approved STRUCT/MAP/UNION rows and recursive admission over all nested types.
- `common/vector-memory`: dense-union parent validity and union null semantics in shared nested operations.
- `storage/native-node-scan`: struct, map and union column decode, tag validation, bounds and fixture provenance.
- `parser/cypher`: struct literals and named arguments.
- `binder/query-binding`: nested query types, field access, the function tranche, comparison and key admission, and the `id()` STRUCT path.
- `expression/scalar-engine`: struct, map and union value semantics, allocation and tier equivalence.
- `codegen/kernel-emitter`: single-source structural definitions and explicit fusion limits for the new operations.
- `main/arrow-export`: public struct, map (`+m`) and dense-union mapping, stored-tag export, null-key failure and lifetime.

## Impact

Touches `common`, `storage`, `parser`, `binder`, `function`, `expression`, `processor`, `codegen` and `main`, plus Python integration tests and committed fixture generation. No dependency is added. The support matrix and build manifest are regenerated with the existing targets.
