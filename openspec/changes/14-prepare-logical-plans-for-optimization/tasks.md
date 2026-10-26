# Tasks

## 1. Native facts

- [x] 1.1 Re-read every native fact in design Context with `git show v0.21.1:` and add each fact, with its file and line, to `nativeFacts` in `fixtures/native-v47/planner/planner-fixture-manifest.json`. The facts are: optimizer pass order, `SIPInfo` enums and codes, both SIP placements, `LogicalSemiMasker`, `LogicalAccumulate`/`AccumulateType`, `LogicalOrderBy` skip/limit printing, `TopKOptimizer` shape, the PK-scan rewrite, `ColumnPredicateUtil::tryConvert`, `SubgraphPlans::addPlan`/`encodePlan`, and `JoinType`. Record any disagreement with the design as a correction in design.md before coding. Verify with `timeout 300s ./gradlew checkPlannerFixtures --no-daemon`.

## 2. Checkpoint validation

- [x] 2.1 Split `OperatorSchemas` into derivation and checks (D1). Remove the scope and flatness calls from derivation, drop `requireAtMostOneUnflat` from projection derivation, and reduce record constructors to the D1 structural checks. Verify that the existing `LogicalOperatorSchemaTest` derivation cases still pass, and add an architecture test asserting that no derivation method calls a `require*` check.
- [x] 2.2 Make `PlanValidator` public, with `Checkpoint { FLATTEN_FREE, PLANNER_OUTPUT, FACTORIZED, PHYSICAL_MAPPING }` and a per-operator walk (scope, flatness where the checkpoint requires it, redundant flatten, arity). Violation messages name the checkpoint and the operator ID. Wire `Planner.plan` and the enumerator to `PLANNER_OUTPUT`. Verify with `PlanValidatorTest` cases for out-of-scope, unflat, and redundant-flatten plans at each checkpoint, and with the updated "Undeclared domain rejected" and "Unflat input is constructible" scenarios.
- [x] 2.3 Verify that the 30 benchmark goldens, `ReferencePlanTest`, `PlanEquivalenceTest`, and `PlannerDeterminismTest` pass unchanged: `timeout 300s ./gradlew :planner:test :main:test --no-daemon`.

## 3. Copy-on-write rewrites, operator IDs, estimates

- [x] 3.1 Add `withChildren` to every record, returning `this` when the children are identical, and add `PlanRewrites.replaceChild`, `replace(plan, operatorId, replacement)`, and `transformUp` (D2). Verify with tests for "Unchanged subtrees are shared", "Shared object replaced at one position only", and "Original plan is untouched", using `assertSame`/`assertNotSame` on the query-3 plan.
- [x] 3.2 Convert `LogicalPlan` to a final class with `root()`, `result()`, a pre-order operator array, `operator(id)`, and `operatorId(op)` (single occurrence only), with `equals`/`hashCode` over `root` and `result` (D3). Update callers. Verify with ID round-trip and ambiguous/foreign-operator tests, and with unchanged goldens.
- [x] 3.3 Add `PlanEstimates`, its builder, and `LogicalPlan.withEstimates`, plus the conditional `estimate:` explain line (D3, D7). Verify with tests for equality and hash independence, estimate lines only under annotated operators, and rejection of unknown IDs and negative values.

## 4. Factorization strip and reconstruction

- [x] 4.1 Introduce `FlattenRules.childFlattens` as the single per-operator flatten table, including the per-expression projection loop, and route `PlanBuilder` and `planProjectionBody` through it (D8). Verify that the goldens are byte-identical.
- [x] 4.2 Add `Factorization.strip` and `Factorization.reconstruct`. Verify the round-trip scenarios: every reference plan and every enumerated alternative satisfies `reconstruct(strip(p)).equals(p)` with identical explain text, and every stripped plan passes `FLATTEN_FREE`. Verify also that the stripped query-5 plan fails `PHYSICAL_MAPPING`.
- [x] 4.3 Add the swap-probe/build round-trip test in `:main`: strip, swap an inner hash join's children, reconstruct, validate at `FACTORIZED`, and compare the interpreter's statement result with the reference on every seeded graph. Verify with `timeout 300s ./gradlew :main:test --tests '*Factorization*' --no-daemon`.

## 5. Interpreter work counters

- [x] 5.1 Extend `LogicalPlanInterpreter` to return `WorkCounters`: rows per operator ID, property values read, edges expanded, and flattened rows (D9). Verify with a determinism test (two runs give identical counters) and hand-computed counters for a small plan on a fixed `InMemoryGraph`.

## 6. Cost-aware retention

