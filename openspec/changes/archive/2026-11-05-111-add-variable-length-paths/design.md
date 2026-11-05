# Design

## Context

See `proposal.md` for the motivation. The facts below are from the current tree and the `v0.22.1` checkout (`ladybug/`, `git describe` = `v0.22.1`). They shape the approach.

**Parser** (`parser`):
- The grammar already parses everything: `iC_RecursiveDetail : '*' iC_RecursiveType? oC_RangeLiteral? iC_RecursiveComprehension?` (`parser/src/antlr4/Cypher.g4:768-783`). There is no `WALK` keyword; walk is the default.
- `Transformer.transformRelationshipPattern` (`Transformer.java:262-294`) throws `UnsupportedSyntax.RECURSIVE_RELATIONSHIP` for any `*` and always builds `QueryRelType.NON_RECURSIVE`. A named path is rejected at `:219-221` with `NAMED_PATH`. Both map to `LBJ-parser-unsupported-patterns`.
- `RelPattern` has no recursive fields. `QueryRelType` already lists every native kind with native codes.
- Tests pinning the rejection: `UnsupportedSyntaxTest.java:51-52`, `ParserContractsTest.java:69`, `ProposalPlaceholderAuditTest.java:209-213`.

**Binder** (`binder`):
- `GraphPatternBinder` ports `bind_graph_pattern.cpp`. `bindQueryRel` (`:147-228`) binds relationship tables (`bindRelGroupEntries`, `:306-331`), and `checkStorageDirection` (`:231-268`) gives the native direction errors. Multi-table and unlabeled fixed-length relationships already work.
- `BoundExpression.RelExpression` (`BoundExpression.java:168-190`) is non-recursive only. `RecursivePath.reject` (`LBJ-binder-recursive-path`) exists but is never reached.
- There is no `length` function (`FunctionRegistry.java:365-370` has only `SIZE`/`CARDINALITY`) and no arithmetic (`+` comes with change 119).

**Planner and optimizer:**
- `LogicalOperatorType` has `RECURSIVE_EXTEND(49)` and `PATH_PROPERTY_PROBE(45)`. `LogicalOperator` is a sealed interface with no recursive record. `Planner.requireSupported` (`:345-354`) rejects "recursive and shortest paths".
- `PlanBuilder.extend` (`:231-255`) is native `appendNonRecursiveExtend`. Neighbour node properties are not read by an extend; the enumerator joins a separate node scan on the node ID, as native does.
- `SemiMaskTargetType` has the three `RECURSIVE_EXTEND_*` values. They are unhandled in `SemiMaskTargets.java:190-192`, and `OptimizerContracts.java:229` lists "recursive masks" as a placeholder.
- `LimitPushDownOptimizer`, `HashJoinSipOptimizer`, `RemoveUnnecessaryJoinOptimizer`, `FilterPushDownOptimizer` and `CountRelTableOptimizer` exist.

**Runtime** (`graph`, change 110):
- `FrontierRuntime(graph, run, snapshot, governor, scope, slotCount, BiFunction<Integer, DataChunk, EdgeStep> stepFactory)`, `run(DataChunk sources, LevelExecutor, IterationControl, LevelSink)`. It has walk and first-visit activation, walk multiplicity, state slots, an edge-step hook, and reports complete levels through `FrontierView.fill`.
- It records no parents. The change 110 design (D-"Native-plan check") assigns parents, backtracking and the TRAIL/ACYCLIC checks to this change.
- The step factory gets the slot and the neighbour chunk, but not which `RelStep` the chunk belongs to.
- Relationship column 1 is the catalog `_ID` (`RelTableSource` Javadoc). It is the edge ID that TRAIL compares.

**Processor:**
- `IterativeSink` and `LevelRunner` exist. `Task.run` drives an iterative sink on the coordinator (`Task.java:77-93`). `Pipeline` and `PhysicalPlan` reject a misplaced iterative sink. The only implementation is the test operator `RecursiveTestOperator`.
- `PredicateEdgeStep(ExpressionDescription, DataChunk, WorkerContext)` wraps `ExpressionEvaluators.create(...).select(...)`. This is the build-time kernel path, the same path `Filter` uses.
- `FactorizedTableScan` reads `ResultCollector.Shared.finalized()` (a `List<RowBuffer>`; `FactorizedTableScan.java:52-56`).
- `CodegenOptions.Mode` has `INTERPRETED`, `EAGER`, `TIERED` and `ADAPTIVE`, plus `VERIFY` through `ClientSession.OpenMode`. Fused regions (`ExpressionStageRegion`) cover only filter and projection chains, and an extend ends a region.

