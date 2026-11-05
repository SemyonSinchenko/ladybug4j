# Tasks

Read `design.md` first. Decision numbers below (D1–D11) refer to it. Spec deltas are under `specs/`. Run focused tests per group; the repository gates run in group 9.

## 1. Parser: recursive relationships and named paths (D1)

- [x] 1.1 Add `RecursiveRelPatternInfo` (bound strings, optional `relName`/`nodeName`, optional `where`, both projection lists) and `Optional<RecursiveRelPatternInfo> recursive` to `RelPattern`. Add `Optional<String> pathName` to the pattern element record. Update every constructor caller. Verify: `./gradlew :parser:compileJava` succeeds.
- [x] 1.2 In `Transformer.transformRelationshipPattern`, transform `iC_RecursiveDetail` for no type, `TRAIL` and `ACYCLIC`, with native bound defaults (`("1","")`, `*k` → `("k","k")`). Keep throwing `RECURSIVE_RELATIONSHIP` for `SHORTEST`, `ALL SHORTEST`, `WSHORTEST` and `ALL WSHORTEST`, with the relationship pattern's span. Verify: new parser tests for every scenario of `specs/parser/cypher` pass.
- [x] 1.3 Transform named paths, and remove `UnsupportedSyntax.NAMED_PATH` along with its corpus entry. Update `UnsupportedSyntaxTest` (`[e*2]` becomes supported; add a `SHORTEST` rejection) and `ParserContractsTest:69`. Verify: `./gradlew :parser:test` passes.
- [x] 1.4 Add supported parser-corpus entries (range forms, `TRAIL`, `ACYCLIC`, a comprehension, a named path) and keep one shortest-path unsupported entry. Use `tools/generate-parser-fixtures.py` with the released `liblbug`. Verify: the parser corpus and coverage tests pass, and the manifest records the asset URL and SHA-256 already in use.

## 2. Binder: recursive relationships, `length`, path placeholder (D2)

- [x] 2.1 Add `PathSemantic` (binder enum), `RecursiveInfo` on `RelExpression`, and the sealed `BoundExpression.PathExpression`. Make every exhaustive switch handle them. Verify: `./gradlew :binder:compileJava` succeeds with no `default` added over sealed types.
- [x] 2.2 Bind recursive relationships in `GraphPatternBinder` in native order:
  1. tables and storage directions;
  2. recursive node tables;
  3. comprehension scope save, clear and restore;
  4. inline properties as equalities;
  5. the conjunct split with native both/neither messages, where a `true` literal is dropped and a `false` literal empties the pattern;
  6. bounds with an exact unsigned-32 parse, maximum 30 and native messages;
  7. the `_LENGTH` INT64 property.

  Reject projection lists with `LBJ-binder-recursive-path`. Verify: unit tests for each scenario of `Variable-length bounds`, `Recursive relationship tables`, `Path semantics come from the keyword` and `Recursive comprehension predicates`.
- [x] 2.3 Bind named paths to `PathExpression`. Add `LENGTH` as a rewrite-only registry descriptor with native's rewrite cases. A path that needs `+` fails with `LBJ-binder-unsupported-expressions`; a non-path argument fails with the native message. Update the registry pin golden. Verify: unit tests for `Path variables bind for length`.
- [x] 2.4 Add the path-value check: reject any surviving `PathExpression`, or recursive `RelExpression`, in projections, `WHERE` and `ORDER BY` after children bind. Reject a non-`LENGTH` call with a `RECURSIVE_REL` argument before registry lookup, aggregates included. Verify: unit tests for `Path values are a placeholder` and the modified `Unsupported binder categories` scenario.
- [x] 2.5 Extend `fixtures/native-v49/binder/corpus.yaml` and `expected.json` through `tools/generate-binder-fixtures.py` (released `liblbug`). Cover inverted bounds, a bound above 30, a 32-bit overflow, an anonymous relationship's message, both/neither conjuncts, an outer variable inside the comprehension, and `length(a.firstName)`. Use the captured texts in the binder. Verify: `BinderOracleCorpusTest` passes and `./gradlew :binder:test` is green.

## 3. Graph runtime: step factory, parent recording, path enumeration (D4, D5)

