# Tasks

## 1. Native facts and fixtures

- [x] 1.1 Re-read every native fact in design Context at `v0.21.1` with `git show v0.21.1:`. That covers the evaluator families and `resolveResultStateFromChildren`, eager child evaluation, `updateSelectedPos`, the AND truth table, comparison null and select rules, string and internal-ID order, `IS NOT NULL`, the date conversion message, count and count-star, and the hash and combine functions. Record each one with path, line, and text in `fixtures/native-v47/expression/expression-fixture-manifest.json` `nativeFacts`, and record any correction in design.md. Verify that `python3 tools/generate-expression-fixtures.py --check` re-validates every cited line against the tag.
- [x] 1.2 Write `tools/generate-expression-fixtures.py` (design D10). It uses the released `liblbug` `v0.21.1` through `ctypes`, gives every subprocess and oracle call a timeout, and records results and exact error messages for the fixed query list, plus the asset URL and SHA-256. Record the fixed-width and internal-ID hash expectations as `derivedFromSource` with citations. Verify that `--check` regenerates equal results and that `--check-offline` passes without the checkout or the oracle.

## 2. Function-module primitives

- [x] 2.1 Add `DateParser.parse(MemorySegment, long offset, int length)`, which shares the parse core with the `byte[]` overload and builds the message only on failure. Verify with unit tests: identical results and messages to the `byte[]` overload over valid, invalid, empty, and boundary dates at interior and unaligned offsets, and an allocation-budget test showing zero bytes on the success path.
- [x] 2.2 Add `KernelDescriptor` and its fixed `KernelDescriptors` table (design D7). Verify with tests that every implemented overload has exactly one descriptor whose null rule, error behavior, and side effect match it, and that a golden pins every `(implementation, types) → kernelVersion`.
- [x] 2.3 Add `function.hash.VectorHashFunctions` (`computeHash`, `combineHash`) for `BOOL`, `INT64`, `DATE`, `STRING`, and `INTERNAL_ID`, specialized per selection form, with null keys hashing to `NULL_HASH`. Verify against the manifest's hash values and the stage-08 string hash fixtures across all selection forms, slices, and null patterns, and with an allocation-budget test.
- [x] 2.4 Add `function.hash.VectorKeyEquality.equalsAt` with explicit `nullsEqual`. Verify the spec's equality-with-nulls table per type, and with an allocation-budget test.
- [x] 2.5 Add `function.aggregate.CountInputs` (`countStar`, `countValid`) with a per-batch overflow check. Verify null and multiplicity, a factorized multiplicity, an all-valid fast path, every selection form, and an overflow test.
- [x] 2.6 Add the new `FunctionContracts` entries. Verify that `FunctionContractsTest` coverage passes.

## 3. Expression descriptions and evaluators

- [x] 3.1 Add the `:function` Gradle dependency to `:expression`, plus `DataPos`, `SourceRef`, `EvaluatorFamily`, the sealed `ExpressionDescription` records, and `ExpressionEvaluationException` (design D2, D6). Verify that `checkDependencyEdges` and `DependencyScannerTest` pass with the edge table unchanged, and that description equality and hash-code caching work in unit tests.
- [x] 3.2 Implement `ExpressionEvaluator` with the literal, reference, and function evaluators and `ExpressionEvaluators.create` (design D3). The function evaluator resolves its result state from its children, allocates its result once, rejects two unflat domains, cleans up on creation failure, and closes idempotently. Verify with tests for state sharing, the all-flat result, rejection of two unflat domains, placeholder families failing with no governor reservation, and leak-free close after success, failure, and no evaluation.
- [x] 3.3 Implement `ComparisonKernels` for the six operators over `BOOL`, `INT64`, `DATE`, `STRING`, and `INTERNAL_ID`, specialized per selection form, flat/unflat combination, and all-valid case (design D5). Verify against the native fixture results, the string prefix and high-byte order, internal-ID order, a flat null, and that unselected garbage offsets are never read.
- [x] 3.4 Implement `BooleanAlgebra` and the `AND` kernel with eager child evaluation. Verify the nine-combination truth table, word-at-a-time versus per-position equality, and that a right-side error surfaces when the left side is false.
- [x] 3.5 Implement the `IS_NOT_NULL`, `CONTAINS` (stage-08 scalar segment kernel only), and `TO_DATE` kernels. Verify against the native fixtures, the stage-08 empty and over-length needle cases, null inputs that raise no conversion error, and the first-error position and message equal for all selection forms.
- [x] 3.6 Implement `select` (design D6). It returns a flat result's truth without touching the selection, and refines an unflat result through the selection writer, indexed or bitmask by input form. Verify that null and false rows are dropped, the form is preserved, an empty result is reported, a wrong chunk is rejected, and the selection is unchanged after an evaluation error.
- [x] 3.7 Add allocation-budget tests for every kernel and for a filter over a two-conjunct `AND` across all selection forms. Verify zero per-batch heap bytes beyond the documented shell constant and no governor allocation after the first batch.
- [x] 3.8 Update `ExpressionContracts` (design D11) and the expression `package-info`. Verify that `ExpressionContractsTest` and `OwnershipMetadataTest` pass.

## 4. Mapping and the row oracle

- [x] 4.1 Add `processor.ExpressionMapper` (design D4) and its `ProcessorContracts` entry. Verify input-first resolution, literal and function mapping with kernel lookup, and the stable diagnostics for unresolvable references, unimplemented overloads, and aggregate expressions.
- [x] 4.2 Promote `RowValues` evaluation to `RowReferenceEvaluator` in the `:processor` test fixtures, and add the seeded batch-and-rows generator (design D9). Make `:main`'s `RowValues` delegate to it. Verify that the existing `LogicalPlanInterpreter`, plan-equivalence, and optimizer savings tests pass unchanged, and that the oracle has no `:expression` dependency (checked by a test that scans its imports).
- [x] 4.3 Add the differential tests: for each expression shape, 200 seeds by default (raisable through a system property), comparing vector results, validity, filter selections, and first errors with the row oracle over nulls, all selection forms, flat/unflat, tails, slices, empty and multibyte strings, and dates. Verify that they pass, and that a deliberately broken kernel (a test-only flipped operator) fails them.
- [x] 4.4 Add the cancellation test: a multi-batch evaluation loop with a cancellation supplier checked between batches. Verify that it stops, publishes nothing partial, and returns the governor and scope to their baselines after close.

## 5. Benchmark coverage and gates

- [x] 5.1 Add a `:main` test that binds all 30 benchmark queries, collects every filter, projection, and aggregate-input expression, maps each with input positions for its referenced properties, and evaluates it over seeded batches of the benchmark schema types. Verify that every expression maps without an unsupported-feature error and that vector results equal the row oracle.
- [x] 5.2 Update the placeholder audit, `docs/architecture-map.md`, and the regenerated `support-matrix.json` and `build-manifest.json`. Verify that `ProposalPlaceholderAuditTest`, `ArchitectureMapTest`, and `SupportMatrixTest` pass.
- [x] 5.3 Run the gates: `timeout 300s ./gradlew checkFormat --no-daemon`, `timeout 300s ./gradlew check --no-daemon`, and `git diff --check`. Verify that all pass. Report that no JMH suite, large fuzz budget, or AWS benchmark was run.

## Workflow follow-up

- Archive the change once review is satisfied, syncing the `expression/scalar-engine` spec.
- Deliver the implementation, fixtures with manifests, archived documents, and regenerated matrices in one atomic commit from the host, and verify that the committed tree builds on its own.
