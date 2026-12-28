# Proposal: Compile constant divisors and list literals

Status: implemented (2026-12-28), from the eager-mode analysis of the custom/boolean group.

## Why

In the snb-finbench-custom run, `ladybug4j-eager` is no faster than `ladybug4j` on custom/boolean,
because no main filter or projection of b1-b9 compiles; only the join build and probe do. On b8
the filters are about 190 of the roughly 280 ms of CPU in the probe pipeline (laptop, SF0.1).
The blockers:

1. b7, b8, b9: `ExpressionDescription.mayRaise` takes `%` and `/` as able to fail whatever the
   divisor, so an `AND`/`OR` whose right side holds `c.id % 2` is lowered to a guarded `CASE`. A
   flat fallible node in a later branch then makes the `CASE` unsupported ("CASE branch can fail
   outside the rows it produces"). The interpreter also pays for it: such an `AND`/`OR` takes the
   short-circuit evaluator instead of the dense kernel.
2. b1, b3, b5: `x IN [literal list]` is `LIST_CONTAINS` over a list operand, which the fused stage
   ABI cannot borrow.
3. b2, b4, b5: a `CASE` or `COALESCE` with a string result is not fixed-width (not in scope here).

## What Changes

- An integer `%` or `/` whose divisor is a constant other than 0 and -1, possibly behind integer
  casts, cannot raise. The short-circuit lowering, the interpreter, scan predicates and adaptive
  filters use this.
- The binder rewrites `x IN [c1, ..., cn]` over at most 8 non-null constants of `x`'s type to
  `x = c1 OR ... OR x = cn`, keeping the call's name. Generated stages lower a constant list of up
  to 16 elements the same way; longer lists keep the list kernel.
- Tests: semantics unchanged (both modes, nulls, a zero or -1 divisor still raises), the regions
  of b1, b3, b5, b7, b8 and b9 compile.
- Follow-ups: drafts 421 (C2 compile latency of large fused stages) and 422 (string-result
  `CASE`).

## Capabilities

### Modified Capabilities
- `expression/scalar-engine`, `optimizer/rules`, `binder/query-binding`, `codegen/fused-stages`

## Impact

`expression` (`ExpressionDescription`, `ConstantDivisors`), `function` (`ConstantListMembership`), `binder` (`ExpressionBinder`), `codegen` (`StageIRBuilder`).