- [x] 3.1 Replace the `BiFunction<Integer, DataChunk, EdgeStep>` step factory with `EdgeStepFactory.create(int slot, int step, DataChunk neighbours)`. Update `FrontierRuntime`, `RecursiveTestOperator` and the runtime tests. Verify: `./gradlew :graph:test :processor:test` stay green.
- [x] 3.2 Add `RecursiveRun.recordParents`, rejected unless the activation is `WALK`, and require column 1 in recording steps. Add the off-heap SoA parent records, the epoch-stamped heads, the per-buffer record index encoding, and the outbox parent columns. Append on apply, both inline and dense. Verify: `Parent recording` scenarios, a 1/2/8-worker test showing equal record multisets, and the 1000-run reuse test (no native allocation after the first run).
- [x] 3.3 Implement `PathSemantic` (graph enum) and `PathEnumerator`. Provide `reset(lowerBound, semantic, pathNodeMask[], outputNodeMask[], limit)`, `fill(dstIds, lengths, control)` and `endedAtLimit()`. Use primitive stacks and native `dfsSlow` traversal, with the spec's acyclic rule (deterministic self-loop handling, D5). Emit one length-0 source path for a zero lower bound. Verify: `Path enumeration`, `Path semantics at enumeration` (two-cycle, three-cycle and complete four-node counts 2, 1, 24, 54), `Path node and output masks` and `Enumeration in batches` scenarios. Also run a self-loop acyclic test, and a differential test of multiplicity against enumeration on seeded multigraphs.
- [x] 3.4 Add `ThreadMXBean` allocation tests for recording and enumeration: no per-record or per-path allocation, and at most a per-job constant. Verify: the tests pass in `./gradlew :graph:test`.

## 4. Planner: logical recursive extend (D3)

- [x] 4.1 Add the `LogicalOperator.RecursiveExtend` record (fields per D3). Make validation, schemas, the printer/explain, serialization and every exhaustive switch handle it. Add `RECURSIVE_EXTEND` to `Planner.EMITTED`, and drop "recursive" from the unsupported list, keeping "shortest paths". Verify: `./gradlew :planner:test` compiles and passes.
- [x] 4.2 In `PlanBuilder.extend`, dispatch recursive relationships to the native `appendRecursiveExtend` shape without a probe: `HashJoin(INNER, [bound._ID], probe = RecursiveExtend, build = plan)`, plus the node-predicate child `ScanNodeTable → Filter → SemiMasker(PATH_NODE)`. Verify: planner tests for `Recursive extend plan shape` and `Recursive extend carries its bound pattern`, plus explain goldens.
- [x] 4.3 Guard `JoinOrderEnumerator` so that recursive relationships never enter an intersection, a packed extend, a lookup join or a WCOJ. Verify: the `Recursive relationships in join enumeration` test inspects every retained candidate.
- [x] 4.4 Add the recursive extension rate (`RECURSIVE_PATTERN_FACTOR = 100`) to `CardinalityEstimator`, and the source cost (`RECURSIVE_EXTEND_SOURCE_COST = 1000`) to `NativeCostModel`. Verify: a unit test of the formula, and the optimizer-fixture estimate entry added in 7.3.
- [x] 4.5 Resolve the three recursive target types in `SemiMaskTargets` and `PlanValidator`, keeping `PATH`/`NODE_ID_LIST` keys and GDS targets unsupported. Verify: the `Semi masker operator` scenarios pass.
- [x] 4.6 Add the `RecursiveExtend` case to `LogicalPlanInterpreter`, as an independent DFS reference over `InMemoryGraph` (D11). Verify: interpreter tests on the native test graphs give 2, 1, 24, 54, and the `No path-property probe` scenario passes.

## 5. Optimizer (D8)

- [x] 5.1 `HashJoinSipOptimizer`: recursive input-node candidates, then output-node candidates, then the existing targets. No probe-to-build into a recursive probe side; trace the divergence. Remove "recursive masks" from the placeholder list in `OptimizerContracts`. Verify: tests for `Semi-mask targets and thresholds` (recursive scenarios) and `Recursive extends in rewrites`.
- [x] 5.2 `LimitPushDownOptimizer`: push `skip + limit` into a recursive extend under an inner hash join only when that join's build-to-probe SIP masks the extend's input node, or the join was removed. Otherwise trace the reason. Verify: the `Limit pushdown into recursive extend` scenarios.
- [x] 5.3 Make `FilterPushDownOptimizer` treat the recursive extend as a barrier, and keep `CountRelTableOptimizer` and `ExistenceRewriter` from matching it. Verify: the `Count over a recursive pattern` test, with every optimizer checkpoint and the interpreter agreeing with the reference.

## 6. Processor: recursive extend operator (D6, D7, D9)

