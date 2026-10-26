# Tasks

## 1. Native facts

- [x] 1.1 Re-confirm every native fact in design Context with `git -C ladybug show v0.21.1:<path>`. This covers operator enum ordinals and print names, `ExtendDirection`, scan types, join-order DP limits and gates, flatten rules, the projection-body sequence, cycle closure, and `encodeJoin`/`toString` formats. Append any corrections to design.md before coding. Verify by listing each cited path in `fixtures/native-v47/planner/planner-fixture-manifest.json` under `nativeFacts`, with the manifest hash checked by `./gradlew check`.

## 2. Operator vocabulary and schema

- [x] 2.1 Add `:planner` dependencies on `:binder`, `:catalog`, `:parser`, and `:function`, and add `planner → parser, function` to `dependency-edges.json` (design D8). Verify that `checkDependencyEdges` and the `:main` dependency architecture tests pass.
- [x] 2.2 Add `LogicalOperatorType` (all 62 native constants as `StableCode` with native print names), `ExtendDirection`, `ScanNodeTableType`, and `JoinType`. Verify with a table-driven test of codes and print names against the tag header.
- [x] 2.3 Add `Schema`, `FactorizationGroup`, and `GroupDependencyAnalyzer` (design D2). Verify with tests of group dependencies for properties, internal IDs, functions, and aggregates, and of the lowest-position FlattenAllButOne rule.
- [x] 2.4 Replace the `LogicalOperator` and `LogicalPlan` markers with the sealed interface and operator records of design D1 (one record per emitted operator). Each record computes its schema with the native rule and validates its own scope (design D4). Verify with per-operator schema tests (extend group creation, hash-join group merge, aggregate/distinct/order-by flatten requirements) and a test that an out-of-scope expression throws `PlannerInvariantException`.

## 3. Reference planner

- [x] 3.1 Add `PropertyCollector` and conjunct splitting in native order. Verify the per-variable property lists and conjunct order for benchmark queries 1, 3, 7, and 14.
- [x] 3.2 Implement `QueryGraphPlanner` (design D3): start scan, first-unbound-rel extension with direction, neighbour-property hash joins, two-key cycle closure, explicit flattens, and newly-covered filters. Implement `CrossProduct` and leftover filters for collections. Verify on benchmark queries 1, 2, 9, 20, 22, and 30 and on a disconnected two-graph statement.
- [x] 3.3 Implement projection-body planning: aggregate-input projection, aggregate, distinct, order-by, final projection, multiplicity reducer and limit, and the dummy scan for statements without reading clauses. Verify on benchmark queries 5, 11, 17, and 30 and on `RETURN 1 < 2`.
- [x] 3.4 Implement `PlanValidator` over finished plans: coverage, conjunct-once, scope, flatness, arity, and root output equal to the result columns (design D4). Verify that it accepts all reference plans and rejects hand-built plans with a missing rel, a duplicated conjunct, and an unflattened group.
- [x] 3.5 Add physical-alternative annotations (design D7). Verify primary-key candidates for queries 3, 7, 21, and 26; none for query 6; existence candidates for queries 21–30; and no candidate on keyed aggregates (queries 11, 17, 19).
- [x] 3.6 Add planner placeholder entries, the up-front unsupported checks in `Planner.plan`, and `Planner.requireSupported` (design D8). Verify the optional-match test and the new `ProposalPlaceholderAuditTest` rows.

## 4. Join-order enumeration

- [x] 4.1 Implement `SubqueryGraph`, levels, base node/rel scans, and the `SubgraphPlanRetention` seam with `CanonicalRetention` (design D5). Verify subgraph bitset and level tests and canonical ordering.
- [x] 4.2 Implement exact levels (INL extend, single- and multi-key hash join, WCOJ intersect), the approximate path above level 7, native caps with truncation counts, and the enumeration-limit error. Verify that every enumerated plan for all 30 queries passes `PlanValidator`, that query 2 has both start scans, that query 30 has both hash-join and intersect closures, that the reference join order is a member, and pinned plan and truncation counts per query.

## 5. Explain and goldens

- [x] 5.1 Implement structural pre-order operator IDs, `explain()`, and `encodeJoin()` (design D6). Verify with format unit tests, including multi-child `CHILD:` layout and transparent operators in the encoding.
- [x] 5.2 Add the `:main` golden test with `qNN.logical` for all 30 queries, regenerated with `-Dladybug4j.updateGoldens=true` and reviewed against the native shapes. Verify that it passes and fails on a perturbed golden.
- [x] 5.3 Add determinism tests: repeated plans, and concurrent plans on a bounded executor with timed joins. Verify identical explain text and structural equality under the Gradle test timeout.

## 6. Semantic equivalence

- [x] 6.1 Add the test-only `InMemoryGraph` (seeded, with planted matches, nulls, empty tables, and a self-reply cycle) and `NaiveMatcher` in `:main` (design D9). Verify by hand-checked expected results for queries 1, 11, and 30 on a fixed seed.
- [x] 6.2 Add the test-only `LogicalPlanInterpreter`, and the equivalence test running each benchmark reference plan and every enumerated alternative against `NaiveMatcher` over several seeds. Verify that it passes, that the query-30 cycle and no-cycle fixtures return `true` and `false`, and that it fails when a test-injected plan drops a filter.

## 7. Documentation

- [x] 7.1 Document the planner API, operator and schema model, reference-plan rule, alternatives, enumeration limits, explain format, native divergences (explicit flatten, no-op neighbour join omitted, deterministic tie-breaks), and placeholders in `docs/planner.md`. Update `PlannerContracts`, the package Javadoc, and `docs/architecture-map.md`. Verify that `ArchitectureMapTest`, `OwnershipMetadataTest`, and a doc-example test that plans each documented example pass.

## 8. Delivery gates

- [x] 8.1 Regenerate `support-matrix.json` and `build-manifest.json`, and confirm the planner entries claim no new compatibility level. Verify that `checkBuildManifest` passes.
- [x] 8.2 Run `timeout 300s ./gradlew :planner:test :binder:test --no-daemon` and the `:main` planner, binder, and architecture tests. Then run `timeout 300s ./gradlew checkFormat --no-daemon`, `timeout 300s ./gradlew check --no-daemon`, and `git diff --check`. Verify that all pass.
- [x] 8.3 Verify the stage is a complete deliverable: `git status --porcelain` shows no untracked stage implementation, fixture, spec, or manifest file. Report files changed, tests run, and tests intentionally not run.

## Workflow follow-up

- Archive the change after the project's review requirements are satisfied.
- Verify the archived result and the synced `openspec/specs/planner/logical-query/spec.md`.
