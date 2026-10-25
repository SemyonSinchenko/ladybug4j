# Proposal

## Why

Planning and code generation cannot operate safely on parser nodes. Ladybug-style binding must resolve catalog identities, variable scopes, physical types, nullability, overloads, effects, and errors before optimization or SIMD decisions.

## What Changes

- Mirror native binder concepts: binder scope, query graph collection, node/relationship expressions, property expressions, bound predicates, projection/aggregate/order info, statement result, expression IDs, and source locations.
- Bind labels, relationship types/directions, variables shared across pattern parts, properties, inline property maps, aliases, and return expressions against an immutable catalog snapshot.
- Implement benchmark logical/physical types and nullability: internal ID, `INT64`, byte-string, `DATE`, and `BOOLEAN`; parse timestamp metadata but leave unsupported timestamp expression operations explicit.
- Define a native-shaped function registry with scalar/aggregate/table descriptor families, resolved overloads, null rules, determinism, side effects, exception rules, scalar implementation, vector capability, and codegen ABI version.
- Implement benchmark functions/operators: equality/inequality/range comparison, three-valued `AND`, `CONTAINS`, `IS NOT NULL`, `DATE` literal conversion, `COUNT`, `COUNT(*)`, `COUNT(DISTINCT)`, and aggregate-result comparison.
- Represent string literals as validated UTF-8 constant bytes and dates in the confirmed physical representation. Do not retain `java.lang.String` in executable expression nodes except diagnostic names.
- Identify aggregates, grouping keys, distinct requirements, ordering, limit, and output names exactly as native semantics require.
- Record catalog/function dependency versions in prepared statements and reject execution after incompatible catalog change; mutable catalog behavior remains a placeholder.
- Produce stable source-located errors for unknown/ambiguous variables, labels, relationships, properties, functions, invalid aggregate use, type mismatch, and unsupported otherwise-valid features.
- Differential-test bound expression/result semantics against Ladybug `v0.21.1`, including nulls, Unicode constants, dates, aggregate aliases, and all 30 queries.

Acceptance requires fully typed, catalog-resolved bound statements for the benchmark with no parser node or unresolved name entering logical planning.

## Capabilities

### New Capabilities
- `binder/query-binding`: Native-shaped catalog binding, scopes, typed expressions, function resolution, null/effect metadata, and aggregate analysis.

### Modified Capabilities
None.

## Impact

Adds binder and function contracts/implementations used by logical planning, scalar evaluation, optimizer legality, StageIR, and result schemas.
