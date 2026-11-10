# Design

## Context

See proposal.md for motivation and scope. Changes 117, 118 and 118.1 are archived. An inspection on 2026-11-09 found the starting points below. Java paths are under each module's main package; native paths are under `ladybug/` at `v0.22.1`, a modified Kùzu fork, so only the tag is evidence.

Maintainer decision of 2026-11-09, taken before this design:
- **CASE does not copy native's batch-dependent errors.** Native evaluates every THEN and the ELSE over the whole batch (`case_evaluator.cpp:27-49`). It skips the ELSE only when the WHENs cover every row. Reproduced with the released `lbug` 0.22.1 CLI over `T(id, x)` holding `x` = 1, NULL, 0, 5: `CASE WHEN t.x = 0 THEN 0 ELSE 10 / t.x END` returns 0 for `WHERE t.id = 3` and fails with `Runtime exception: Divide by zero.` for `WHERE t.id = 3 OR t.id = 1`. Ladybug4j evaluates each branch only over its own rows and relies on fusion for speed.

Starting points:
- **Parser.**
  - `Transformer` rejects `+ -` (`:578`), `* / %` (`:587`) and `^` (`:597`) with `UnsupportedSyntax.ARITHMETIC_OPERATOR` (80), unary minus on a non-literal (`:709`) and factorial (`:722`) with `UNARY_OPERATOR` (81), and `CASE` (`:755`) with `CASE_EXPRESSION` (87). Bitwise operators use `BITWISE_OPERATOR` (82).
  - OR, XOR and IS NULL are already parsed as `ParsedOperatorExpression` (`:465-482`, `:608-614`). No parsed case class exists. The exhaustive switch over parsed expressions is `ExpressionBinder.java:79-87`.
  - The parser corpus pins `unsupported-arithmetic-operator`, `unsupported-unary-operator` (`fixtures/native-v49/parser/corpus.yaml:582-591`) and `unsupported-case-expression` (`:620-624`).
  - Native (`transform_expression.cpp`): binary arithmetic is `ParsedFunctionExpression(<op>, l, r)` with raw name `l op r` (`:178-228`); `^` is `PowerFunction::name`; each unary minus on a non-literal wraps `NEGATE`, raw name `"-" + child` (`:231-258`); CASE is `ParsedCaseExpression(ctx.getText())` with the optional operand, alternatives and ELSE (`:616-647`).
- **Binder.**
  - `bindOperator` rejects `OR, XOR, IS_NULL, CASE_ELSE` after binding children (`ExpressionBinder.java:209-226`). `bindAnd` (`:234-250`), `bindNot` (`:256-266`) and `bindIsNotNull` (`:434-446`) are the models. `operatorOverload` (`:1489-1491`).
  - `simplify` (`:1328-1352`) handles only AND. Native `simplifyExpression` (`expression_binder.cpp:200-374`) also handles OR, NOT (`NOT TRUE`, `NOT FALSE`, `NOT NOT x`; change 117 did not port these), CASE (`:338-374`) and the arithmetic identities (`:214-281`).
  - The `length` rewrite rejects `+` (`:540`, `:553`).
  - `BoundExpression` is sealed (`BoundExpression.java:31`) with no case variant. Switches a new variant joins: `ExpressionBinder:1366-1376`, `GraphPatternBinder:628,639`, `WithProjectionRewriter:95,169`, `QueryBinder:268,414`, `ProjectionBinder:214`, `GroupDependencyAnalyzer:84,137`, `PlanBuilder:209`, `ProjectionPushDownOptimizer:265`, `ExpressionMapper:72-96,198-219`, and the row reference evaluator.
  - Native CASE binding (`bind_case_expression.cpp:210-279`): result type by `tryCombineDataType` over the THENs and ELSE with a last-THEN fallback; missing ELSE a typed null; simple WHEN values cast to the operand type and bound as `EQUALS`, except a null literal, which becomes `IS_NULL(NULL)` (`:257-259`); unique name `_<id>_<raw text>`; all THENs and the ELSE are bound once for the type before the name is allocated, then again.