**Native behavior at the tag** (`ladybug/`):
- Bounds: `bindVariableLengthRelBound` (`bind_graph_pattern.cpp:656-684`). Lower defaults to `"1"`, upper to `""` → `var_length_extend_max_depth` = 30 (`client_config.h:50`). The texts are converted to `uint32` by `CastString`. Messages:
  - `Lower bound of rel {} is greater than upperBound.`
  - `Upper bound of rel {} exceeds maximum: {}.`
- Semantic comes only from the keyword: `recursive_pattern_semantic` (default `WALK`) is read by nothing that changes results (`optimizer.cpp:345`).
- The comprehension binds with the scope cleared (`:484`). Conjuncts split into relationship and node predicates (`:515-566`). Messages:
  - `Cannot evaluate {} because it depends on both {} and {}.`
  - `Cannot evaluate {} because it does not depend on {} or {}. Treating it as a node or relationship predicate is ambiguous.`
- Plan: `appendRecursiveExtend` (`append_extend.cpp:145-236`) builds `HashJoin(probe = PathPropertyProbe → RecursiveExtend, build = bound plan)` on the bound node ID. A node predicate becomes a `RECURSIVE_EXTEND_PATH_NODE` semi-mask child plan. With no path value the probe is `TRACK_NONE` and maps to nothing (`map_path_property_probe.cpp:46-48`).
- Cost and estimate:
  - extension rate = one-hop rate × max(upper, 1), capped at the relationship count, × `recursive_pattern_factor` 100 (`cardinality_estimator.cpp:620-630`);
  - probe cost = build cardinality × `RECURSIVE_EXTEND_SOURCE_COST` 1000.
- SIP: `tryApplySemiMask` (`acc_hash_join_optimizer.cpp:323-345`) targets recursive input nodes first, then recursive output nodes, then scans and extends.
- Filter pushdown treats a recursive extend as a barrier (`filter_push_down_optimizer.cpp:365`). Limit pushdown reaches the extend only through the direct 1:1 join (`limit_push_down_optimizer.cpp:93-110`).
- Execution: `VarLenJoinsEdgeCompute` adds a parent for every scanned edge and prunes nothing (`variable_length_path.cpp:59-93`). Parent records (`bfs_graph.cpp:59-74, 154-165`) hold the predecessor node, the edge ID and the iteration. They are prepended to the target's list, so lists run by descending iteration.
- Output: `PathsOutputWriter` enumerates paths backwards from each destination by DFS, one row per path (`output_writer.cpp:103-213`). The node mask is checked on every stack element except the iteration-1 one, so it covers intermediate nodes only (`:256-260`).
  - TRAIL rejects a repeated edge ID (`:290-319`).
  - ACYCLIC compares a candidate's node only with stack positions `1 … size-2` (`:300-341`).
  - Lower bound 0 emits one length-0 row (`variable_length_path.cpp:22-41`, `output_writer.cpp:74-95`).
- Native tests that pin these semantics:
  - `test/test_files/recursive_join/semantic_empty.test`: two-cycle and three-cycle counts per semantic and bound;
  - `test/test_files/function/gds/basic.test:130-140`: complete four-person `knows`: walk 3..3 = 27, trail 3..3 = 24, acyclic 4..4 = 54.

## Goals / Non-Goals

**Goals:**
- Native rows, as a multiset, for every walk, trail and acyclic pattern without a path value. This covers bounds, direction, relationship and node predicates, several relationship tables, masks and limits.
- One search per source on the change 110 runtime. TRAIL, ACYCLIC and node predicates are applied at enumeration, as native does.
- No per-node, per-edge, per-parent or per-path Java objects. Every buffer is leased from `EXECUTION`.

