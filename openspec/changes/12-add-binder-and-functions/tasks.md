# Tasks

## 1. Native facts and oracle corpus

- [x] 1.1 Re-confirm every native fact in design Context against `git -C ladybug show v0.21.1:<path>` (binder, function matching, folding in `expression_binder.cpp`, date parsing, message templates) and record corrections in design.md before coding; verify by listing each cited path and tag line in `fixtures/native-v47/binder/binder-fixture-manifest.json` `nativeFacts`.
- [x] 1.2 Add `tools/extract-native-function-names.py` producing `native-function-names-v0.21.1.txt` (upper-cased names and aliases from the tag's function collection, provenance header) with `--check` (design D4); verify `--check` passes and fails on an edited list.
- [x] 1.3 Add `fixtures/native-v47/binder/corpus.yaml` with entries for all 30 benchmark queries, each supported function/operator and overload edge, null literals, Unicode string constants, valid/invalid/edge `DATE` strings, aggregate aliases and implicit grouping, `ORDER BY` scope cases, `SKIP`/`LIMIT` values, label/type/variable/property/function errors, label-on-reuse orders, aggregate in `WHERE`, nested aggregates, and one natively bound entry per planned unsupported feature; verify each entry has an id and intent.
- [x] 1.4 Add `tools/generate-binder-fixtures.py` (design D10): shared `liblbug` loading and asset/SHA-256/version checks, throwaway schema-only database from `schema.cypher`, prepare-then-execute per entry in a child process with `timeout=`, exact outcome/message/columns/type IDs into `expected.json` plus manifest hashes, refusal on intent disagreement, and `--check` wired into `check`; verify `--check` passes and a hand-edited expectation fails `./gradlew check`.

## 2. Logical types

- [x] 2.1 Add `common.types.LogicalTypeId`, `PhysicalTypeId`, and `LogicalType` with native codes and `fromSerialized` mapping from `SerializedLogicalType` (design D1), plus support entries; verify a table-driven test of codes against the tag headers and rejection of unknown/nested identities.

## 3. Function registry and scalar semantics

- [x] 3.1 Replace the `FunctionDescriptor` marker with the descriptor/overload records and metadata enums (`NullRule`, `Determinism`, `SideEffect`, `ErrorBehavior`, `ScalarImplementation`, `VectorCapability`, ABI version) with stable codes (design D2); verify immutability and stable-code uniqueness tests.
- [x] 3.2 Add `FunctionRegistry.builtIn()` registering comparisons per benchmark type, `AND`, `CONTAINS`, `IS_NOT_NULL`, `DATE`/`TO_DATE`, `COUNT` (types × DISTINCT), and `COUNT_STAR`, with `version()`, native-name awareness, and the table-function placeholder; verify lookup, case-insensitivity, metadata, and placeholder tests.
- [x] 3.3 Add per-value scalar implementations in `function.scalar` (comparisons over `INT64`/`DATE`/`BOOLEAN`/byte strings, three-valued `AND`, `CONTAINS` via `StringKernels`, `IS_NOT_NULL`) without boxing; verify exhaustive true/false/null truth tables and string comparisons against the stage-08 string fixtures.
- [x] 3.4 Port `DateParser` from the tag's date parsing with native conversion messages; verify every oracle `DATE` corpus entry (valid day counts and invalid messages) plus boundary dates.
- [x] 3.5 Port `FunctionMatcher`: cast-cost rows for registered types and `ANY`, best-match tie-break, aggregate exact/DISTINCT matching, and the native mismatch message format; verify the corpus function-mismatch entries' messages.
- [x] 3.6 Update `FunctionContracts`, package Javadoc, and `docs/architecture-map.md` for the new function contracts; verify `ProposalPlaceholderAuditTest` and `OwnershipMetadataTest` pass.

## 4. Catalog snapshot identity

- [x] 4.1 Add `catalog.CatalogSnapshot`/`CatalogVersion` and a `storage.CatalogReader` method returning a snapshot hashed over the consumed catalog bytes (design D9); verify equal versions for repeated reads of `bench-schema-only-db` and different versions for `bench-db` vs `bench-index-db`.

## 5. Bound model and pattern binding

- [x] 5.1 Add `:binder` Gradle dependencies on `:parser`, `:catalog`, `:function`; replace the `BoundExpression`, `BoundStatement`, and `QueryGraph` markers with the sealed records of design D3 (`BoundValue`, query graph collection, match clause, projection body, normalized query parts, statement result); verify structural equality by unique name and the `:main` dependency architecture tests.
- [x] 5.2 Add `Binder`, `BinderScope`, `BinderException` (message + span), and unsupported entries in `BinderContracts` (design D5, D8); verify unknown-variable and case-insensitive scope tests against the corpus messages.
- [x] 5.3 Implement `GraphPatternBinder` node binding: label resolution (none/one/many, sorted by table ID), shared variables with native label-on-reuse rules, anonymous unique names, internal-ID properties, and freeze-after-pattern (design D3); verify label error, reuse, and anonymous-node corpus entries.
- [x] 5.4 Implement relationship binding: types to rel-group identities, direction normalization, reused-relationship rejection, undirected storage rule, self-loop rewrite; verify direction and error corpus entries.
- [x] 5.5 Implement query-graph merging into a native-ordered collection; verify connected/disconnected cases for benchmark queries 1, 7, 22, and 30.
- [x] 5.6 Implement property binding with catalog spelling, per-table property IDs, and the native missing-property message, and inline maps rewritten into `EQUALS` conjoined with `WHERE` in native order (`MatchBinder`); verify benchmark queries 3, 7, and 14 and property error entries.

## 6. Expression binding

- [x] 6.1 Implement literal binding into typed constants with pooled `Utf8Constant`s and native literal unique names; reject `DOUBLE`/`INT128`/`UINT128` as unsupported; verify Unicode constant, shared-constant, and null literal tests.
- [x] 6.2 Implement comparison binding (`tryCombineDataType`, force casts, folding of string-to-`DATE`) and unsupported rejection of cast paths without implementations (design D6); verify comparison corpus entries including type-mismatch messages and `TIMESTAMP` rejection.
- [x] 6.3 Implement `AND`, `IS NOT NULL`, `CONTAINS`, `DATE(...)`, and generic function binding through `FunctionMatcher`, constant folding per the tag condition, unknown vs natively known function handling (design D4), and unsupported-operator rejection for `OR`/`XOR`/`NOT`/`IS NULL`/`STARTS WITH`/`ENDS WITH`; verify the corresponding corpus entries and that folded constants keep native renderings.
- [x] 6.4 Compute nullability and expose overload determinism/side-effect metadata on function expressions; verify a nullability table test over benchmark expressions.

## 7. Projection and statement result

- [x] 7.1 Implement `ProjectionBinder`: aggregate collection, implicit grouping keys with internal-ID extension, `COUNT` node/rel rewrite, nested-aggregate and aggregate-outside-projection errors (design D7); verify benchmark queries 11, 17, 19, 21 and error corpus entries.
- [x] 7.2 Implement `DISTINCT`, `ORDER BY` scoping (alias, raw text, reset under aggregation/`DISTINCT`), and literal `SKIP`/`LIMIT` evaluation with native messages; verify queries 5, 11, 17 and scope/limit corpus entries.
- [x] 7.3 Build `BoundStatementResult` with native column names, types, and nullability, and `BindingDependencies` with `requireCompatible` and `StaleBindingException` (design D9); verify column tests for queries 1, 22 and `COUNT_STAR()`, and stale-snapshot/registry tests.

## 8. Acceptance and documentation

- [x] 8.1 Add the oracle corpus test: every `bound` entry matches columns and type IDs, every error entry matches message and span, every `unsupported` entry yields its feature, plus the coverage check (design D10); verify it passes and fails on a perturbed expectation.
- [x] 8.2 Add the test-only bound-statement renderer and `qNN.bound` goldens for all 30 queries with `-Dladybug4j.updateGoldens=true` regeneration, reviewed against the tag's unique-name allocation order; verify the golden test fails on a perturbed golden.
- [x] 8.3 Add the structural audit (no parser AST type or executable `String` reachable) and determinism tests (repeated and concurrent binds on a bounded executor with timed joins) over all 30 queries; verify under the Gradle test timeout.
- [x] 8.4 Document the binder API, bound model, types/nullability, function registry metadata, error behavior (including bind-time phase differences), and unsupported features in `docs/binder.md`, and update `BinderContracts`, package Javadoc, and `docs/architecture-map.md`; verify a doc-example test binds or fails each example as stated.

## 9. Delivery gates

- [x] 9.1 Regenerate `support-matrix.json` and `build-manifest.json`, confirming binder/function entries claim only the benchmark subset and no new compatibility level; verify `checkBuildManifest` passes.
- [x] 9.2 Run `timeout 300s ./gradlew :function:test :binder:test :catalog:test :storage:test --no-daemon` and the `:main` architecture tests, then `timeout 300s ./gradlew checkFormat --no-daemon`, `timeout 300s ./gradlew check --no-daemon`, and `git diff --check`; verify all pass.
- [ ] 9.3 Verify the stage is a complete deliverable: `git status --porcelain` shows no untracked stage implementation, fixture, spec, or manifest file; report files changed, tests run, and tests intentionally not run.

## Workflow follow-up

- Archive the change after the project's review requirements are satisfied.
- Verify the archived result and the synced `openspec/specs/binder/query-binding/spec.md`.
