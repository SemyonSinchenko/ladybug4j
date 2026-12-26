# Proposal

Status: draft stub from change 301 (2026-12-26).

## Why

The SPI closure test of change 301 pins five packages that the SPI model reaches although they
are not exported, so a plugin receives objects whose types it cannot name:

- `parser` (`SourceSpan`) and `parser.expression` (all 13 types): `BoundExpression` reuses the
  parser's `ExpressionType` and `SubqueryType`, keeps the source span, and `LambdaExpression` keeps
  the `ParsedLambdaExpression` body (rebound per element type);
- `parser.query` (9 types): `BoundMatchClause` reuses `MatchClauseType`, `PathSemantic`
  `QueryRelType`, and the parsed subquery keeps its pattern elements;
- `common.compat` (`InternalId` through `ValueVector`, `StableCode` through `CopyReason`);
- `common.compat.ser` (the serialized logical type through `LogicalType`).

## What Changes

- Move the shared vocabulary (expression kinds, subquery kinds, match-clause and relationship
  pattern kinds, source spans) into an exported model package used by both parser and binder, or
  give the bound model its own enums; replace the parsed lambda body in the bound model with a
  bound form or an opaque handle.
- Export `InternalId` and `StableCode` from a model package, and move the serialized-type
  conversion off `LogicalType`'s public signature.
- Shrink the known-leak list of `ModuleExportsTest` to empty.

## Non-goals

- Changing parser or binder behaviour.
