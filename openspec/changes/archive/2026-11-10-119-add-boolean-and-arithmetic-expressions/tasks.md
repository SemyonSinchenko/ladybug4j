# Tasks

## 1. Parser

- [x] 1.1 Implement D1: arithmetic and `^` as `ParsedFunctionExpression`, `NEGATE` for unary minus on non-literals, and a new `ParsedCaseExpression`. Remove `UnsupportedSyntax.ARITHMETIC_OPERATOR` and `CASE_EXPRESSION`, retiring codes 80 and 87, and keep `UNARY_OPERATOR` for factorial. Extend the parsed-expression switches (binder, test `AstRenderer`). Update `ParserContractsTest` and `UnsupportedSyntaxTest`, replace the three corpus rejections with D1's entries, and regenerate `expected.json` with the parser fixture generator. Verify the parser-delta scenarios with `./gradlew :parser:test`.

## 2. Kernels

- [x] 2.1 Add `OR` and `IS_NULL` (D5): `BooleanDefinitions.or`, the `THREE_VALUED_OR` null rule in `NullRule`, `KernelEmitter` and every switch over null rules, an `IS_NULL` definition, `ScalarImplementation` entries, registry descriptors and `KernelDescriptors` entries. Test "OR truth table", "OR evaluates both operands", "IS NULL", "Three-valued OR in both outputs" and the kernel-emitter generated-source checks.
- [x] 2.2 Add `FunctionValueException.Kind.OVERFLOW` and `ArithmeticDefinitions` with the companions (D5). Add the `ScalarImplementation`, descriptor and `KernelDescriptors` entries for the `INT64` overloads. Add allocation-budget cases for `OR`, `IS_NULL` and every arithmetic kernel to `ExpressionAllocationBudgetTest`. Test "Definition shape", "Companion chooses the message", "Truncation and sign", "Overflow", "Messages", "Division overflow message", "Null arithmetic operand" and "Propagating rule skips a failing body" through the build-time kernels.

## 3. Binder

- [x] 3.1 Implement D2: `OR` and `IS NULL` binding, removing both from the unsupported operators, and native `simplifyExpression` for NOT, AND, OR and the arithmetic identities (CASE simplification follows in 3.3). Extend `ConstantFolder` and make folding errors fail binding with the native message. Test "OR over comparisons", "OR over a non-Boolean operand", "IS NULL column name", "OR and NOT simplification", "Simplified operand is not evaluated", "Arithmetic identity" and "Folding error" over in-memory catalogs. Update `BinderScenarioTest` and `ListBindingTest`, which used `OR` and `IS NULL` as unsupported examples.
- [x] 3.2 Implement D3: register every native overload of `+ - * / % ^ NEGATE` in native order, the unimplemented-overload diagnostics, the `+` special-case message, and the `length` addition rewrite. Bump `FunctionRegistry.VERSION` and regenerate the 30 binding goldens, checking that only the version line changes. Test "INT64 arithmetic", "Unimplemented overloads", "Mismatch messages", "Length that needs addition" and "Arithmetic lambda body", and run the registry fingerprint test.
- [x] 3.3 Implement D4: `BoundExpression.CaseExpression`, native binding order, result-type combination, simple-form `EQUALS`, the null-WHEN rejection, CASE simplification and nullability. Extend every switch listed in the design's Context. Test "Result type with a null branch", "Asymmetric result types", "Simple form", "Unique names", "Null WHEN value", "Searched null WHEN is not rejected" and "Null tests and CASE".
- [x] 3.4 Extend the binder corpus with D8's entries and regenerate it with `python3 tools/generate-binder-fixtures.py` (released `liblbug`). Replace `unsupported-or`, `unsupported-is-null` and `var-length-length-needs-addition` with accepted entries, and keep `unsupported-xor`. Verify with `BinderOracleCorpusTest` that every message, span, column name and type matches. If native differs from the binder delta, record an I-note and stop for the maintainer before continuing.

## 4. Scalar evaluation and mapping

- [x] 4.1 Map `OR`, `IS_NULL` and the arithmetic overloads in `ExpressionMapper`, and add them to the row reference evaluator. Extend `tools/generate-expression-fixtures.py` with D8's pair table, per-pair value or error captures, OR and IS NULL queries, and a first-error query. Record the asset, SHA-256 and capture hashes in the expression fixture manifest. Verify "Native fixture equivalence", "Native values" and "Same native results" with the generator's `--check`.
- [x] 4.2 Implement D6's `CaseExpressionEvaluator` and map `CaseExpression` to it. Remove the case placeholder path and the `LBJ-expression-case-else` diagnostic, updating `EvaluatorLifecycleTest`, `ExpressionDescriptionTest`, `OwnershipMetadataTest`, `ProposalPlaceholderAuditTest` and the Python diagnostic map. Add CASE to the row reference evaluator. Test "First match wins", "Guarded division", "Missing ELSE", "CASE as a filter", "Earlier branch wins over earlier row", "Unselected branch rows", "Flat condition with unflat branches", "Result types", "CASE allocation budget" and "Placeholder family fails before allocation". Include a CASE next to another projection on the same chunk, and a CASE after an evaluation error, and check the restored selection.

## 5. Generated stages

- [x] 5.1 Add `VectorOps.setLong`, bump `VectorOps.VERSION`, and make `StageEmitter` write each value at its physical width (D7). Test "Projected INT64 arithmetic" and "Arithmetic inside a filter" in eager and adaptive modes, and "Both outputs agree on failures".
- [x] 5.2 Add the `CASE` stage-IR op, its validation and capability classification, and branch-free and guarded emission with CASE-order node numbering (D7). Test "Branch-free select", "Guarded fallible branch", "Fused CASE error order", "String result falls back", "Coverage" and "Three-valued OR". Extend `KernelCoverageTest` with the new overloads.
- [x] 5.3 Run the tier differential "Tier differential" and "NOT on every tier"-style coverage for `OR`, `IS NULL`, arithmetic and `CASE`: interpreted, eager and adaptive; all, indexed and bitmask selections; flat, unflat and sliced inputs; seeded nulls, overflow edges and zero divisors; compared with the row reference evaluator.

## 6. End to end, support claims and integration

- [x] 6.1 Run end-to-end queries over in-memory sources with 1 and 3 workers: `OR` and `IS NULL` filters (with and without the zone-map hint), arithmetic projections and filters, an overflow error with counters back at baseline, guarded-division `CASE`, nested `CASE`, `CASE` over an aggregate, and `CASE` in `WITH`. Write `fixtures/native-v49/provenance/case-native-facts.md` (D8) and verify it with `tools/verify-provenance.py`.
- [x] 6.2 Update the support scopes listed in the proposal's support-matrix delta and `docs/not-for-humans/architecture-map.md` (as `ArchitectureMapTest` requires). Regenerate with `make support-matrix build-manifest JDK_HOME=/usr/lib/jvm/temurin-25-jdk-amd64` and verify the generated-file tests. Run focused module tests, then `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, `git diff --check` and `openspec validate 119-add-boolean-and-arithmetic-expressions --strict`. Record implementation decisions as I-numbered notes in design.md. Leave README, docs and git state untouched.

## Workflow follow-up

- Maintainer gate on plan findings P1–P5: approved 2026-11-09.
- Archive with `/openspec-archive-change` after verification; the host commits.