- **Function registry.**
  - `+ - * / % ^ NEGATE` are not registered. The native name list holds them (`native-function-names-v0.22.1.txt:5-9,165,283`), so a parsed operator would fail as `LBJ-function-unsupported-builtin`. `NUMERICAL` and `INTEGER` type lists in native order exist (`FunctionRegistry.java:101-130`). `FunctionRegistry.VERSION` is `…-change117` (`:48-49`); the 30 binder goldens repeat it.
  - `NullRule` has no OR rule. The `THREE_VALUED_AND` formula is in `KernelEmitter.threeValuedAnd` (`:180-206`); other switches over null rules: `StageIR.java:439`, `ExpressionBinder.java:668,903,1495`, `FunctionRegistry.java:202`.
  - `FunctionValueException` has the kinds `CONVERSION` and `RUNTIME` only. `ErrorBehavior` already has `OVERFLOW` and `RUNTIME`.
  - Native overloads (`vector_arithmetic_functions.cpp:93-263`), messages (`add.cpp`, `subtract.cpp`, `multiply.cpp`, `divide.cpp:65-71`, `modulo.cpp:206-212`, `negate.cpp:314-321`) and null skipping (`binary_function_executor.h:121-146`) are as the scalar-engine delta states. The `+` special-case message comes from `built_in_function_utils.cpp:558-576`, the generic mismatch from `:598-643`.
- **Expression.** `CaseExpressionEvaluator.reject` (`:19-23`) is the placeholder with `LBJ-expression-case-else`; only tests reach it. Evaluators evaluate over the row domain's current selection (`ExpressionEvaluator.evaluate`), children over the parent's whole selection.
- **Codegen.**
  - `StageIR.Op` is `LITERAL, COLUMN, CALL, UNSUPPORTED`; there is no conditional construct.
  - `VectorOps` has `longAt` but no `setLong`, and `StageEmitter` writes every non-BOOL output and scratch value with `setInt` (`:280,:419,:452`). No fusable descriptor returns `INT64` today, so nothing has hit it.
- **Optimizer.** `BooleanFolding` already folds `OR` (`:37-49`). Conjunct splitting is AND-only, as native. `PredicateForms.isColumnPredicate` already recognizes `IS_NULL`, so `x IS NULL` starts producing zone-map hints; `PhysicalMapper.columnPredicate` converts only comparisons, so the filter keeps applying it.
- **Fixtures.** The expression fixture (`tools/generate-expression-fixtures.py`) records values and per-row error messages (the `to-date-error-*` pattern, `:244-245`); its `V` rows lack `INT64` minimum. The binder corpus pins `unsupported-or`, `unsupported-xor`, `unsupported-is-null` (`corpus.yaml:979-990`) and `var-length-length-needs-addition` (`:1385-1388`).

## Goals / Non-Goals

**Goals:**
- `OR`, `IS NULL`, `INT64` `+ - * / %` and unary minus, and `CASE`, parsed, bound and named as native does, on every execution tier.
- Native error text, error order and null skipping for arithmetic.
- `CASE` without batch-dependent errors, fused where its result is fixed-width.

**Non-Goals:** the proposal's list. Also excluded:
- `XOR`, factorial and bitwise operators;
- storage push-down of `IS NULL` (results are already correct through the filter);
- fused `CASE` with a string or nested result;
- benchmark gates.

## Decisions

### D1. Parser

- Binary arithmetic and `^` become `ParsedFunctionExpression` named by the operator symbol, folded left-deep, with native raw names. A unary minus on a non-literal wraps one `NEGATE` per sign; minus signs on number literals keep folding into the literal.
- A new `ParsedCaseExpression` record holds the optional operand, the alternatives (WHEN, THEN pairs), the optional ELSE, the raw name `ctx.getText()` and the span. Its expression type is `CASE_ELSE`.
- `ARITHMETIC_OPERATOR` and `CASE_EXPRESSION` are removed and codes 80 and 87 retired. Factorial keeps `UNARY_OPERATOR`.
- The corpus replaces the three rejections with accepted entries: left-deep `+ -`, mixed precedence, `^`, double negation, a negative literal, searched and simple CASE, CASE without ELSE, and a factorial (rejected).

Alternative: parse arithmetic as operator expressions. Rejected: native parses them as function calls, and the binder resolves them through the function registry.

### D2. Binder: OR, IS NULL, simplification

- `OR` binds like `AND`: implicit cast of each operand to `BOOL`, the `OR` overload, `THREE_VALUED_OR` nullability. `IS NULL` binds like `IS NOT NULL` with the `IS_NULL` overload.
- `simplify` ports native `simplifyExpression` in native order: NOT, AND, OR, CASE, and the arithmetic identities, under native's conditions (non-null Boolean literals; integral zero or one literals; result type equals the survivor's). The survivor takes the original rendering as alias.
- Folding uses `ConstantFolder` with the new implementations. A folding error fails binding with the native message, as native does not catch it.
- Corpus entries pin every simplification and folding error, so the `NOT` part also covers change 117's gap.