- [x] 6.1 Change `SubgraphPlanRetention.offer` to take `RetainedPlans` and `Candidate` (fingerprint and factorization key), move `CanonicalRetention` and complete-plan collection to fingerprint dedupe, and update the enumerator (D4). Verify that the plan lists and truncation counts in `JoinOrderEnumerationTest` equal the stage-13 values.
- [x] 6.2 Add `PlanCostModel` and `CostBasedRetention` with the native key cap and the strictly-cheaper rule. Verify with tests for "Strictly cheaper replaces", "Ties keep the incumbent", and "Key cap is reported", using a table-driven test cost model, and assert that the model is called once per candidate.
- [x] 6.3 Verify the "Cheapest complete plan" scenario in `:main`: query 2 under a cost model that favours a `post` start retains a `post`-start plan that validates and matches `NaiveMatcher` bindings.

## 7. Public plan assembly

- [x] 7.1 Add `Planner.assemble(BoundStatement, List<LogicalOperator>)` and re-implement `Planner.plan` on top of it (D5). Verify that assembling from the reference graph plans equals `Planner.plan` for all 30 queries, that query 2 assembled from its `post`-start alternative gives the reference statement result in the interpreter, and that a wrong graph plan or wrong count is rejected.

## 8. SIP, semi masker, accumulate, join kinds

- [x] 8.1 Add `SemiMaskPosition`, `SipDependency`, `SipDirection`, `SemiMaskKeyType`, and `AccumulateType` with native codes, and `SipInfo` on `HashJoin` and `Intersect`. Let `HashJoin` accept every `JoinType` (D6). Verify with `PlannerVocabularyTest` code comparisons against the manifest facts, and with a test that a `LEFT` join prints but fails validation through `UnsupportedFeatureException`.
- [x] 8.2 Add the `SemiMasker` and `Accumulate` records, `OperatorSchemas.accumulate`, `SemiMaskTargets.resolve`, the SIP/masker validation rules, the explain `sip:` line, and the transparent `encodeJoin` handling (D6, D7). Verify with these scenarios: valid build-to-probe and probe-to-build shapes at `PHYSICAL_MAPPING`; SIP without its masker; a masker without a target; unsupported key and target kinds; optional accumulate; and planner-output rejection.
- [x] 8.3 Add mask semantics to the interpreter (D9). Verify "Semi mask reduces work": the masked and unmasked plans return identical results, with strictly fewer probe-scan rows on a graph where the build filters keys.

## 9. Top-k order-by

- [x] 9.1 Add optional skip/limit to `OrderBy` with native printing, the top-k shape rule, and interpreter support (D6). Verify with the native-printing test and the query-11 top-k variant, which returns the same sequence as the reference on every seeded graph.

## 10. Chosen primary-key scan

- [x] 10.1 Add `PrimaryKeyScan` and `IndexAccessMode` to `ScanNodeTable`, with the validation rules, the conjunct accounting, the `scan:` explain line, `IndexScan(var)` encoding, interpreter support, and rejection of `SECONDARY_INDEX_SCAN` (D6, D7). Verify with these scenarios: the valid query-3 PK scan (with fewer property values read and fewer scan rows than the reference); a non-key, multi-table, or non-constant key; a duplicate filter application; a candidate left on a chosen scan; and index-scan encoding.

## 11. Pushed property predicates

- [x] 11.1 Add `PushedPredicate` to `ScanNodeTable` and `Extend`, with the convertible-form validation, the "also filtered" rule, and the `predicates:` explain line. The interpreter ignores pushed predicates (D6, D9). Verify with the query-9 valid case, a pushed predicate without a filter, and unconvertible predicates.

## 12. Support metadata and integration

- [x] 12.1 Update `PlannerContracts`, the unsupported-plan details, `Planner.requireSupported`/`construct`, `docs/architecture-map.md`, `ProposalPlaceholderAuditTest`, and `OwnershipMetadataTest` (D10), then regenerate `support-matrix.json` and `build-manifest.json` with the stage-01 commands. Verify that the regenerated files are checked by the existing consistency tests.
- [x] 12.2 Verify the "Optimizer-only shape absent from planner output" and "Stage-13 goldens unchanged" scenarios across all 30 queries, then run `git diff --check`, `timeout 300s ./gradlew checkFormat --no-daemon`, and `timeout 300s ./gradlew check --no-daemon`.

## Workflow follow-up

- Archive the change with `/openspec-archive-change` after review, syncing both spec deltas.
- The maintainer commits the stage atomically from the host: implementation, tests, manifest facts, archived documents, synced specs, and regenerated manifests. Confirm that `git status --porcelain` is clean and that the committed tree builds on its own.