**Non-Goals:**
- Path values, `PATH_PROPERTY_PROBE`, comprehension projection lists, `nodes`, `rels`, `properties` and `is_trail`/`is_acyclic` (change 114). Shortest paths (change 144).
- Fused edge-step stages (changes 134 and 136). The edge step runs the build-time kernels in every mode (D9).
- Native's grouped walk-count and functional-chain fast paths (`CountRelTableOptimizer` reachable-count rewrites, `recursive_extend.cpp:90-114`). They are performance rewrites with equal results. `GROUPED_REACHABLE_COUNT` stays unemitted.
- Probe-to-build SIP into a recursive probe side. It is a semi-mask optimization with equal results; D8 records the divergence.
- Settings for the maximum depth or the recursive pattern factor. They are the native defaults, as constants next to their code, not in the human-owned `Limits`.

## Decisions

### D1. Parser: recursive info on `RelPattern`, named paths on the pattern element

- `RelPattern` gains `Optional<RecursiveRelPatternInfo> recursive`. The record holds:
  - `lowerBound` and `upperBound` as the raw digit strings (native keeps strings until bind);
  - `Optional<String> relName` and `nodeName`;
  - `Optional<ParsedExpression> where`;
  - the two projection lists, kept so the binder can reject them with a located error.

  `relType` takes `VARIABLE_LENGTH_WALK`, `_TRAIL` or `_ACYCLIC`.
- Defaults follow `transform_graph_pattern.cpp:96-169`: no range → `("1", "")`; `*k` → `("k", "k")`; `*..u` → `("1", "u")`; `*l..` → `("l", "")`.
- The shortest kinds keep throwing `RECURSIVE_RELATIONSHIP`, with the span of the relationship pattern. Change 144 lifts this.
- The pattern element record gains `Optional<String> pathName` (native `PatternElement::setPathName`). `UnsupportedSyntax.NAMED_PATH` is removed, together with its corpus entry. The parser corpus test fails on an identifier without an entry, and on an entry naming a removed identifier.
- The parser fixture corpus (`tools/generate-parser-fixtures.py`, `fixtures/native-v49/parser/`) gains supported entries for the range forms, the keywords, the comprehension and a named path. It keeps one shortest-path entry as unsupported.

### D2. Binder: `RecursiveInfo` on `RelExpression`, a `PathExpression`, and `length` as a rewrite

- `RelExpression` gains `Optional<RecursiveInfo>`. The record holds:
  - `lowerBound` and `upperBound` (ints);
  - `PathSemantic` (a new binder enum `WALK`, `TRAIL`, `ACYCLIC`);
  - the comprehension's `NodeExpression node` and `RelExpression rel`, whose entries are the recursive node tables and relationship tables;
  - `Optional<BoundExpression> relPredicate` and `Optional<BoundExpression> nodePredicate`;
  - `PropertyExpression length` (INT64 virtual property `_LENGTH`, as `construct(LogicalType::INT64(), InternalKeyword::LENGTH, *queryRel)` at `:591`).

  Its type is `RECURSIVE_REL` (already in `Types`, `TypeSupport.NONE`). It is a bind-time marker only and never a vector type in this change.
- Binding order follows `bindRecursiveRel`/`createRecursiveQueryRel`:
  1. tables and storage directions, as for a fixed-length relationship;
  2. the recursive node's tables: the union of every source and destination table, in ascending table ID;
  3. save the scope, clear it, add `n` and `r`, bind inline properties and the comprehension `WHERE`, restore the scope;
  4. split the conjuncts and apply native's both/neither errors;
  5. bind the bounds.
