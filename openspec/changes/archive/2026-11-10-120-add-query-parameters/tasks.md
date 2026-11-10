# Tasks

## 1. Parser

- [x] 1.1 Implement D1: `ParsedParameterExpression`, the parsed statement's parameter-name list in source order, removal of `UnsupportedSyntax.PARAMETER` (code 89 retired), and the parsed-expression switches (binder, test `AstRenderer`). Update `ParserContractsTest`, `UnsupportedSyntaxTest`, `SubqueryTransformTest` and `NativeEnumCodesTest`. Replace the corpus parameter entries with D1's accepted entries and the `MATCH (n $p)` syntax error, and regenerate `expected.json` with the parser fixture generator. Verify the parser-delta scenarios with `timeout 600s ./gradlew :parser:test --no-daemon`.

## 2. Fixture tooling

- [x] 2.1 Add the bind signatures to `tools/lbug_capi.py` and the per-entry `parameters` map to `tools/generate-binder-fixtures.py` (D10). Check them by capturing one parameter entry with the released `liblbug` and confirming the generator's `--check` mode accepts the unchanged corpus.

## 3. Binder

- [x] 3.1 Implement D2: `ParameterValues`, the missing-parameter check before binding, `BoundExpression.ParameterExpression` in every exhaustive switch, in-place retyping of an `ANY` parameter, the parameter signature, and non-constant treatment in `isConstant`, `simplify`, `ConstantFolder` and `BooleanFolding`. Test "Typed parameter in a comparison", "Column name and type", "Untyped null takes its type from context", "Parameter inside a subquery", "No folding over a parameter", "No simplification over a parameter", "Binding is value independent", "Missing parameter", "Several missing parameters", "Unused value" and "Query parameter in a lambda body" over in-memory catalogs.
- [x] 3.2 Implement parameter SKIP/LIMIT in `ProjectionBinder` with native checks and the value-dependent mark. Test "Parameter limit" and "Invalid parameter limit".
- [x] 3.3 Extend the binder corpus with D10's entries, regenerate it with `python3 tools/generate-binder-fixtures.py` (released `liblbug`), and make `BinderOracleCorpusTest` bind entries with their values. Verify "Native parameter captures" and "Ill-typed parameter". If native differs from the binder delta, record an I-note and stop for the maintainer before continuing.

## 4. Planning and scalar execution

- [x] 4.1 Implement D3: the literal-or-parameter lookup key in `PhysicalAlternative` and `PredicateForms`, and the physical primary-key lookup reading its key per execution. Keep `columnPredicate` literal-only. Test "Primary-key lookup candidate", "Parameter lookup candidate" and "Untyped null parameter lookup", and a planner test that plans built for two values of one type are equal.
- [x] 4.2 Implement D4: `ExecutionParameters` in the execution context, `ExpressionDescription.Parameter`, its literal-family evaluator, and parameters in the row reference evaluator. Update `ExpressionDescriptionTest`, `EvaluatorLifecycleTest` and `OwnershipMetadataTest`. Add a warm parameterized execution to the per-execution allocation-budget test, and run the scalar differential with parameters in filters, projections, CASE and lambdas.

## 5. Generated stages

- [x] 5.1 Implement D5: the `PARAMETER` stage-IR op, its canonical form and validation, per-execution instances for regions with parameter slots, and `UNSUPPORTED` for `ANY`. Test "Values share a class across executions", "Hostile string parameter" and "Parameter type is part of the key" in eager and adaptive modes, and extend `KernelCoverageTest` and the tier differential with parameter operands.

## 6. Client surfaces

- [x] 6.1 Implement D6: `QueryParameters`, the `Connection` overloads, deferred and planned forms in `PreparedStatement`, signature reuse, and value-dependent re-planning. Test "One statement, many values", "Prepare-time values are defaults", "Prepare without values", "Type change plans again", "Type change that cannot bind", "Parameter limit plans per execution" and "Reuse does no planning" (count binder and planner calls), plus concurrent executions with two signatures on two connections.
- [x] 6.2 Implement D7: parameter-set entries in the session table, the setters, `closeParameters`, and `prepare(String, long)` consuming the set. Mark `CLIENT_PARAMETERS` implemented and add the `ClientParameterTypes` placeholder entry. Update `ClientSessionTest` and test "Prepare with a parameter set", "Failed prepare consumes the set", "Zero means no parameters", "Invalid setter arguments", "Wrong handle kind" and "Close an unused set", and that session close drops open sets.
- [x] 6.3 Implement D8 in `connection.py`, `_bridge.py` and the `errors.py` code map. Replace `test_parameters_are_unsupported_and_nothing_is_prepared` and test "Parameters", "Supported values round-trip", "Boolean is not an integer", "Integer out of range", "Unsupported value type", "Non-string key" and "One parameter set per execute" with the Python test target.
- [x] 6.4 Implement D9 in `QueryFile`, `WorkerSpec`, `BenchmarkWorker`, `LoadWorker`, `BenchmarkRunner` and `RunnerOptions`. Update `BenchmarkRunnerTest` and `RunnerArgumentsTest`, and test "Typed parameter values", "Parameterized query" and "Unmappable parameter value" with a small in-process run.

## 7. End to end, support claims and integration

- [x] 7.1 Run end-to-end queries over in-memory sources with 1 and 3 workers in interpreted, eager and adaptive modes: a parameter primary-key lookup, a parameter filter over a scan, a parameter in an aggregate's filter, in `WITH`, in EXISTS and COUNT subqueries, a parameter `LIMIT`, and a cancelled parameterized execution with counters back at baseline.
- [x] 7.2 Update the support scopes (`ClientParameters`, `ClientParameterTypes`, `ClientSession`, `python/Embedding`, the binder scope) and `docs/not-for-humans/architecture-map.md` as `ArchitectureMapTest` requires. Regenerate with `make support-matrix build-manifest JDK_HOME=/usr/lib/jvm/temurin-25-jdk-amd64` and verify the generated-file tests. Run focused module tests, then `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, `git diff --check` and `openspec validate 120-add-query-parameters --strict`. Record implementation decisions as I-numbered notes in design.md. Leave README, docs and git state untouched.

## Workflow follow-up

- Maintainer gate on plan findings P1–P7 before implementation starts.
- Archive with `/openspec-archive-change` after verification; the host commits.