### D3. Binder: arithmetic overloads

- Register `+`, `-`, `*`, `/`, `%`, `^` and `NEGATE` with every native overload in native order, from the existing `NUMERICAL` list plus the DECIMAL, LIST, STRING, INTERVAL, DATE and TIMESTAMP overloads. Only the `INT64` overloads of `+ - * / % NEGATE` carry implementations (`ADD`, `SUBTRACT`, `MULTIPLY`, `DIVIDE`, `MODULO`, `NEGATE` in free `ScalarImplementation` codes). The rest are `UNIMPLEMENTED`.
- Arithmetic resolves through the existing cast-cost matching. An `UNIMPLEMENTED` match fails after children bind with the stable unsupported diagnostic of its category: operands of a non-query type with `LBJ-binder-unsupported-types`, a needed implicit cast with `LBJ-binder-unsupported-casts`, and the remaining overloads (string and list concatenation, `DATE ± INT64`, `DATE − DATE`) with `LBJ-function-unsupported-builtin` naming the overload.
- Port native's `+` special case: when the `(STRING, STRING)` candidate wins for inputs that are not both `STRING`, fail with native's "Cannot match a built-in function" message.
- `FunctionRegistry.VERSION` becomes `…-change119`, and the 30 binder goldens follow.
- The `length` rewrite builds native's `+` chain with the `INT64` overload.

### D4. Binder: CASE

- A new sealed `BoundExpression.CaseExpression` record holds the alternatives (condition, result), the ELSE, the result type, nullability, unique name and raw name. Its children are, in order, each condition and result, then the ELSE.
- Binding follows native order exactly, including the double binding of the THENs and ELSE that consumes unique-name IDs before the case's own name. The result type uses a port of `tryCombineDataType` with the last-THEN fallback, and casts go through `implicitCast`, so native errors and unsupported casts come out unchanged.
- A simple CASE builds `EQUALS(operand, value)` through the comparison binder. A null-literal WHEN value fails with `LBJ-binder-unsupported-expressions` after its children bind (P2).
- Every exhaustive switch listed in Context gains the variant; planner and optimizer passes treat it as an expression with children, like a function.

### D5. Kernels and definitions

- `OR(BOOL, BOOL)`: `BooleanDefinitions.or`, a new `THREE_VALUED_OR` null rule whose emitter validity is `(v0 && p0) || (v1 && p1) || (v0 && v1)`, with its value from the unguarded definition. Every switch over `NullRule` gains it.
- `IS_NULL(ANY)`: `NEVER_NULL_INPUT_SENSITIVE`, like `IS_NOT_NULL`.
- Arithmetic: `ArithmeticDefinitions` with `add`, `subtract`, `multiply`, `divide`, `modulo` over `(long, long, ErrorSink)` and `negate(long, ErrorSink)`. Each body is plain checked arithmetic: sign tests for `+ -`, `Math.multiplyHigh` for `*`, and a substituted divisor of 1 when the divisor is zero or the operation is `Long.MIN_VALUE` over `-1`, so the single `return` never traps. All use the `PROPAGATE` null rule, so null rows never reach the body.
- Companions return `FunctionValueException`. It gains an `OVERFLOW("Overflow exception: ")` kind. `divideFailure` and `moduloFailure` choose the zero-divisor runtime message or the overflow message from their operands.
- Descriptors: `OVERFLOW` error behavior for `+ - * NEGATE`, `RUNTIME` for `/ %`; all fusable; native source locations as in Context.
- The row reference evaluator calls the same definitions.

### D6. CASE evaluator

- `CaseExpressionEvaluator` becomes a real evaluator. Per batch it keeps a reusable "remaining" selection and one reusable selection per alternative over the result row domain. For each alternative in order, it narrows the row domain's selection to the remaining rows, selects the WHEN into the alternative's selection, narrows to those rows, evaluates the THEN and copies its values into the result at those rows, then removes them from the remaining rows. The ELSE runs over what remains; a missing ELSE writes null. The original selection is restored on every path, including failures.
- A flat WHEN result selects all remaining rows or none. The result is flat only when every input is flat.
- Copying uses the per-type value operations of change 106, so every supported result type is copied without conversion and without a new per-type loop.
- The row reference evaluator evaluates the alternatives per row in order and reports, per row, the failing node in CASE order, so the existing differential harness compares first errors unchanged.