- A `true` literal conjunct is dropped. A `false` literal conjunct sets an empty-pattern flag: the relationship has no tables, and the extend runs with no steps. The `WHERE false` oracle entry (D11) decides; if native differs, Ladybug4j follows the capture. **Outcome (task 7.2):** the captured `rec-where-false` entry (`*0..1 (r, n | WHERE false)`, one selective source) returns **0 rows** from native `v0.22.1`, so an empty recursive pattern emits no row at all — not even the length-0 row a normal zero lower bound emits. The operator special-cases `rel.entries().isEmpty()` and writes nothing; the binder's empty-pattern flag and the plan shape are unchanged.
- Several inline properties stay `LBJ-binder-unsupported-patterns`, as for fixed-length patterns. Projection lists fail with `LBJ-binder-recursive-path` at the comprehension's span.
- Bound texts convert with an exact unsigned-32 parse. Native's conversion error text is captured into the binder corpus, not guessed. The anonymous variable name in messages is what native prints, also captured.
- **Path variable:** a new sealed `BoundExpression.PathExpression(String uniqueName, List<BoundExpression> elements)` with type `RECURSIVE_REL`, in scope under the path name.
- **Placeholder check:** after a projection item, `WHERE` or `ORDER BY` expression is bound, one walk over the bound tree rejects any remaining `PathExpression`, or a `RelExpression` with recursive info, with `LBJ-binder-recursive-path`. The walk runs after children are bound, so native errors inside win. `length` is rewritten during binding and never leaves a path node behind.
  - Function binding treats a call whose bound argument has type `RECURSIVE_REL` and whose name is not `LENGTH` as the placeholder before the registry lookup. So `nodes(p)` fails with `LBJ-binder-recursive-path`, never with "function does not exist".
  - Aggregates (`count(e)`) go through the same check.
- **`length`** is a binder rewrite, as native `LengthFunction::rewriteFunc`:
  - for a recursive relationship, its `length` property;
  - for a path with no recursive relationship, the INT64 literal of its fixed relationship count;
  - for a path with exactly one recursive relationship and no fixed relationship, that relationship's `length`;
  - for any path that needs addition, `LBJ-binder-unsupported-expressions` naming `+`, until change 119;
  - otherwise native's overload-mismatch error. Native's `LENGTH` set has a single `RECURSIVE_REL` overload, so overload matching rejects any other argument before `rewriteFunc` runs. The captured text is `Function LENGTH did not receive correct arguments:` with actual and expected signatures, pinned by binder corpus entry `var-length-length-other`. The `LENGTH() expects a path …` message in `rewriteFunc` is unreachable from parsed queries.
  - Column name: native always builds `+(numRels, rel._LENGTH)`, so a path with one recursive relationship reports the name `+(0,<rel>._LENGTH)`. The binder returns the `_LENGTH` property under that alias and evaluates no addition. Change 119 may replace this with a real addition.

  `LENGTH` is added to the function registry as a rewrite-only descriptor, so registry pinning and completion list it. The registry pin golden is updated.

### D3. Logical plan: `RecursiveExtend` under a hash join, no path-property probe

- A new record `LogicalOperator.RecursiveExtend`. Its fields:
  - `boundNode`, `nbrNode`, `rel` (with its `RecursiveInfo`), `ExtendDirection direction`;
  - `Optional<LogicalOperator> nodePredicateChild`;
  - `OptionalLong limit`;
  - `boolean inputNodeMasked` and `outputNodeMasked`, set by the optimizer;
  - `schema`.

  Its output expressions are `boundNode._ID`, `nbrNode._ID` and `rel.length`, in one factorization group, flat, as native's result columns (`variable_length_path.cpp:104-117`) without the path lists. `PlanValidator`, `PlanPrinter`/explain, serialization, `OperatorSchemas` and every exhaustive switch over `LogicalOperator` handle it.
- `PlanBuilder.extend` dispatches on recursive info. For a recursive relationship it builds native `appendRecursiveExtend` without the probe: `HashJoin(INNER, keys = [boundNode._ID], probe = RecursiveExtend, build = plan)`. The join's estimate is set to the extension estimate (native `:233-235`).
  - With a node predicate, the child is `ScanNodeTable(rel.node, all recursive node tables, properties of the predicate) → Filter(nodePredicate) → SemiMasker(NODE, RECURSIVE_EXTEND_PATH_NODE, n._ID)`.
- `JoinOrderEnumerator` reaches recursive relationships only through `relScan` and `tryPlanINLJoin`. Intersection candidates, packed-extend alternatives, lookup joins and WCOJ skip relationships with recursive info, as `plan_join_order.cpp:455, 477, 796` do.
- `CardinalityEstimator.extensionRate` gains the recursive branch; `RECURSIVE_PATTERN_FACTOR = 100` sits next to it. `NativeCostModel` adds the source cost for the recursive probe plan (`RECURSIVE_EXTEND_SOURCE_COST = 1000`). An optimizer-fixture estimate entry pins the result (D11).
- `Planner.EMITTED` gains `RECURSIVE_EXTEND`. "recursive" leaves the unsupported-plan list; "shortest paths" stays.