- [x] 6.1 Add the package-private `RowBufferSource` interface. Make `ResultCollector.Shared` implement it, and change `FactorizedTableScan`'s producer parameter to it. Verify: `./gradlew :processor:test` green with no behavior change.
- [x] 6.2 Add `PhysicalOperatorType.RECURSIVE_EXTEND` and `RecursiveExtend implements IterativeSink`, with `RecursiveExtendShared` (a leased `RowBuffer` of bound ID, nbr ID and INT64 length). Build the `RecursiveGraph` from tables and direction. Run sources in ascending order, filtered by the input mask, skipping deleted nodes. Emit in both modes of D6, with the `forceEnumeration` seam. Apply output tables and the output mask. Count the limit with `completeAt`. Add the three new profile metrics. Verify: unit tests for `Recursive extend results`, `Recursive extend sources`, `Recursive extend limit` and `Recursive extend profile`.
- [x] 6.3 Map the relationship predicate once per step: null literals for missing properties, and a `PredicateEdgeStep` per (slot, step) through `EdgeStepFactory`. Map the node-predicate child pipeline and the path-node mask. Verify: `Recursive relationship predicates per neighbour batch` and `Recursive node predicates on intermediate nodes` against the plain-Java reference.
- [x] 6.4 `PhysicalMapper`: map `HashJoin(probe = RecursiveExtend)` into the build, iterative and probe pipelines with their mask dependencies, and the removed-join case. Report the edge step as build-time kernels in `explainCodegen`. Verify: the `Recursive extend executes` scenario, a pipeline-dependency test, and the `Edge steps under every code-generation mode` test across `INTERPRETED`, `EAGER`, `TIERED`, `ADAPTIVE` and `VERIFY`.
- [x] 6.5 Add end-to-end `InMemoryQueries` tests against the plain-Java reference, covering every case listed in D11 (bounds 0/1/k/30, cycles, self-loops, parallel edges, directions, empty, City/State/Country, missing property, deleted sources, 1/2/8 workers). Verify: the tests pass under `./gradlew :main:test --tests '*Recursive*'`.
- [x] 6.6 Add cleanup tests (cancellation during enumeration, memory limit, early stream close, failure in the edge step) and `ThreadMXBean` steady-state allocation tests on the coordinator and the workers. Verify: the `Recursive extend cleanup` and `Recursive extend allocation` scenarios pass with no leak reported.

## 7. Native compatibility subset (D11)

- [x] 7.1 Add the `rec-*` oracle entries listed in D11 to `tools/generate-pipeline-fixtures.py`, and regenerate `fixtures/native-v49/pipeline/pipeline-fixture-manifest.json` with the recorded released `liblbug`. Take property names from the benchmark schema file. Verify: the `NativeOracleTest` recursive entries pass as multisets.
- [x] 7.2 Check the `WHERE false` with `*0..1` capture against D2's expected behavior. If native differs, align the binder or operator with the capture and note the outcome in `design.md` D2. Verify: its oracle entry passes.
- [x] 7.3 Add one recursive estimate entry to the optimizer fixture manifest through `tools/generate-optimizer-fixtures.py`. Verify: the `Native estimates agree` test passes for it.

## 8. Support registry and audits (D10)

- [x] 8.1 Add `ProcessorContracts.RECURSIVE_EXTEND` and `GraphContracts` entries for `PathEnumerator`, `PathSemantic` and `EdgeStepFactory`. Update the graph, binder, planner and optimizer scope texts per D10. Add the `docs/not-for-humans/architecture-map.md` rows. Verify: `GraphContractsTest`, `ArchitectureMapTest` and the processor contract tests pass.
- [x] 8.2 Update `ProposalPlaceholderAuditTest` (shortest path stays `LBJ-parser-unsupported-patterns`; `RETURN p` gives `LBJ-binder-recursive-path`). Regenerate `support-matrix.json` (`make support-matrix`) and `build-manifest.json` (`make build-manifest`). Verify: `SupportMatrixTest` and the build-manifest test pass.

## 9. Integration gates

- [x] 9.1 Run `git diff --check`. Then run `timeout 600s ./gradlew checkFormat --no-daemon` and `timeout 600s ./gradlew check --no-daemon`, and confirm both pass.
  - Exception (lead decision F10, review round 1): this change does not touch `python/`. If `:pythonTest` fails in the pre-existing TUI pilot suite, the gate counts as met when both of these hold:
    - `check -x pythonTest` passes;
    - the failing Python tests are exactly the same set as on a pristine `git archive HEAD` tree in the same environment.

    Record both test lists (counts and names) in the implementer's notes.
  - If Gradle cannot overwrite `build/reports/problems/problems-report.html` in the container, add `-Dorg.gradle.problems.report=false`.
- [x] 9.2 Run `git status --porcelain` and confirm that every new source, test, fixture and manifest file belonging to the change is listed for the operator to commit. No heavy benchmark is run.

## Workflow follow-up

- The lead verifies the implementation against the specs, then the operator commits from the host and archives the change.