Alternative: pass a selection argument through `ExpressionEvaluator.evaluate`. Rejected for now: every evaluator would change, while narrowing and restoring the worker-local row domain keeps the change local. The narrowing is never visible outside the evaluator call.

### D7. Codegen

- `VectorOps.setLong` and a `VectorOps.VERSION` bump. `StageEmitter` writes each output and scratch value at its physical width.
- `StageIR` gains a `CASE` op whose operands are the node ranges of each WHEN, THEN and the ELSE. Validation checks that branch ranges are disjoint and in CASE order, and that the result type is fixed-width (`BOOL`, `INT64`, `INT32`/`DATE`, `INTERNAL_ID`); otherwise the node is `UNSUPPORTED` with the reason "CASE result is not fixed-width".
- Emission:
  - **branch-free** when every node in the CASE ranges is infallible: all branch nodes are computed unguarded in the row loop, then a chain of conditional expressions selects value and validity;
  - **guarded** otherwise: an `if`/`else if`/`else` chain in the row loop computes each branch's nodes only inside its block. The existing failure handler records the failing node and row, and skips the rest of that row.
- Node numbering follows CASE order, so the deferred first-error protocol reports the lowest failing node in CASE order at its lowest row, which is the scalar order of D6.
- The generated-stage coverage test gains one-node regions for every new overload and a fixed-width CASE.

### D8. Fixtures and captures

- **Parser corpus.** D1's entries, regenerated with the parser fixture generator.
- **Binder corpus.** Entries for: OR, IS NULL, the three-valued simplifications, folding errors, every arithmetic operator over INT64, the unimplemented overloads (expected unsupported), the two mismatch messages, CASE result types (including both asymmetric cases), simple CASE, CASE without ELSE, nested CASE, unique names after a CASE, `length` over mixed paths, and the null WHEN value (expected unsupported). Regenerated with `tools/generate-binder-fixtures.py` (released `liblbug`).
- **Expression fixture.** A new table of `INT64` pairs covering minimum, maximum, 0, ±1, ±2, ±7 and null. Every pair and operator is captured as a value or an error message in the `to-date-error` style, plus a first-error query over several failing rows. OR truth table rows and IS NULL rows go over the existing `V.b` and `V.i`. CASE queries are captured only where native's result does not depend on batch makeup.
- **Provenance.** `fixtures/native-v49/provenance/case-native-facts.md` records both native CASE behaviors (batch-dependent branch errors and the null WHEN value), with the commands, the released asset and the captured output.

## Plan findings for the maintainer gate

Maintainer gate of 2026-11-09: P2–P5 approved as planned (P2 rejects the null WHEN value).

- **P1. CASE branch errors.** Decided 2026-11-09 (see Context). The divergence is a requirement in the scalar-engine delta. Native also evaluates every WHEN over the whole batch; Ladybug4j evaluates WHEN k only over rows no earlier WHEN matched. This is part of the same divergence.
- **P2. Simple CASE with a null WHEN value.** Native matches every row (reproduced: `CASE x WHEN NULL THEN 'matched WHEN NULL' ELSE 'else' END` returns the WHEN branch for `x` = 1 and 2). The plan rejects it with `LBJ-binder-unsupported-expressions`, so no result differs from native silently. The alternative is the standard semantics, where the WHEN never matches and the ELSE applies; this changes the column name too, because native renders `IS_NULL(NULL)`.
- **P3. Overload scope.** Only `INT64` is executable. `DATE ± INT64` and string and list concatenation have no owning change in the order table. Native's `DATE + INT64` also narrows the integer to 32 bits without a check (`date_t.cpp:110-115`), which a future owner must decide on.
- **P4. Simplification includes NOT.** Porting native `simplifyExpression` also adds `NOT TRUE`, `NOT FALSE` and `NOT NOT x`, which change 117 missed. Column names of such unaliased projections change to native's.
- **P5. INT128 literal text.** The binder main spec lists INT128 literals as unsupported (`query-binding/spec.md:398`), while the code binds them as result-only `INT128` (`ExpressionBinder.java:1205`). This change does not touch that; change 123 owns INT128.

## Risks / Trade-offs