**Alternative rejected:** emitting `PATH_PROPERTY_PROBE(TRACK_NONE)` and removing it in projection pushdown, as native does. It adds an operator that no plan of this change keeps, and change 114 introduces it with real behavior. Its absence is a recorded planner divergence (spec `Recorded planner divergences`).

### D4. Runtime: parent recording in `FrontierRuntime`

- `RecursiveRun` gains `boolean recordParents`. The constructor rejects it unless the activation is `WALK`. `RecursiveGraph.RelStep` validation requires column 1 (`_ID`) in a recording run's steps (checked when the runtime is constructed).
- **Parent records**, off-heap SoA, leased from `EXECUTION`:
  - `next` (long record index, -1 ends the list);
  - `level` (int);
  - `parentTable` (int node-table index) and `parentOffset` (long);
  - `edgeRelTable` (int index of the relationship table in the graph) and `edgeOffset` (long).
- **Heads:** one `long head` per node per node table, valid only when a per-node `headEpoch` equals the run's epoch. This is the change 110 stamp trick, so nothing is cleared between runs.
- **Who writes:** a record is appended where its contribution is applied (D4 of change 110):
  - inline levels append to the single slot's record buffer;
  - dense apply jobs append to their own job's record buffer, because only the partition owner touches a target's head.

  A record index encodes the buffer in its top bits and the position in the rest (`(long) buffer << 40 | position`). There are no atomics and no races. Buffers grow geometrically and are reused across runs (`Parent buffers are reused`).
- The contribution already carries the target. It also carries the parent entry and the edge ID, gathered from the neighbour chunk's column 1 at append time. For a recording run, the outbox SoA gains `parentTable`, `parentOffset`, `edgeRelTable` and `edgeOffset` columns. Non-recording runs pay nothing.
- The order of records within one level depends on morsel assignment, so the emitted row order does too. The row multiset does not. With one worker, the order is deterministic, as `Result ordering` requires.
- **Step factory:** the factory becomes `EdgeStepFactory` (functional interface in `graph`, `EdgeStep create(int slot, int step, DataChunk neighbours)`). This lets the processor build one predicate per relationship step (D9). `RecursiveTestOperator` and the runtime tests are updated.

### D5. Runtime: `PathEnumerator`

A new public final class `PathEnumerator` in `graph` (`EXECUTION_GLOBAL`, one per runtime, reused). It enumerates after a recording run ends and before the next run starts:
- `reset(int lowerBound, PathSemantic semantic, SemiMask[] pathNodeMask, SemiMask[] outputNodeMask, long limit)`.
  - The masks are indexed by graph node-table index; null means no mask.
  - `PathSemantic` is a `graph` enum `WALK`, `TRAIL`, `ACYCLIC`. The binder has its own enum, because `graph` cannot see `binder`; the mapper converts with an exhaustive switch.
- `int fill(ValueVector dstIds, ValueVector lengths, IterationControl control)` fills up to the vectors' capacity and returns the count, 0 at the end. `boolean endedAtLimit()` reports a stop at the limit.

Algorithm, mirroring native `dfsSlow` on primitive stacks of depth at most the upper bound: `int[] stackLevel`, `long[] stackRecord`, and node and edge arrays for the checks.
- Destinations are visited in ascending (node-table index, offset) order over nodes whose head epoch matches. The source with lower bound 0 comes first, as one length-0 path, if it is in the output mask.
- For each destination, the DFS starts from its records with `level ≥ lowerBound`. It pushes a parent record of level `top.level - 1` and pops at level 1. A complete stack is one path of length `stack[0].level`.
- On push and on replace, a candidate is rejected when:
  - the path-node mask rejects its parent node and its level is not 1 (native `checkPathNodeMask`);
  - TRAIL: its edge equals one already on the stack;
  - ACYCLIC: its parent node equals the parent node of a stack position other than the first and the top, which is the spec's rule `v0 … v(L-2)` pairwise distinct.
- One deliberate difference from native: native checks the top's immediate predecessor only when it replaces an entry, not when it appends one. A self-loop `v(j) = v(j+1)` is therefore accepted or rejected depending on the parent-list order, which is thread-timing dependent in native dense levels. Ladybug4j always applies the pairwise rule, so it rejects such a self-loop deterministically. This is the only divergence. It is recorded here, in the spec rule, and in a test with a self-loop. It is raised to the maintainer as finding F1 of the plan.
- `control.stopRequested()` is checked once per `fill`. The limit is counted in emitted paths.

