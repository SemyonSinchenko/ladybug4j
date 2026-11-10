# Proposal

Depends on: 107-add-adaptive-tiered-compilation.

## Why

`OR`, arithmetic, and `CASE` have no scalar kernels yet, so they are neither supported nor generated.

## What Changes

- Scalar kernels with native semantics:
  - three-valued `OR` (`NOT` moved to change 117 on 2026-11-09);
  - `+ - * / %` and unary minus with native overflow and division-by-zero behavior and error order,
    over the supported numeric types;
  - simple and searched `CASE`.
- Every kernel follows the change 105 contract, so fused stages cover these
  expressions from the start. Checked arithmetic reports overflow and division by
  zero through the deferred-error protocol, in native error order.
- `CASE` is fused as branch-free selects where every branch is infallible, and
  otherwise evaluates each branch only over the rows that select it. Native `v0.22.1`
  evaluates every branch over the whole batch, so whether it raises an error depends on
  the batch's other rows; Ladybug4j does not copy that, by maintainer decision of
  2026-11-09, and records the divergence.
- `IS NULL`, which today is rejected while `IS NOT NULL` is supported.
- Binder and expression support entries are updated.

Scope details, fixed by the design (plan step, 2026-11-09):
- Parser: arithmetic operators, unary minus on non-literals and `CASE` are transformed as native
  does. Their unsupported-syntax entries `ARITHMETIC_OPERATOR` (80) and `CASE_EXPRESSION` (87)
  are removed and the codes retired. Factorial keeps `UNARY_OPERATOR` (81); bitwise operators keep
  `BITWISE_OPERATOR` (82).
- Function registry: `+ - * / % ^` and `NEGATE` register every native overload in native order,
  so resolution and mismatch text match native. Only the `INT64` overloads are implemented.
  The others resolve as native does and then fail with a stable unsupported diagnostic: other
  numeric types, DECIMAL, `DATE ± INT64`, `DATE − DATE`, string and list concatenation, the
  INTERVAL and TIMESTAMP overloads, and `^`, whose only overload is DOUBLE. Each later type change
  implements its own overloads.
- Binder: native bind-time simplification of `OR`, `NOT`, `CASE` and the arithmetic identities,
  before constant folding, because it decides column names and whether an error is raised.
  `length(p)` over a mixed path binds through native's addition rewrite.
- `CASE x WHEN NULL` is rejected with a stable unsupported diagnostic. Native rewrites that WHEN
  as `IS_NULL(NULL)`, which matches every row; Ladybug4j does not copy that.
- Exclusions with stable diagnostics, before side effects: `XOR`, factorial, bitwise operators,
  and every unimplemented overload above.

## Non-goals

New numeric types (changes 121–123); temporal arithmetic (changes 124–125); string
concatenation (no owning change yet); explicit Vector API kernels (change 129).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `parser/cypher`: arithmetic, unary minus and `CASE` are transformed; codes 80 and 87 retired.
- `binder/query-binding`: `OR`, `IS NULL`, arithmetic overloads, `CASE` binding and result type,
  simplification, nullability, and the `length` addition rewrite.
- `expression/scalar-engine`: three-valued `OR`, `IS NULL`, checked `INT64` arithmetic, and the
  `CASE` evaluator family.
- `codegen/kernel-emitter`: the three-valued `OR` null rule, and arithmetic definitions with
  their failure companions.
- `codegen/query-specific-simd`: fused `INT64` results, `OR`, and fused `CASE` regions.

## Impact

`parser`, `binder`, `function`, `expression`, `codegen`, `processor` (expression mapping), `main`
(end-to-end tests), `python` (diagnostic map). No contract-surface edit.

Support-matrix delta:
- `LBJ-parser-unsupported-expressions` stays PLACEHOLDER; it no longer receives arithmetic,
  unary minus on non-literals or `CASE`.
- `LBJ-binder-unsupported-expressions` stays PLACEHOLDER; it no longer receives `OR` or
  `IS NULL`, and gains `CASE x WHEN NULL`.
- The `CaseExpressionEvaluator` entry moves from PLACEHOLDER to IMPLEMENTED, and the
  `LBJ-expression-case-else` diagnostic is retired.
- The function, kernel, evaluator, stage-IR and mapper scopes gain `OR`, `IS_NULL`, the `INT64`
  arithmetic overloads and `CASE`.
