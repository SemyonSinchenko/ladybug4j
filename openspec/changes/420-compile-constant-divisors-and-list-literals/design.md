# Design: Compile constant divisors and list literals

## Context

In the snb-finbench-custom run, eager code generation gave custom/boolean no gain, because no
main filter or projection of b1-b9 fused. Three causes, found with `explain(codegen=True)` on
SNB SF0.1:

1. `ExpressionDescription.mayRaise` took every `/` and `%` as able to fail. An `AND`/`OR` whose
   right operand holds `c.id % 2` short-circuits: the interpreter runs it through the
   short-circuit evaluator, and lowering builds a guarded `CASE`. A flat fallible node in a later
   branch then keeps the region scalar ("CASE branch can fail outside the rows it produces").
   Affects b7, b8 and b9.
2. `x IN [literal list]` is `LIST_CONTAINS` over a list operand, a fusion boundary. Affects b1,
   b3 and b5.
3. A `CASE` with a `STRING` result does not fuse (b2, b4, b5): draft 422.

## Decisions

### A constant divisor other than 0 and -1 cannot fail

Integer division fails only for a zero divisor and for the minimum over -1. A non-null constant
divisor outside {0, -1} rules both out. An integer cast keeps a constant's value or fails itself,
and the cast's own kernel still counts, so the rule looks through integer casts. `INT128`
(`Int128` constants), decimals and floating types are left out. The rule lives in
`ConstantDivisors` (expression module) and refines `mayRaise` only; the kernel descriptors keep
their declared error behaviour, so generated code still passes the error sink and the stage IR
node stays fallible (its failure checks cost nothing when they never fire).

`mayRaise` also decides scan-predicate and adaptive-filter ordering, so such a conjunct may now
move ahead of others. That matches the optimizer requirement once "error-free" includes the
rule, hence the MODIFIED requirement.

### Short lists are rewritten in the binder, longer ones in lowering

The binder rewrites `x IN [c1..cn]` into `x = c1 OR ... OR x = cn` for n <= 8 non-null constants
of `x`'s type, when `x` is a property or a cast of one, so every tier and the optimizer see
comparisons (scan predicates, zone maps). It keeps the call's unique name and rendering, so
column names do not change (checked against HEAD on SNB). Null elements are excluded because
`LIST_CONTAINS` skips them while `x = NULL` is null. Floating elements are excluded because
their equality and the list comparison may treat NaN and signed zeros differently (and
`INT32 IN [doubles]` is unsupported anyway).

Lowering (`StageIRBuilder`) turns a `LIST_CONTAINS` over a constant list of up to 16 elements
into the same chain of existing `EQUALS` and `OR` definitions, so no new kernel or second
definition is needed. Longer lists stay on the list kernel, because a dense chain evaluates every
comparison with no early exit. On b5 (laptop, SF0.1, eager, 40x10 runs, last three rounds), a
limit of 64, which fused its 24-string list, gave 13.4-13.7 ms against HEAD's 10.1-11.2. A limit
of 16, which fuses only the 10-integer list, gave 9.5-11.5 against 9.1-10.9 (neutral). The limit
is scoped to that one measurement. Re-open it with a per-type or per-density measurement.

## Measurements

All on the laptop with SNB SF0.1, `/tmp/ex2/Time.java`-style single-JVM runs: 30 rounds of 10
queries, last three rounds, one mode per JVM, HEAD (73fa78d2) against the change in the same
session. Rows of b1-b9 and 18 edge-case queries (null elements, null values, 12- and 10-element
lists, divisors 0, -1 and a cast) were identical to HEAD in both modes.

| query | eager HEAD | eager 420 | interpreted HEAD | interpreted 420 |
|---|---|---|---|---|
| b1 | 6.3-7.2 | 5.2-6.6 | 7.3-8.1 | 7.3-7.7 |
| b3 | 9.1-9.9 | 5.6-5.8 | 10.6-11.0 | 10.4-11.8 |
| b5 | 10.4-11.2 | 9.5-11.5 (limit 16) | 10.2-10.8 | 10.4-11.9 |
| b7 | 31.3-32.5 | 19.2-20.4 | 26.1-27.0 | 20.2-21.4 |
| b8 | 32.1-34.4 | 21.0-21.3 | 31.6-34.5 | 27.6-30.5 |
| b9 | 43.5-48.6 | 19.0-19.4 | 42.2-43.6 | 38.7-40.0 |

Scope: one laptop, one scale, warm, default workers; not an AWS gate. When the interpreted and
eager connections share one JVM, the b7 stage sometimes waits 10-15 s for its C2 compile and
runs at about 165 ms until then: draft 421.

## Risks

- Denser `AND`/`OR` evaluate the divisor everywhere. A very selective left operand over an
  expensive right operand could cost more than the short-circuit did. b7-b9 got faster in both
  modes. Re-open the rule for the interpreter if a workload shows otherwise.