**Alternatives rejected:**
- *Forward DFS over CSR per source, without a BFS graph:* it rescans every prefix's adjacency, which is exponential in the bound, and it bypasses the change 110 runtime that change 136 builds on.
- *Sorting a level's contributions by target, instead of linked heads:* this costs an `O(n log n)` sort per level and needs a second buffer. Heads give native's exact order invariant (descending level) for free.

### D6. Two emission modes in the operator

- **Walk without node predicate:** the run uses `WALK` with multiplicity and no parent recording. At each reported level `L` within the bounds, the operator emits each entry `m` times, where `m` is its multiplicity, if its table and offset pass the output tables and the output mask. This is native's `dfsFast` row count without any parent memory. Level 0 has multiplicity 1, so a zero lower bound emits exactly one length-0 row.
- **TRAIL, ACYCLIC or node predicate:** the run records parents. The operator drives `PathEnumerator` after the run.
- A package-private test seam (`forceEnumeration`) runs walk patterns through the enumerator. The two modes are tested differentially on seeded graphs (`Enumeration equals multiplicity`).

Multiplicity overflow keeps change 110's `LBJ-graph-multiplicity-overflow`. Native would enumerate beyond 2^63 rows, which no memory limit allows, so the error is reached only where native cannot finish either.

### D7. Physical operator and pipelines

- `PhysicalOperatorType.RECURSIVE_EXTEND` is added, with native's name.
- `RecursiveExtend implements IterativeSink` is a public final class in `processor`, like every other physical operator, because D10's `ProcessorContracts.RECURSIVE_EXTEND` support entry needs a public contract type (`ProcessorContractsTest`). It owns the `FrontierRuntime` and the `PathEnumerator`, and its shared state is `RecursiveExtendShared`, which holds one `RowBuffer` of (bound ID, nbr ID, INT64 length).
  - Rows are written on the coordinator. Rows are only reported or enumerated there, and dense levels still use worker jobs inside the runtime.
  - The buffer is leased from `EXECUTION` and closed with the shared state.
- `FactorizedTableScan` reads producers through a package-private interface `RowBufferSource` (`List<RowBuffer> finalized()`). Two classes implement it: `ResultCollector.Shared` and `RecursiveExtendShared`. Only the constructor parameter type changes.
- Mapping (`PhysicalMapper`) of `HashJoin(probe = RecursiveExtend, build)`:
  - the build pipeline: the build plan → semi maskers → `HashJoinBuild`;
  - the iterative pipeline: `RecursiveExtend` alone;
  - the probe pipeline: `FactorizedTableScan(RecursiveExtend)` → `HashJoinProbe` → …

  The iterative pipeline depends on every pipeline that produces one of its masks: the input-node mask from the build pipeline, the output-node mask from its producer, and the path-node mask from the node-predicate child pipeline (`ScanNodeTable → Filter → SemiMasker`). The probe pipeline depends on the iterative pipeline and on the hash-join build. `Join and mask pipeline dependencies` covers the new edges.
- If `RemoveUnnecessaryJoinOptimizer` dropped the join, `FactorizedTableScan` feeds the parent directly.
- **Sources:** per bound node table, ascending offsets `0 … maxOffset`.
  - With an input mask, only masked offsets.
  - A visible-node check skips deleted nodes, using the node table's deletion information, as `ScanNodeTable` does. A deleted node then cannot emit a length-0 row.
  - Each source is one `runtime.run`, with a one-row source chunk reused across runs. `IterationControl` is checked before each run, as change 110 requires.
- **Graph construction:** the operator builds the `RecursiveGraph` from the relationship tables and the direction:
  - `FWD` → forward steps;
  - `BWD` → backward steps;
  - `BOTH` → both directions in one step.

  Node extents come from the storage's node tables, and a step's columns are 0, 1 when recording, then the predicate's properties.