- [Narrowing the row domain's selection during CASE could leak a narrowed selection to a sibling] → restore in a `finally` path; tests run CASE beside other projections and filters on the same chunk, and after an evaluation error, and check the selection afterwards.
- [Native type combination for CASE has asymmetric fallbacks] → port `tryCombineDataType` literally, and pin every case in the binder corpus rather than reasoning about it.
- [Double binding of THENs changes unique-name counters] → the corpus compares unique names through column names after a CASE.
- [`setInt` truncation might hide elsewhere] → the INT64 projection scenario runs near the 64-bit limits in eager and adaptive modes.
- [Guarded fused CASE adds branches that may slow dense loops] → branch-free form for infallible branches; measuring is change 127's job.
- [Simplification changes column names of existing queries] → every binding golden and corpus entry is rerun; differences must equal native's captures.
- [`IS NULL` now produces zone-map hints that the mapper ignores] → the filter keeps applying it; a test checks results with and without the hint.

## Implementation notes

- **I1. Native citations.** The CASE binder lines cited in Context are off at the tag: `bindCaseExpression` is `bind_case_expression.cpp:23-87` and the null-WHEN rewrite is `:70-72`. The provenance file cites the corrected lines.
- **I2. Identity names.** Native names a simplified arithmetic identity by the bound rendering (`a.ID + 0` returns the column `+(a.ID,0)`), which is the "original rendering" of the binder delta; the parser and binder corpora pin it.
- **I3. Fused CASE types.** Generated stages have no `INTERNAL_ID` result type, so a fused CASE covers `BOOL`, `INT32`/`DATE` and `INT64`. An `INTERNAL_ID` CASE runs on the scalar evaluators with the reason "CASE result is an internal ID, which generated stages do not write"; a `STRING` or nested CASE with "CASE result is not fixed-width". The query-specific-simd delta states both limits.
- **I4. Flat fallible branches.** A flat node runs once per batch, outside the rows of its branch, so a CASE whose branch holds a fallible flat node stays scalar ("CASE branch can fail outside the rows it produces"). Calls are not merged across a CASE boundary in the stage IR, so guarded nodes are never read outside their block.
- **I5. Scalar CASE evaluator.** Branches run over the domain chunk's selection narrowed to the evaluator's own reusable `INDEXED` selections (new `SelectionVector.beginOwnedIndexed`/`publishOwnedIndexed`), restored on every path. Each row records its branch; the result is then written once in row order through `ValueWriter`, because UTF-8 and nested outputs need ascending writes. `ValueWriter` gained one string source slot per branch. An `INTERNAL_ID` CASE result uses the nullable internal-ID layout.
- **I6. Placeholder removal.** With CASE implemented no evaluator family is a placeholder: `ExpressionDescription.Unsupported` is replaced by `ExpressionDescription.Case`, `LBJ-expression-case-else` is retired and the implemented entry is `LBJ-expression-case`. `ParsedCaseExpression` has the entry `LBJ-parser-parsed-case-expression`.
- **I7. Fixture tooling.** The binder fixture generator gained the `overflow-error` intent for native `Overflow exception: ` messages. The benchmark schema has no `INT32` column (`Comment.length` is `INT64`), so the corpus covers the other unimplemented overload categories through `INT128`, list and string concatenation, the date overloads and `^`.
- **I8. Execution messages.** Like date conversion errors, an arithmetic error at execution surfaces in `QueryExecutionException` with the evaluation message without the native prefix; folding errors at bind time carry the prefix, as the binder corpus pins.
- **I9. Tier coverage.** The scalar differential runs the scalar evaluators and eager generated filters and projections (now including `INT64` projections and CASE) against the row reference evaluator; the end-to-end query test runs interpreted, eager and adaptive execution with 1 and 3 workers.
- **I10. Verification fixes (2026-11-10).**
  - A factorial's unsupported span is native's factorial expression, the operand and `!`: `a.ID!` in `-a.ID!`, and `-5!` for a folded literal.
  - A string CASE copies each row from its branch's source slot. The slot is an `int`, so a CASE has no alternative limit, as in native.
  - A simple CASE binds each alternative in native order: WHEN, its cast and `EQUALS`, then the THEN.
  - The deltas now state what the tests check:
    - the parser corpus checks that the accepted shapes parse, while the transformation scenarios pin their trees;
    - the seeded differential covers the two per-batch paths of adaptive execution, while end-to-end queries cover all three modes;
    - a query execution error drops the native prefix, as I8 records.