- **Output tables:** a level entry or a path destination is emitted only if its table is in `nbrNode`'s tables and passes the output mask.
- **Limit:** a row counter. When it reaches the limit, the operator stops emission, returns false from the `LevelSink` or stops the enumerator, and calls `completeAt` for its pipeline (change 110 D2). Results already written stay.
- `describe()` prints the relationship tables, direction, bounds, semantic, predicate and masks. The profile metrics `RECURSIVE_PARENT_RECORDS`, `RECURSIVE_PATHS_ENUMERATED` and `RECURSIVE_PATHS_EMITTED` are added to `QueryProfile.Metric` and merged by the coordinator.

### D8. Optimizer

- **`HashJoinSipOptimizer`:** recursive input-node candidates first, then output-node candidates, then the existing scan and extend targets, as `tryApplySemiMask`. A recursive extend is never a target of probe-to-build SIP. When probe-to-build would be chosen for a join whose probe side contains a recursive extend, the pass records `probe-to-build into recursive extend not applied (equal results)` in the trace and applies nothing. The "recursive masks" sub-rule leaves the placeholder list; "path masks" stays.
- **`SemiMaskTargets`:** resolves the three recursive target types (spec `Semi masker operator`).
- **`LimitPushDownOptimizer`:** under a literal limit, it passes through projections and multiplicity reducers as for distinct, to an inner hash join whose probe child is a `RecursiveExtend`, and records `skip + limit` on the extend only if one of these holds:
  - the join carries build-to-probe SIP whose masker targets that extend's input node;
  - the join was removed.

  Otherwise a probe row may find no build match, and the first `N` probe rows could yield fewer than `N` results. Native assumes the direct shape is always 1:1; Ladybug4j keeps the limit above in the unsafe case and traces why. Overflowing `skip + limit` records nothing, as for distinct.
- **`FilterPushDownOptimizer`:** a recursive extend is a barrier. **`CountRelTableOptimizer`** and **`ExistenceRewriter`** do not match a recursive extend.
- **`RemoveUnnecessaryJoinOptimizer`:** unchanged. A bare property-less build side is dropped (native `:128-134`), and the extend then runs every visible source.

### D9. Edge step: build-time kernels, one predicate per step

- The relationship predicate is mapped once per `RelStep` into an `ExpressionDescription` over that step's neighbour chunk layout: target ID, `_ID` if recording, then the step's projected properties.
- A property the step's table lacks is replaced in that step's description by a typed null literal. The kernels' null semantics then apply, and the rule stays correct when change 119 adds `OR` and `NOT`.
- `EdgeStepFactory` creates a `PredicateEdgeStep` per (slot, step), registered with `runner.own(slot, step)` as in `RecursiveTestOperator`.
- `ExpressionEvaluators.create` uses the build-time generated kernels whatever the `CodegenOptions` mode. No fused stage attaches to an edge step before changes 134 and 136 (architecture invariant: "recursive step kernels (change 136)"). `explainCodegen` lists the recursive extend's edge step as `build-time kernels`. The proposal's "generated or interpreted under the change 107 modes" therefore means the build-time generated kernels in every mode, with identical results (spec `Edge steps under every code-generation mode`).

### D10. Support registry

- `ProcessorContracts` gains `RECURSIVE_EXTEND`: implemented, with ownership `IMMUTABLE_PLAN` (the operator) and `EXECUTION_GLOBAL` (its shared state). Scope text: "variable-length walk, TRAIL and ACYCLIC patterns without path values (path values: LBJ-binder-recursive-path until change 114); shortest paths unsupported until change 144".
- `GraphContracts`:
  - gains `PATH_ENUMERATOR` and `PATH_SEMANTIC` (implemented) and `EDGE_STEP_FACTORY` (implemented);
  - every "runtime only; no Cypher surface until change 111" text becomes "used by variable-length patterns";
  - `GraphPath` stays a placeholder.

  Each new entry gets one row in `docs/not-for-humans/architecture-map.md`, with its native counterpart (`bfs_graph.h`, `output_writer.h`). That file is an existing approved file, so no `INDEX.md` change is needed.
- `BinderContracts.RECURSIVE_PATH` stays a placeholder, scoped to "path values". The binder, planner and optimizer scope texts are updated.
- `support-matrix.json` and `build-manifest.json` are regenerated (`writeSupportMatrix`, build manifest tool).
- `ProposalPlaceholderAuditTest:209-213` switches to a shortest-path query, and adds a `RETURN p` case for `LBJ-binder-recursive-path`.

### D11. Tests and fixtures

- **Unit tests** (self-contained, in-memory, default tier):
  - `graph`: parent recording, enumeration, the semantics on native's test graphs (built in memory: the two-cycle, the three-cycle, and the complete four-node `knows` with 12 edges), masks, batches, the limit, reuse and allocation.
  - `processor`/`main`: end to end through `InMemoryQueries` against a plain-Java reference. The reference enumerates walks by DFS over the in-memory edge list, and applies semantics, masks, predicates and bounds independently of the runtime. Cases: bounds 0, 1, k and 30, cycles, self-loops, parallel edges, every direction, empty results, multiplicity, City/State/Country over `CityIn`/`StateIn`, a predicate over a property missing from one table, deleted sources, worker counts 1, 2 and 8, cancellation, the memory limit, early close and the limit.
- **Reference interpreter:** `LogicalPlanInterpreter` gains a `RecursiveExtend` case that uses the same independent DFS reference. This keeps `Semantic equivalence before optimization` and the optimizer's "interpreter returns the reference" scenarios meaningful.
- **Goldens:** planner explain goldens for the plan shapes in the planner delta, and the optimizer trace for SIP, the limit and the divergence.
- **Compatibility** (captured with the released `liblbug` of `v0.22.1`, already recorded in the manifests; no new binary):
  - `fixtures/native-v49/pipeline/pipeline-fixture-manifest.json` gains about 15 `rec-*` oracle entries over `benchmark-small-db`, through `tools/generate-pipeline-fixtures.py`:
    - `knows` walk/trail/acyclic `count(*)` from one person, bounds 1..3, 2..2, 0..2, and `*` (1..30). The `*` entry is capped by a comprehension node predicate, because no source on `benchmark-small-db` finishes a bare 30-level walk within native's buffer pool;
    - backward and undirected `knows`;
    - `isPartOf*1..3` endpoint properties with `length(p)`;
    - `replyOfComment|replyOfPost*1..3` from comments;
    - a relationship predicate on an INT64 relationship property (`studyAt.classYear`). `knows` has only a TIMESTAMP property, and TIMESTAMP operations come with change 124;
    - a node predicate on `Person`;
    - `WHERE false` with `*0..1`;
    - `LIMIT 5`, compared as a row count only (manifest field `countOnly`, handled by the generator and `NativeOracleTest`), since the rows are unordered.

    Property names come from the benchmark schema file. Each entry's query must stay small enough for the existing `uncapped` budget.
  - `fixtures/native-v49/binder/corpus.yaml` and `expected.json` gain the bound errors (inverted, above 30, overflow, anonymous), the both/neither comprehension errors, the scope error, and `length` of a non-path, through `tools/generate-binder-fixtures.py`.
  - The optimizer fixture manifest gains one recursive estimate entry.
- **Allocation:** `ThreadMXBean` budget tests for enumeration and for the operator's steady state, including the coordinator thread.

## Risks / Trade-offs

- [Output rows are materialized in one `RowBuffer` before the probe pipeline starts, as native's `FactorizedTable`] → It is leased and accounted, and denial is a managed memory error. Change 138 spilling does not cover it. Limits push down where safe.
- [Path counts grow exponentially with the bound] → This is the same work class as native, which enumerates every path. Stop checks run once per output batch. Change 136 is the change that avoids enumeration.
- [Parent records cost memory proportional to the edges followed per run] → They are bounded per run and reused. Walk queries without a node predicate record none (D6).
- [The coordinator does all emission, so emission does not parallelize] → Native's `RecursiveExtend` is also not parallel across sources (`isParallel() == false`). Dense levels still parallelize inside the runtime.
- [ACYCLIC self-loop divergence (D5)] → It is deterministic, documented and tested, and escalated as finding F1. If the maintainer prefers bug-for-bug parity, only the replace/append check in `PathEnumerator` changes.
- [The limit pushdown condition is stricter than native's] → Results never differ. A query may enumerate more paths than native under a prohibited SIP; the trace says so.

## Open Questions

None that change the specs or the task breakdown. Finding F1 (ACYCLIC self-loops) needs the maintainer's confirmation, and its fallback is local to one method.
